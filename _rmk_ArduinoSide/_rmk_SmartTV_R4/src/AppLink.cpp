/**
 * File:        AppLink.cpp
 * Description: Phone-app protocol link (Link B) - the largest module in
 *              the firmware. Owns outbound frame plumbing (rawSend/
 *              sendFrame/sendTelemetry/sendAck), the universal log
 *              sink (termMsgLog(), feeding UDP/MQTT telemetry + Serial +
 *              Telnet from one call), the dirty-gated telemetry push
 *              system (updStatus() and its per-group helpers), the
 *              compressed TELEM_COLOR_SYNC pipeline, every DIAG_HEALTH
 *              category dump, the full inbound-opcode dispatcher
 *              (dispatch()/dispatchFrame()), and the background
 *              keep-alive/watchdog tasks that keep the link honest.
 * Author:      FuzzBC
 * Date:        2026-08-27
 */
#include "AppLink.h"                                                 // this file's own declarations
#include "Globals.h"                                                 // APP::State, APP::Ard, APP::Am, shared board state
#include "Led.h"                                                     // LED:: pixel/zone helpers, animation tasks
#include "Lisens.h"                                                  // LISENS::State, LISENS::setLux/ResetTime
#include "Eeprom.h"                                                  // EE::Get/Set/WriteTime, settings metadata
#include "Net.h"                                                     // NET::IsConnected/Connected_Cached/RTC_EpochUTC
#include "Mqtt.h"                                                    // MQTT::Publish, MQTT::State
#include "MqttCred.h"                                                // MQTTCRED::SetCredentials, MQTTCRED::State
#include "DifLink.h"                                                 // DIF:: diffuser command/relay layer
#include "Udpraw.h"                                                  // UDPRAW::State, UDPRAW::End
#include "Tv.h"                                                      // TV::State, TV handler-table counts
#include "Motion.h"                                                  // MOTION::State, MOTION handler-table counts
#include "Hb.h"                                                      // HB::EndTask/StartEffect, HB handler-table count
#include "Telnet.h"                                                  // TELNET::IsEnabled/Verbosity/Mirror/SetEnabled
#include "Debug.h"                                                   // DLOG_APP/DLOGV_APP macros, Debug::print/log
#include <Frame.h>                                                   // BuildFrame/ParseFrame, Pack/Unpack, opcode payload structs
#include <string.h>                                                  // memcpy, strlen
#include <stdio.h>                                                   // snprintf, vsnprintf
#include <stdarg.h>                                                  // va_list/va_start/va_end
#include <stdlib.h>                                                  // malloc/free (getFreeRam())

namespace APP {                                                      // phone-app protocol link namespace

using namespace Proto;                                                // opcode/frame/payload types live in the shared protocol namespace

// SMOOTH_CHANGE_TICK_MS is defined in Globals.h - shared with Tv.cpp/
// Led.cpp/Lisens.cpp, all of which used to read the same purpose-specific
// EE_TV_ON/OFF_BR_CL_DEL settings for their own animation tasks.

// -- dirty-gated telemetry caches (mirrors the original's _tx*_ group) ------
static int      _txS_tv = -1, _txS_mo = -1, _txS_ur = -1, _txS_am = -1, _txS_ds = -1; // last-sent TELEM_STATUS fields
static int      _txH_tp = -1, _txH_hu = -1;                          // last-sent TELEM_CLIMATE fields
static int      _txE_en = -1;                                        // last-sent TELEM_ENABLE field
static int      _txM_lux = -1;                                       // last-sent TELEM_LUX field
static int      _txW_bar = -1, _txW_wf = -1;                         // last-sent TELEM_LINK fields
static int      _txP_min = -1;                                       // last-sent TELEM_PARFUM_REMAINING field
static int      _txU_accum = -1, _txU_avg = -1, _txU_cnt = -1, _txU_tot = -1; // last-sent TELEM_DIFFUSER_USAGE fields
static bool     _txF_init = false; static uint16_t _txF_mask = 0;    // last-sent TELEM_FAULTS init flag + mask

static uint8_t _binTxBuffer[APP_UDP_MAX_BUFFER_SIZE];                // shared scratch buffer for TELEM_COLOR_SYNC compression

// -- outbound plumbing -------------------------------------------------

/**
 * Sends raw frame bytes via the currently active transport (MQTT or
 * direct UDP to the last-known app IP).
 *
 * @param frame Frame bytes to send.
 * @param n     Byte length of frame.
 * @returns void — transmits the frame as a side effect.
 */
static void rawSend(const uint8_t *frame, size_t n) {               // sends frame bytes via the active MQTT or UDP transport
    if (State.Suspended) return;                                     // link is suspended (app gone silent) - don't send
    if (!NET::IsConnected()) return;                                  // no WiFi - nothing to send over

    if (State.ActiveProtocol == APP_TRANSPORT_MQTT) {                // MQTT is the active transport
        MQTT::Publish(frame, n);                                      // publish over the cloud link
        return;                                                       // done
    }

    if (APP_RECV_IP == INADDR_NONE || APP_RECV_IP == IPAddress(0, 0, 0, 0)) return; // no known app IP to send UDP to

    unsigned long startTime = millis();                               // start of the beginPacket retry window
    bool started = false;                                             // whether beginPacket() succeeded
    while (millis() - startTime < APP_UDP_TIMEOUT) {                  // retry beginPacket() within the timeout
        if (APP_UDP.beginPacket(APP_RECV_IP, APP_UDP_PORT)) { started = true; break; } // packet opened successfully
    }
    if (!started) return;                                             // never managed to open the packet - give up

    APP_UDP.write(frame, n);                                          // write the frame bytes

    unsigned long endStart = millis();                                // start of the endPacket retry window
    while (millis() - endStart < APP_UDP_TIMEOUT) {                   // retry endPacket() within the timeout
        if (APP_UDP.endPacket() == 1) break;                          // packet sent successfully
    }
}

/**
 * Builds and sends a v1 protocol frame.
 *
 * @param opcode     Opcode to send.
 * @param seq        Sequence id for this frame.
 * @param flags      Frame flags.
 * @param payload    Payload bytes, may be null.
 * @param payloadLen Payload byte length.
 * @returns void — builds and transmits the frame as a side effect.
 */
static void sendFrame(Opcode opcode, uint8_t seq, uint8_t flags, const uint8_t *payload, size_t payloadLen) { // builds and sends a v1 protocol frame
    uint8_t frame[FRAME_MAX_BYTES];                                    // stack buffer for the built frame
    size_t n = BuildFrame(opcode, seq, flags, payload, payloadLen, frame, sizeof(frame)); // build the frame
    if (n == 0) return;                                                // build failed (payload too large, etc.)
    rawSend(frame, n);                                                 // transmit the built frame
}

/**
 * Sends a frame tagged as telemetry (seq 0, IS_TELEMETRY flag).
 *
 * @param opcode     Telemetry opcode to send.
 * @param payload    Payload bytes, may be null.
 * @param payloadLen Payload byte length.
 * @returns void — sends the telemetry frame as a side effect.
 */
static void sendTelemetry(Opcode opcode, const uint8_t *payload, size_t payloadLen) { // sends a frame tagged as telemetry
    sendFrame(opcode, 0, (uint8_t)Flag::IS_TELEMETRY, payload, payloadLen); // build and send with the telemetry flag set
}

/**
 * Sends an ACK frame for a given sequence/result.
 *
 * @param seq    Sequence id being acknowledged.
 * @param result Result code to report.
 * @returns void — sends the ACK frame as a side effect.
 */
static void sendAck(uint8_t seq, uint8_t result) {                  // sends an ACK frame for a given sequence/result
    uint8_t payload[1] = { result };                                   // single-byte result payload
    sendFrame(Opcode::ACK, seq, (uint8_t)Flag::IS_ACK, payload, 1);   // build and send with the ACK flag set
}

/**
 * Sends one Term-console log line as a LOG (0x03) telemetry frame -
 * level/source/text fields, same information the original's '*' envelope
 * carried, no more ASCII header packing. Also mirrors to the Telnet
 * console (TELNET::Mirror(), see Telnet.cpp) - this used to be UDP-only,
 * so nothing showed up over Telnet (SET_TELNET_ENABLE) even with it on.
 * Every termMsgLog() call site in the codebase (WiFi/MQTT/EEPROM/BME/
 * etc.) gets this for free, same idea as the original's per-module
 * ENABLE_LOG_X/_VERBOSE tiers but always-on and runtime (no recompile
 * needed to see it) - the original's compile-time macro system isn't
 * ported 1:1, this is the pragmatic equivalent for now.
 * Serial mirror is unconditional for ERR/WRN/INF (the original firmware's
 * always-on tier - boot info, WiFi/sensor status, TV on/off, etc.) via
 * Debug::printSerial(), which is guarded with `if (Serial)` so it never
 * blocks with nothing plugged in - same guard the original used for its
 * own (heavier) Serial output on this same board. DBG/SEC/GAP stay
 * Serial-silent by default (still reachable over Telnet, see below) since
 * they're the noisy tiers meant for active troubleshooting, not every
 * boot.
 *
 * @param level  Log severity (APP_LogLevel).
 * @param source Log source module (APP_LogSource).
 * @param ns     Namespace/module tag string.
 * @param func   Function name string.
 * @param format printf-style format string.
 * @param ...    Format arguments.
 * @returns void — formats and routes the line to every sink as a side effect.
 */
void termMsgLog(uint8_t level, uint8_t source, const char *ns, const char *func, const char *format, ...) { // formats and routes one log line to every sink
    // While actively streaming, suspend every module's DBG/SEC/GAP-tier
    // log except UDPRAW's own (only prints at all if DBG_UDPRAW is on to
    // begin with - this doesn't force it on) - cuts per-tick formatting +
    // sendTelemetry() overhead exactly during the window the loop-phase
    // profiler (Profile.h/.cpp) showed is most contended, same reasoning
    // as the .ino's MQTT-suspend-during-streaming change. ERR/WRN/INF stay
    // live for every module regardless of streaming - rare, important
    // events, not per-tick spam, worth keeping visible even mid-stream.
    if (UDPRAW::State.Status && level >= APP_LOG_DBG && source != APP_SRC_UDPRAW) { // noisy tier, streaming, not UDPRAW's own line
        return;                                                        // suppress entirely
    }

    char text[160];                                                    // formatted message buffer
    int off = snprintf(text, sizeof(text), "[%s::%s] ", ns, func);    // format the "[ns::func] " prefix
    if (off < 0) off = 0;                                              // guard against a formatting error
    if ((size_t)off < sizeof(text)) {                                  // room left for the actual message
        va_list args;                                                   // variadic argument list
        va_start(args, format);                                        // begin reading the variadic arguments
        vsnprintf(text + off, sizeof(text) - off, format, args);       // format the message after the prefix
        va_end(args);                                                   // done reading the variadic arguments
    }

    size_t textLen = strlen(text);                                     // length of the formatted line
    uint8_t payload[2 + sizeof(text)];                                 // LOG telemetry payload buffer
    payload[0] = level;                                                 // encode the severity
    payload[1] = source;                                                // encode the source module
    memcpy(payload + 2, text, textLen);                                 // append the formatted text
    sendTelemetry(Opcode::LOG, payload, 2 + textLen);                  // send as a LOG telemetry frame

    static const char* LEVEL_TAG[] = { "ERR", "WRN", "INF", "DBG", "SEC", "GAP" }; // level id -> display tag
    char line[176];                                                     // Serial/Telnet-formatted line buffer
    snprintf(line, sizeof(line), "[%s] %s\n", (level <= APP_LOG_GAP) ? LEVEL_TAG[level] : "?", text); // format the tagged, newline-terminated line

    // ERR/WRN/INF always eligible; DBG (the runtime per-module debug tier -
    // see DebugConfig.h) too, since a DLOG_x()/DLOGV_x() call already only
    // reaches here when its module's flag is on - printSerial() itself
    // still no-ops silently when nothing's actually attached (if(Serial)),
    // so this is free when no terminal is connected. SEC/GAP stay
    // Serial-silent (Telnet verbose-only) - noisier tiers not meant for a
    // plain monitor session.
    if (level <= APP_LOG_DBG) {                                        // eligible for Serial
        Debug::printSerial(line);                                      // write to Serial (no-op if not genuinely live)
    }

    // Verbosity gates the Telnet mirror only (SET_TELNET_VERBOSITY) - 0
    // normal (ERR/WRN/INF), 1 debug (+DBG), 2 verbose (+SEC/GAP). The UDP/
    // MQTT LOG frame above is always sent regardless; a connected app can
    // already choose to ignore/filter it client-side if it ever gets noisy.
    static const uint8_t VERBOSITY_CEILING[] = { APP_LOG_INF, APP_LOG_DBG, APP_LOG_GAP }; // verbosity level -> max eligible severity
    if (TELNET::IsEnabled() && level <= VERBOSITY_CEILING[TELNET::Verbosity()]) { // Telnet is on and this line clears the current verbosity ceiling
        TELNET::Mirror(line);                                          // mirror to the connected Telnet client
    }
}

/**
 * Banner printed once each time a new "someone's actually reading" channel
 * attaches - a USB serial monitor (the .ino's loop() watches `(bool)Serial`
 * for a false->true edge, the same DTR-based signal Debug::printSerial()
 * already gates every other Serial write on) or a fresh Telnet client
 * (Telnet.cpp's Loop(), on accept). Mirrors the Diffuser's own Telnet-
 * connect banner (Telnet.cpp's tickTelnet(): IP/MAC/signal/uptime/mode/
 * strip) - same idea, adapted to what's actually useful on this board:
 * everything the DIAG_HEALTH opcode already reports, laid out as a fixed
 * table instead of individual termMsgLog() lines, so connecting either
 * way immediately shows the state that matters without needing the phone
 * app or a DIAG_HEALTH request first.
 * Goes through Debug::print()/log() (Serial + Telnet mirror both), so a
 * fresh Telnet client also puts a copy on Serial if one's attached too -
 * harmless, and arguably useful ("someone just connected over Telnet").
 *
 * @param channel Label for the banner's title line, e.g. "SERIAL" or "TELNET" - which trigger fired it.
 * @returns void — prints the connection banner as a side effect.
 */
void sendWelcomeBanner(const char *channel) {                       // prints a connection banner with a status summary
    bool wifiOk = (WiFi.status() == WL_CONNECTED);                    // current WiFi connectivity
    unsigned long s = millis() / 1000UL;                               // uptime, seconds
    unsigned long d = s / 86400UL, h = (s % 86400UL) / 3600UL, m = (s % 3600UL) / 60UL, r = s % 60UL; // uptime broken into d/h/m/s
    IPAddress ip = WiFi.localIP();                                     // current local IP

    Debug::log("\n──────── %s %s ────────", FW_NAME, channel);        // banner title line
    Debug::log("%-10s: %lud %02luh %02lum %02lus", "Uptime", d, h, m, r); // uptime line
    Debug::log("%-10s: %s (%d dBm)", "WiFi", wifiOk ? "OK" : "DOWN", (int)WiFi.RSSI()); // WiFi status line
    Debug::log("%-10s: %d.%d.%d.%d", "IP", ip[0], ip[1], ip[2], ip[3]); // IP address line
    Debug::log("%-10s: %s", "MQTT", MQTT::State.Up ? "up" : "down");   // MQTT status line
    Debug::log("%-10s: %s", "TV", TV::State.Status ? "ON" : "OFF");    // TV status line
    Debug::log("%-10s: %d", "Motion", (int)MOTION::State.Status);      // motion status line
    Debug::log("%-10s: %s", "Ambilight", UDPRAW::State.Status ? "ON" : "OFF"); // ambilight status line
    Debug::log("%-10s: mode [%d] parfum [%d] min", "Diffuser", DIF::State.Mode, DIF::State.ParfumMin); // diffuser status line
    Debug::log("%-10s: %d of %d B", "RAM free", getFreeRam(), ARD_RAM_TOTAL); // free-RAM line
    Debug::print("────────────────────────────────────\n");           // banner footer line
}

/**
 * Rebuilds the selected-LED cache from the current selection bitmask -
 * avoids repeated full scans in Led.cpp's batch brightness/colour ops.
 *
 * @returns void — rebuilds State.SelectedLedCache as a side effect.
 */
void RefreshSelectedCache() {                                       // rebuilds the selected-LED index cache from the bitmask
    State.SelectedCount = 0;                                          // reset the cached count
    for (int i = 0; i < LED_NUM; i++) {                                // walk every logical LED
        if (LED::IsSelected(i)) {                                      // this LED is currently selected
            State.SelectedLedCache[State.SelectedCount++] = i;        // append it to the cache
        }
    }
    State.SelectedCacheDirty = false;                                 // mark the cache as fresh
}

/**
 * Confirms a scheduled EEPROM write actually landed - TELEM_SAVE_RESULT.
 *
 * @param result 0 = written, non-zero = write did not complete.
 * @returns void — sends the save-result telemetry as a side effect.
 */
void Notify_Saved(uint8_t result) {                                 // sends TELEM_SAVE_RESULT confirming the EEPROM write outcome
    State.SaveFailed = (result != 0);                                 // cache the fault-detection flag
    TelemSaveResultPayload p{ result };                                // wire payload struct
    uint8_t buf[TELEM_SAVE_RESULT_SIZE];                                // packed payload buffer
    size_t n = Pack(p, buf);                                           // pack the struct into wire bytes
    sendTelemetry(Opcode::TELEM_SAVE_RESULT, buf, n);                 // send the telemetry frame
}

/**
 * Approximate free RAM between the heap break and the current stack - a
 * throwaway few bytes are allocated at the current heap break and the gap
 * to a local stack variable is measured, same idea as the classic
 * sbrk(0)-vs-stack-variable trick (sbrk(0) itself does link fine here
 * with an `extern "C"` declaration, despite an earlier version of this
 * comment claiming otherwise - this just avoids needing that declaration).
 * KNOWN LIMITATION, not fixable by switching mechanisms: this whole style
 * of measurement is a snapshot relative to the CALLER's current stack
 * depth (deeper call chain when this runs = smaller reported gap for the
 * exact same actual free RAM), and it says nothing about heap
 * fragmentation - a report of "700B free" can still fail a 200B
 * allocation if that RAM is in several smaller holes, not one contiguous
 * block. The R4 WiFi community has documented this producing outright
 * negative results in some call contexts; clamped to 0 here since
 * negative free RAM isn't a meaningful value to hand back. Treat the
 * result as a rough trend indicator (is it dropping over time?), not an
 * exact or guaranteed-safe figure.
 *
 * @returns Approximate free RAM, bytes, clamped to 0.
 */
int getFreeRam() {                                                  // approximates free RAM via the heap/stack gap
    char stackVar;                                                     // local stack variable, marks the current stack depth
    char *heapTop = (char*)malloc(4);                                 // throwaway allocation at the current heap break
    if (!heapTop) return 0;                                            // allocation failed - report 0 rather than garbage
    int freeRam = (int)(&stackVar - heapTop);                         // gap between the stack and heap break
    free(heapTop);                                                     // release the throwaway allocation
    return (freeRam > 0) ? freeRam : 0;                                // clamp to non-negative
}

// -- colour sync (TELEM_COLOR_SYNC) --------------------------------------
// Same FILL/SETN compression scheme as the original's 'LK' packet, now
// carried as this opcode's "records" raw payload instead of an 'L''K'
// prefixed ad-hoc sub-protocol.
static const uint8_t LK_OP_FILL = 0xF0;                              // record opcode: contiguous same-colour run
static const uint8_t LK_OP_SETN = 0xF1;                              // record opcode: scattered individually-coloured pixels
static const int     LK_MIN_RUN = 3;                                 // minimum run length worth encoding as FILL instead of SETN

/**
 * Compresses and sends every changed LED colour as one TELEM_COLOR_SYNC
 * frame, using run-length FILL records for long same-colour stretches and
 * SETN records for scattered pixels. HB's two synthetic wire indices are
 * handled first, then the rest of the strip via a generic run-length scan.
 *
 * @param force True to keep flushing until every changed pixel is drained
 *              (recurses on overflow); false leaves any overflow pending
 *              for the next coalesced flush.
 * @returns void — sends the compressed colour-sync frame as a side effect.
 */
static void flushColorSync(bool force) {                            // compresses and sends changed LED colours as TELEM_COLOR_SYNC
    if (!LED::State.DeltaMode) { State.ColorSyncPending = false; return; } // delta mode off - nothing to sync this way
    if (LED::getChangedCount() == 0) { State.ColorSyncPending = false; return; } // nothing is actually dirty

    uint8_t *buf = _binTxBuffer;                                       // shared scratch buffer for this flush
    int      n   = 0;                                                  // bytes written so far

    const int LIMIT = APP_UDP_MAX_BUFFER_SIZE - FRAME_OVERHEAD_BYTES - 6; // max payload bytes that still fit in one UDP packet

    // HB is reported as two synthetic wire indices, 60 (LED_START_I_HB,
    // left/single) and 61 (right - not a real LED_NUM slot, the app treats
    // it specially), always sent together whenever HB's slot is marked
    // changed. Read directly off the real physical pixels at both ends of
    // the strip (HB(0)/HB(last)) rather than EE_HB_DUAL_COLOR, which can
    // disagree with what's actually lit (e.g. toggled from the app's
    // Settings screen alone, with nothing re-colouring the strip). Handled
    // before the generic loop below so it's never merged into a FILL run
    // with a neighbouring zone, and the loop's own bound stops at
    // LED_START_I_HB so it never re-reports index 60 itself.
    if (LED::IsChanged(LED_START_I_HB) && n + 10 <= LIMIT) {          // HB is dirty and there's room for its record
        BIT_CLEAR(LED::State.Changed, LED_START_I_HB);                 // consume the HB dirty bit
        const CRGB c1 = LED::State.CurrentColor[LED::HB(0)];          // HB's real left-end colour
        const CRGB c2 = LED::State.CurrentColor[LED::HB(LED_HB_NUM - 1)]; // HB's real right-end colour
        buf[n++] = LK_OP_SETN;                                         // SETN record, 2 scattered entries
        buf[n++] = 2;                                                   // entry count
        buf[n++] = (uint8_t)LED_START_I_HB;       buf[n++] = c1.r; buf[n++] = c1.g; buf[n++] = c1.b; // wire index 60 (left)
        buf[n++] = (uint8_t)(LED_START_I_HB + 1); buf[n++] = c2.r; buf[n++] = c2.g; buf[n++] = c2.b; // wire index 61 (right, synthetic)
    }

    int  i        = 0;                                                 // scan cursor across the real (non-HB) LEDs
    bool overflow = false;                                             // true if the buffer filled before every dirty LED was drained

    while (i < LED_START_I_HB && !overflow) {                          // scan every real LED
        if (!LED::IsChanged(i)) { i++; continue; }                     // not dirty - skip it

        const CRGB c = LED::State.CurrentColor[i];                     // this run's starting colour

        int run = 1;                                                    // length of the matching-colour run starting at i
        while (i + run < LED_START_I_HB && run < 255
               && LED::IsChanged(i + run)
               && LED::State.CurrentColor[i + run].r == c.r
               && LED::State.CurrentColor[i + run].g == c.g
               && LED::State.CurrentColor[i + run].b == c.b) {
            run++;                                                      // extend the run while colours keep matching
        }

        if (run >= LK_MIN_RUN) {                                        // long enough run - encode as FILL
            if (n + 6 > LIMIT) { overflow = true; break; }              // not enough room - stop here, flush what we have
            buf[n++] = LK_OP_FILL;                                       // FILL record
            buf[n++] = (uint8_t)i;                                       // run start index
            buf[n++] = (uint8_t)run;                                     // run length
            buf[n++] = c.r; buf[n++] = c.g; buf[n++] = c.b;             // the shared colour
            for (int k = 0; k < run; k++) BIT_CLEAR(LED::State.Changed, i + k); // consume the dirty bits for the whole run
            i += run;                                                    // advance past the run
        } else {                                                         // too short for FILL - encode as SETN
            if (n + 5 > LIMIT) { overflow = true; break; }              // not enough room for even the SETN header + one entry
            int cntPos = n;                                              // remember where to backpatch the entry count
            buf[n++] = LK_OP_SETN;                                       // SETN record
            buf[n++] = 0;                                                // entry count, backpatched below
            uint8_t cnt = 0;                                             // entries actually written into this SETN record
            while (i < LED_START_I_HB && cnt < 255 && n + 4 <= LIMIT) { // keep adding scattered entries while there's room
                if (!LED::IsChanged(i)) { i++; continue; }               // not dirty - skip it
                const CRGB p = LED::State.CurrentColor[i];               // this pixel's colour
                int look = 1;                                            // lookahead to check whether a real run is starting here
                while (i + look < LED_START_I_HB && look < LK_MIN_RUN
                       && LED::IsChanged(i + look)
                       && LED::State.CurrentColor[i + look].r == p.r
                       && LED::State.CurrentColor[i + look].g == p.g
                       && LED::State.CurrentColor[i + look].b == p.b) look++; // extend the lookahead while colours keep matching
                if (look >= LK_MIN_RUN) break;                          // a real run is starting - stop SETN, let the outer loop FILL it

                buf[n++] = (uint8_t)i;                                   // this entry's LED index
                buf[n++] = p.r; buf[n++] = p.g; buf[n++] = p.b;         // this entry's colour
                BIT_CLEAR(LED::State.Changed, i);                        // consume this pixel's dirty bit
                cnt++; i++;                                               // count the entry, advance past it
            }
            buf[cntPos + 1] = cnt;                                       // backpatch the real entry count
            if (cnt == 0) n = cntPos;                                    // nothing was actually written - roll back the empty header
        }
    }

    if (n == 0) { if (!force) State.ColorSyncPending = force; return; } // nothing to send this pass

    DLOGV_APP("color sync flush [%d] bytes, overflow=[%d], force=[%d]", n, (int)overflow, (int)force); // verbose log of the flush

    sendTelemetry(Opcode::TELEM_COLOR_SYNC, buf, (size_t)n);           // send the compressed payload
    State.ColorSyncLast = TimeNow;                                      // stamp this as the last flush time

    State.ColorSyncPending = overflow;                                  // more data left if the buffer overflowed
    if (force && overflow) flushColorSync(true);                       // forced mode - keep flushing until everything is drained
}

/**
 * Marks every LED changed and flushes immediately - full sync the app is
 * blocking on (welcome / colour-info request).
 *
 * @returns void — marks and force-flushes every LED's colour as a side effect.
 */
void updColors_Force() {                                            // marks all LEDs changed and flushes a full colour sync
    LED::MarkChangedRange(0, LED_NUM - 1);                             // mark every LED dirty
    flushColorSync(true);                                              // force a complete flush right now
}

/**
 * Flags a pending colour sync - the ~80 animation call sites throughout
 * Led/Tv/Motion/Hb/Udpraw just flag this; TickColorSync() coalesces every
 * mark made this frame into one TELEM_COLOR_SYNC, rate-matched to the LED
 * FPS cap so it never sends faster than the strip actually updates.
 *
 * @returns void — sets State.ColorSyncPending as a side effect.
 */
void updDeltaColors() {                                             // flags a pending colour sync for the next coalesced flush
    State.ColorSyncPending = true;                                     // arm the pending flag
}

/**
 * Loop hook - flush one coalesced colour sync, at most once per FPS
 * period. Call every loop() iteration.
 *
 * @param now Current TimeNow snapshot.
 * @returns void — may flush a coalesced colour sync as a side effect.
 */
void TickColorSync(uint32_t now) {                                  // flushes the coalesced colour sync at most once per FPS period
    if (!State.ColorSyncPending) return;                               // nothing pending
    if ((uint32_t)(now - State.ColorSyncLast) < LED::getFpsLimitMs()) return; // still within the FPS-limited cooldown
    flushColorSync(false);                                             // flush one coalesced sync (non-forced)
}

// -- dirty-gated status/telemetry pushes ---------------------------------

/**
 * Sends TELEM_LINK if the WiFi signal bar or link status changed since last push.
 *
 * @returns true if a frame was actually sent.
 */
static bool pushLink() {                                            // sends TELEM_LINK if the WiFi signal bar changed
    const bool ok   = (WiFi.status() == WL_CONNECTED);                // current WiFi connectivity
    const int  rssi = ok ? (int)WiFi.RSSI() : 0;                       // current RSSI, 0 if not connected
    uint8_t    mag  = (uint8_t)((rssi < 0) ? -rssi : rssi);            // |RSSI|
    if (!ok) mag = 0;                                                   // force to 0 when not connected

    uint8_t bar;                                                        // bucketed signal-strength bar, 0-4
    if      (mag == 0)  bar = 0;                                        // link down
    else if (mag <= 55) bar = 4;                                        // strong signal
    else if (mag <= 65) bar = 3;                                        // good signal
    else if (mag <= 75) bar = 2;                                        // weak signal
    else                bar = 1;                                        // very weak signal

    if (bar == _txW_bar && (int)NET_WifiSt == _txW_wf) return false;   // nothing changed since the last push
    _txW_bar = bar; _txW_wf = NET_WifiSt;                               // update the dirty-gate cache

    TelemLinkPayload p{ mag, NET_WifiSt };                              // wire payload struct
    uint8_t buf[TELEM_LINK_SIZE];                                        // packed payload buffer
    size_t n = Pack(p, buf);                                             // pack the struct into wire bytes
    sendTelemetry(Opcode::TELEM_LINK, buf, n);                          // send the telemetry frame
    return true;                                                         // report that a frame was sent
}

/**
 * Sends TELEM_LUX if the lux level changed since last push.
 *
 * @returns true if a frame was actually sent.
 */
bool updLux() {                                                      // sends TELEM_LUX if the lux level changed
    if ((int)LISENS::State.Lux == _txM_lux) return false;              // nothing changed since the last push
    _txM_lux = LISENS::State.Lux;                                       // update the dirty-gate cache

    TelemLuxPayload p{ (uint8_t)LISENS::State.Lux };                   // wire payload struct
    uint8_t buf[TELEM_LUX_SIZE];                                         // packed payload buffer
    size_t n = Pack(p, buf);                                             // pack the struct into wire bytes
    sendTelemetry(Opcode::TELEM_LUX, buf, n);                           // send the telemetry frame
    return true;                                                         // report that a frame was sent
}

/**
 * Pushes the current runtime debug-flag masks (see DebugConfig.h) - reply
 * to DEBUG_FLAGS_QUERY and also fired after every SET_DEBUG_FLAGS so the
 * app/TestMode UI stays in sync without polling.
 *
 * @returns void — sends the debug-flags telemetry as a side effect.
 */
static void sendTelemDebugFlags() {                                 // sends the current debug-flag masks telemetry
    TelemDebugFlagsPayload p{ DBG::NormalMask, DBG::VerboseMask };     // wire payload struct
    uint8_t buf[TELEM_DEBUG_FLAGS_SIZE];                                // packed payload buffer
    size_t n = Pack(p, buf);                                             // pack the struct into wire bytes
    sendTelemetry(Opcode::TELEM_DEBUG_FLAGS, buf, n);                  // send the telemetry frame
}

/**
 * Sends TELEM_TEST_MODE with the currently active test mode.
 *
 * @returns void — sends the test-mode telemetry as a side effect.
 */
static void pushTestMode() {                                        // sends TELEM_TEST_MODE with the current test mode
    TelemTestModePayload p{ (uint8_t)TestMode };                       // wire payload struct
    uint8_t buf[TELEM_TEST_MODE_SIZE];                                  // packed payload buffer
    size_t n = Pack(p, buf);                                             // pack the struct into wire bytes
    sendTelemetry(Opcode::TELEM_TEST_MODE, buf, n);                    // send the telemetry frame
}

// Test-only override for pushFaults() below - see SET_TEST_FAULTS. RAM-only
// (no EEPROM write anywhere near this), same "resets to inactive on reboot"
// guarantee as SET_TELNET_ENABLE/SET_DEBUG_FLAGS, so a forced test mask can
// never silently outlive the session and mask a real fault.
static bool     _testFaultsActive = false;                          // true while a forced test fault mask overrides real detection
static uint16_t _testFaultsMask   = 0;                               // the forced test fault mask, when active

/**
 * Computes the current fault mask (real detection, or the forced test
 * override) and sends TELEM_FAULTS if it changed since last push.
 *
 * @returns true if a frame was actually sent.
 */
static bool pushFaults() {                                          // computes the fault mask, sends TELEM_FAULTS if changed
    uint16_t f;                                                        // the fault mask to report

    if (_testFaultsActive) {                                           // a forced test override is active
        f = _testFaultsMask;                                            // use the forced mask verbatim
    } else {                                                            // real detection
        f = 0;                                                          // start with no faults
        if (WiFi.status() != WL_CONNECTED || NET_WifiSt != netWifiOK) f |= APP_FAULT_WIFI; // WiFi unstable
        if (RTC_Status != rtcOK || NET::RTC_EpochUTC() == 0)          f |= APP_FAULT_NTP; // NTP not synced
        if (State.SaveFailed)                                          f |= APP_FAULT_EEPROM; // last EEPROM write didn't verify
        if (isnan(BME::State.Temperature) || isnan(BME::State.Humidity)) f |= APP_FAULT_BME; // climate sensor unavailable
        if (DIF::State.Mode == DIF_MODE_NO_RESPONSE)                   f |= APP_FAULT_DIF_NORESP; // diffuser not responding
        if (DIF::State.Mode == DIF_MODE_OUT_OF_WATER)                  f |= APP_FAULT_DIF_NOWATER; // diffuser out of water
        if (EE::State.BootMismatch)                                    f |= APP_FAULT_EEPROM_BOOT; // EEPROM schema/CRC mismatch on boot
        if (MQTTCRED::State.valid && MQTT::State.FailStreak >= MQTT_BACKOFF_STREAK && !(f & APP_FAULT_WIFI)) // MQTT unreachable, WiFi otherwise fine
            f |= APP_FAULT_MQTT;                                        // flag the MQTT fault
    }

    if (_txF_init && f == _txF_mask) return false;                    // nothing changed since the last push
    _txF_init = true; _txF_mask = f;                                   // update the dirty-gate cache

    TelemFaultsPayload p{ f };                                          // wire payload struct
    uint8_t buf[TELEM_FAULTS_SIZE];                                     // packed payload buffer
    size_t n = Pack(p, buf);                                             // pack the struct into wire bytes
    sendTelemetry(Opcode::TELEM_FAULTS, buf, n);                       // send the telemetry frame
    return true;                                                         // report that a frame was sent
}

/**
 * Pushes every dirty-gated telemetry group. Called from ~all state
 * changes; the welcome/resume path resets every cache first for a full
 * sync. Each group sends only when its value(s) changed.
 *
 * @param by Caller identity string, for documentation/debugging only (unused).
 * @returns void — pushes every dirty telemetry group as a side effect.
 */
void updStatus(const char *by) {                                    // pushes every dirty-gated telemetry group
    (void)by;                                                          // unused parameter, kept for call-site documentation

    const uint8_t tv = (TV::State.Status) ? 1 : 0;                     // TV on/off, as a wire byte
    const uint8_t mo = MOTION::State.Status;                           // motion status, as a wire byte
    const uint8_t ur = (UDPRAW::State.Status) ? 1 : 0;                 // ambilight active, as a wire byte
    const uint8_t am = (Am.Status) ? 1 : ((!UDPRAW::State.Status && (!MOTION::PinStatus(MOTION_PIN_BED)) && !TV::State.Status && LED::State.Enabled) ? 2 : 0); // ambient mode: 1=on, 2=available, 0=unavailable
    const uint8_t ds = DIF::State.Mode == DIF_MODE_NO_RESPONSE ? 3 : (DIF::State.Mode == DIF_MODE_OUT_OF_WATER ? 2 : (DIF::State.ParfumMin > 0 ? 4 : (DIF::State.Mode == 0 ? 0 : 1))); // diffuser summary state, as a wire byte

    if (tv != _txS_tv || mo != _txS_mo || ur != _txS_ur || am != _txS_am || ds != _txS_ds) { // at least one status field changed
        _txS_tv = tv; _txS_mo = mo; _txS_ur = ur; _txS_am = am; _txS_ds = ds; // update the dirty-gate cache
        TelemStatusPayload p{ tv, mo, ur, am, ds };                     // wire payload struct
        uint8_t buf[TELEM_STATUS_SIZE];                                  // packed payload buffer
        size_t n = Pack(p, buf);                                         // pack the struct into wire bytes
        sendTelemetry(Opcode::TELEM_STATUS, buf, n);                   // send the telemetry frame
    }

    const int8_t  tp = (isnan(BME::State.Temperature)) ? (int8_t)-128 : (int8_t)constrain((int)BME::State.Temperature, -127, 127); // temperature, clamped/sentinel-on-NaN
    const uint8_t hu = (isnan(BME::State.Humidity)) ? 0 : (uint8_t)constrain((int)BME::State.Humidity, 0, 255); // humidity, clamped/zero-on-NaN
    if ((int)tp != _txH_tp || (int)hu != _txH_hu) {                    // climate fields changed
        _txH_tp = tp; _txH_hu = hu;                                     // update the dirty-gate cache
        TelemClimatePayload p{ tp, hu };                                // wire payload struct
        uint8_t buf[TELEM_CLIMATE_SIZE];                                 // packed payload buffer
        size_t n = Pack(p, buf);                                         // pack the struct into wire bytes
        sendTelemetry(Opcode::TELEM_CLIMATE, buf, n);                  // send the telemetry frame
    }

    const uint8_t en = (LED::State.Enabled) ? 1 : 0;                   // LED enabled, as a wire byte
    if ((int)en != _txE_en) {                                          // enable state changed
        _txE_en = en;                                                   // update the dirty-gate cache
        TelemEnablePayload p{ en };                                     // wire payload struct
        uint8_t buf[TELEM_ENABLE_SIZE];                                  // packed payload buffer
        size_t n = Pack(p, buf);                                         // pack the struct into wire bytes
        sendTelemetry(Opcode::TELEM_ENABLE, buf, n);                   // send the telemetry frame
    }

    if ((int)DIF::State.ParfumMin != _txP_min && (DIF::State.ParfumMin > 0 || _txP_min > 0)) { // parfum minutes changed, and at least one side is non-zero
        TelemParfumRemainingPayload p{ DIF::State.ParfumMin };          // wire payload struct
        uint8_t buf[TELEM_PARFUM_REMAINING_SIZE];                        // packed payload buffer
        size_t n = Pack(p, buf);                                         // pack the struct into wire bytes
        sendTelemetry(Opcode::TELEM_PARFUM_REMAINING, buf, n);         // send the telemetry frame
    }
    _txP_min = DIF::State.ParfumMin;                                    // update the dirty-gate cache unconditionally

    if (DIF::State.Mode != DIF_MODE_NO_RESPONSE &&
        ((int)DIF::State.UsageAccumMin != _txU_accum || (int)DIF::State.UsageAvgMin != _txU_avg ||
         (int)DIF::State.UsageRefillCount != _txU_cnt || (int)DIF::State.UsageTotalRefills != _txU_tot)) { // diffuser is responsive AND some usage field changed
        TelemDiffuserUsagePayload p{ DIF::State.UsageAccumMin, DIF::State.UsageAvgMin, DIF::State.UsageRefillCount, DIF::State.UsageTotalRefills }; // wire payload struct
        uint8_t buf[TELEM_DIFFUSER_USAGE_SIZE];                          // packed payload buffer
        size_t n = Pack(p, buf);                                         // pack the struct into wire bytes
        sendTelemetry(Opcode::TELEM_DIFFUSER_USAGE, buf, n);           // send the telemetry frame
    }
    _txU_accum = DIF::State.UsageAccumMin; _txU_avg = DIF::State.UsageAvgMin; // update the dirty-gate cache unconditionally
    _txU_cnt   = DIF::State.UsageRefillCount; _txU_tot = DIF::State.UsageTotalRefills; // update the dirty-gate cache unconditionally

    updLux();                                                           // push lux if it changed
    pushLink();                                                         // push link quality if it changed
    pushFaults();                                                       // push faults if they changed
}

/**
 * WIDGET_STATUS_QUERY handler - answers with exactly ONE TELEM_WIDGET_STATUS
 * frame carrying everything the home-screen widget needs (temp, humidity,
 * diffuser refill %, out-of-water flag), computed fresh from already-cached
 * state (no BME/diffuser re-poll - same source fields updStatus() itself
 * uses). Deliberately bypasses cmdConnected()'s whole HELLO burst (session
 * setup, settings dump, test-mode push, color force-sync) - the widget's
 * background fetch (WidgetStatusFetcher) only ever needed 3 of those many
 * telemetry frames anyway, and waiting on 3 separate MQTT messages to
 * arrive was a real contributor to that fetch's flakiness (a longer window
 * for the connection to die in). One request, one reply, done.
 *
 * @returns void — sends the widget status telemetry as a side effect.
 */
static void handleWidgetStatusQuery() {                             // answers a widget query with temp/humidity/diffuser status
    const int8_t  tp = (isnan(BME::State.Temperature)) ? (int8_t)-128 : (int8_t)constrain((int)BME::State.Temperature, -127, 127); // temperature, clamped/sentinel-on-NaN
    const uint8_t hu = (isnan(BME::State.Humidity)) ? 0 : (uint8_t)constrain((int)BME::State.Humidity, 0, 255); // humidity, clamped/zero-on-NaN

    uint8_t diffuserPct;                                                // computed refill-remaining percentage
    if (DIF::State.UsageRefillCount == 0 || DIF::State.UsageAvgMin <= 0) { // not enough history to estimate yet
        diffuserPct = 0xFF;   // still learning - see TELEM_WIDGET_STATUS's protocol note
    } else {                                                             // enough history to estimate
        int pct = 100 - (DIF::State.UsageAccumMin * 100 / DIF::State.UsageAvgMin); // remaining percentage of the average cycle
        diffuserPct = (uint8_t)constrain(pct, 0, 100);                  // clamp to a valid percentage
    }
    const uint8_t noWater = (DIF::State.Mode == DIF_MODE_OUT_OF_WATER) ? 1 : 0; // out-of-water flag

    TelemWidgetStatusPayload p{ tp, hu, diffuserPct, noWater };        // wire payload struct
    uint8_t buf[TELEM_WIDGET_STATUS_SIZE];                              // packed payload buffer
    size_t n = Pack(p, buf);                                             // pack the struct into wire bytes
    sendTelemetry(Opcode::TELEM_WIDGET_STATUS, buf, n);                // send the telemetry frame
    DLOG_APP("WIDGET_STATUS_QUERY -> temp=[%d] hum=[%d] diffuserPct=[%d] noWater=[%d]", (int)tp, (int)hu, (int)diffuserPct, (int)noWater); // log the reply
}

/**
 * Sends all EE_MEM_X settings as one TELEM_SETTINGS_FULL frame.
 *
 * @returns void — sends the full settings telemetry as a side effect.
 */
void updSettings() {                                                // sends every EE setting as one TELEM_SETTINGS_FULL frame
    TelemSettingsFullPayload p{};                                       // wire payload struct
    for (int i = 0; i < EE_MEM_X; i++) p.values[i] = EE::Get(i);       // fill every setting's current value
    uint8_t buf[TELEM_SETTINGS_FULL_SIZE];                              // packed payload buffer
    size_t n = Pack(p, buf);                                             // pack the struct into wire bytes
    sendTelemetry(Opcode::TELEM_SETTINGS_FULL, buf, n);                // send the telemetry frame
}

/**
 * Sends this board's MQTT device ID (12 ASCII hex chars, same string
 * NET::DeviceId() builds the fuzz/<id>/... topics from) so the app can
 * learn it locally and cache it for the cloud fallback path - the MQTT
 * topic is per-device and the app has no other way to discover it.
 *
 * @returns void — sends the device-id telemetry as a side effect.
 */
static void updDeviceId() {                                         // sends this board's MQTT device id
    TelemDeviceIdPayload p{};                                           // wire payload struct
    memcpy(p.device_id, NET::DeviceId(), sizeof(p.device_id));         // copy the device id string into the payload
    uint8_t buf[TELEM_DEVICE_ID_SIZE];                                  // packed payload buffer
    size_t n = Pack(p, buf);                                             // pack the struct into wire bytes
    sendTelemetry(Opcode::TELEM_DEVICE_ID, buf, n);                    // send the telemetry frame
}

/**
 * Arms every dirty-gated group to resend on next push - called before
 * updStatus() on welcome/resume for a full sync.
 *
 * Faults are included via _txF_init=false, not a cache-value reset like
 * the rest of this list - deliberately unconditional, not "resend only if
 * different from last time". TELEM_FAULTS is transition-only on the wire
 * (no periodic resend), so the app's fault state is only ever as good as
 * the last transition it actually received. A reconnect is exactly the
 * moment that guarantee can quietly break: traffic is suspended while the
 * app is backgrounded (App::State.Suspended), so any fault that changed
 * during that window never reached it, and without this reset there was
 * nothing to correct it - the app would keep showing a stale fault (or
 * miss a real one) indefinitely, since dirty-gating suppresses resending
 * a mask pushFaults() still thinks is unchanged.
 *
 * @returns void — resets every dirty-gate cache to force a resend as a side effect.
 */
static void TxCacheReset() {                                        // arms every dirty-gated group to resend on next push
    _txS_tv=_txS_mo=_txS_ur=_txS_am=_txS_ds=-1;                        // reset the TELEM_STATUS cache
    _txH_tp=_txH_hu=-1;                                                 // reset the TELEM_CLIMATE cache
    _txE_en=-1;                                                         // reset the TELEM_ENABLE cache
    _txM_lux=-1;                                                        // reset the TELEM_LUX cache
    _txW_bar=_txW_wf=-1;                                                // reset the TELEM_LINK cache
    _txP_min=-1;                                                        // reset the TELEM_PARFUM_REMAINING cache
    _txU_accum=_txU_avg=_txU_cnt=_txU_tot=-1;                          // reset the TELEM_DIFFUSER_USAGE cache
    _txF_init = false;                                                 // force the next fault push to be treated as a change
}

// -- diffuser relay bridge (called from DifLink.cpp) ---------------------

/**
 * Forwards a diffuser command's ACK result to the app.
 *
 * @param appSeq App-side sequence id to relay to.
 * @param result Result code to report.
 * @returns void — sends the ACK to the app as a side effect.
 */
void RelayDiffuserAck(uint8_t appSeq, Proto::AckResult result) {   // forwards a diffuser ACK result to the app
    sendAck(appSeq, (uint8_t)result);                                  // send the ACK with the relayed result
}

/**
 * Forwards a diffuser history reply payload straight through to the app.
 *
 * @param payload Raw history payload bytes.
 * @param len     Byte length of payload.
 * @returns void — relays the history telemetry as a side effect.
 */
void RelayDiffuserHistory(const uint8_t *payload, size_t len) {    // forwards a diffuser history payload to the app
    sendTelemetry(Opcode::TELEM_DIFFUSER_HISTORY, payload, len);      // relay it unchanged as telemetry
}

// -- background tasks ------------------------------------------------------

/**
 * Sends a keepalive ping, or suspends the link if the app has gone silent
 * past APP_ALIVE_TIMEOUT_MS.
 *
 * @param tID This task's own scheduler id.
 * @returns void — sends a keepalive or suspends the link as a side effect.
 */
static void T_KeepAlive(SCHED::TaskId tID) {                        // sends a keepalive ping, suspends the link on timeout
    if ((uint32_t)(TimeNow - Ard.LastReceive) > APP_ALIVE_TIMEOUT_MS) { // no frame received in too long
        State.Suspended   = true;                                       // mark the link as suspended
        State.KeepAliveID = SCHED::TASK_ID_NONE;                        // clear the tracked task id (this task is about to be killed)
        SCHED::KillId(tID);                                             // stop this keepalive task
        return;                                                         // done
    }
    sendFrame(Opcode::KEEPALIVE, 0, 0, NULL, 0);                       // send the keepalive ping
}

/**
 * Clears the cached app IP if no UDP packet has arrived from it for too long.
 *
 * @param tID Scheduler task id (unused, required by the task signature).
 * @returns void — clears APP_RECV_IP on timeout as a side effect.
 */
static void T_WatchdogCheck(SCHED::TaskId tID) {                    // clears the stale app IP after a UDP receive timeout
    (void)tID;                                                         // unused parameter, silence the warning
    if (APP_RECV_IP != INADDR_NONE && APP_RECV_IP != IPAddress(0, 0, 0, 0)) { // a real app IP is currently cached
        if ((Ard.LastUdpReceive + ARD_TIMEOUT) <= TimeNow) {            // no UDP packet from it in too long
            APP_RECV_IP = INADDR_NONE;                                   // clear the stale IP
        }
    }
}

/**
 * true while at least one of the app link (UDP/MQTT), a Telnet client, or
 * Serial actually looks like it could receive a debug line - used by
 * T_DebugFlagsWatchdog to decide whether generating them is worth the
 * cost at all. State.Suspended already reflects APP_ALIVE_TIMEOUT_MS of
 * silence on the app link (see T_KeepAlive above); Telnet/Serial now have
 * their own real liveness signal too (TELNET::IsClientResponsive(),
 * Debug::SerialLive() - a silent ping/pong, see Globals.h's LIVENESS_*
 * comment) instead of the raw connected()/(bool)Serial checks this used
 * before, both of which were live-tested to give false positives ("cable
 * plugged in" or "socket hasn't noticed the peer left yet" rather than
 * "someone's actually there").
 *
 * @returns True if any debug-output consumer is currently live.
 */
static bool anyDebugConsumerLive() {                                 // checks if any debug output consumer is currently live
    if (!State.Suspended) return true;                                 // app link itself is live
    if (TELNET::IsClientResponsive()) return true;                     // Telnet client is live
    if (Debug::SerialLive()) return true;                               // Serial is live
    return false;                                                       // nothing is listening
}

/**
 * Auto-off safety net for the runtime debug flags (DebugConfig.h): clears
 * every module's flags - no reflash needed to turn them back on, so this
 * errs toward turning itself off rather than leaving DLOG_x()/DLOGV_x()
 * call sites live indefinitely with nobody able to see the result, or
 * forever if whoever turned them on forgot. Two independent triggers:
 * a hard DEBUG_FLAGS_MAX_ON_MS ceiling (fires even with a live Serial
 * session - it's an unconditional ceiling, not a liveness check, by
 * design) and, separately, no app/Telnet/Serial consumer connected at
 * all (anyDebugConsumerLive()). Either one clears everything and pushes
 * a fresh TELEM_DEBUG_FLAGS so the app/TestMode UI don't show stale "on"
 * toggles.
 *
 * @param tID Scheduler task id (unused, required by the task signature).
 * @returns void — may auto-clear debug flags as a side effect.
 */
static void T_DebugFlagsWatchdog(SCHED::TaskId tID) {               // auto-clears debug flags on ceiling or no consumer
    (void)tID;                                                         // unused parameter, silence the warning
    if (!DBG::AnyOn()) return;                                          // nothing is on - nothing to watch

    if ((uint32_t)(TimeNow - DBG::EnabledSinceMs) >= DEBUG_FLAGS_MAX_ON_MS) { // hard ceiling reached
        DBG::ClearAll();                                                // clear every module's flags
        termMsgLog(APP_LOG_WRN, APP_SRC_SYS, "APP", "DebugFlagsWatchdog", "auto-off: 10 minute ceiling reached"); // log the auto-off
        sendTelemDebugFlags();                                          // push the cleared state to the app
        return;                                                         // done
    }

    if (!anyDebugConsumerLive()) {                                      // nobody is listening
        DBG::ClearAll();                                                // clear every module's flags
        termMsgLog(APP_LOG_WRN, APP_SRC_SYS, "APP", "DebugFlagsWatchdog", "auto-off: no app/telnet/serial consumer connected"); // log the auto-off
        sendTelemDebugFlags();                                          // push the cleared state to the app
    }
}

/**
 * Auto-cancels the currently-active test mode after its arm timeout,
 * releasing whatever sensor/subsystem it had taken over.
 *
 * @param taskId This task's own scheduler id.
 * @returns void — cancels the active test mode as a side effect.
 */
static void T_END_TEST_MODE(SCHED::TaskId taskId) {                 // auto-cancels the active test mode after its timeout
    switch (TestMode) {                                                 // release whatever the test mode had taken over
        case _testmode_udpraw: UDPRAW::End(false); break;               // release ambilight streaming
        case _testmode_dif:    DIF::AutoOff();     break;               // release the diffuser
        case _testmode_lux:    LISENS::ResetTime(); break;              // release the forced lux level
        default: break;                                                  // nothing extra to release
    }

    TestMode     = _testmode_none;                                      // clear the active test mode
    pushTestMode();                                                     // push the cleared state to the app
    TestMode_tID = SCHED::TASK_ID_NONE;                                 // clear the tracked task id (this task is about to be killed)

    SCHED::KillId(taskId);                                              // stop this auto-cancel task
}

// -- HELLO / welcome ---------------------------------------------------

/**
 * HELLO handler: full session sync - device id, brightness ceiling,
 * settings dump, status/climate/etc. reset+push, test mode, force colour
 * sync, and arms/refreshes the keep-alive task.
 *
 * @param transport The transport this HELLO arrived on.
 * @returns void — performs the full HELLO sync as a side effect.
 */
static void cmdConnected(uint8_t transport) {                       // handles HELLO: full sync, arms keepalive
    State.ActiveProtocol = transport;                                  // adopt this transport as the active one

    updDeviceId();                                                      // send the device id

    TelemMaxBrightnessPayload maxBr{ (uint8_t)APP_BRIGHT };            // wire payload struct
    uint8_t maxBrBuf[TELEM_MAX_BRIGHTNESS_SIZE];                        // packed payload buffer
    sendTelemetry(Opcode::TELEM_MAX_BRIGHTNESS, maxBrBuf, Pack(maxBr, maxBrBuf)); // send the brightness ceiling

    updSettings();                                                      // send every setting

    TxCacheReset();                                                     // force every dirty-gated group to resend
    updStatus("APP::cmdConnected");                                    // push a full status sync

    pushTestMode();                                                     // send the current test mode

    updColors_Force();                                                 // force a full colour sync

    State.Suspended = false;                                            // the link is definitely live now
    if (State.KeepAliveID == SCHED::TASK_ID_NONE)                       // no keepalive task registered yet
        State.KeepAliveID = SCHED::AddTask("APP_Connected", "T_KeepAlive", T_KeepAlive, SCHED::Unit::MS, KeepAlive_MS, KeepAlive_MS, true); // register it
    else                                                                 // keepalive task already exists
        SCHED::ResetTime(State.KeepAliveID);                            // just restart its interval countdown
}

// -- test mode -----------------------------------------------------------

/**
 * Resolves a human-readable name for a test mode value.
 *
 * @param m Raw test-mode value.
 * @returns The test mode's display name.
 */
static const char* TestModeName(uint8_t m) {                        // returns a human-readable test mode name
    switch (m) {                                                         // map the raw value to its display name
        case _testmode_none:       return "none";
        case _testmode_tvOn:       return "TV ON";
        case _testmode_tvOff:      return "TV OFF";
        case _testmode_udpraw:     return "UDPRAW";
        case _testmode_motionCom:  return "MOTION COM";
        case _testmode_motionBed:  return "MOTION BED";
        case _testmode_dif:        return "DIFFUSER";
        case _testmode_lux:        return "LUX";
        default:                   return "UNKNOWN";                    // unrecognized raw value
    }
}

/**
 * Action-only helper for SET_TEST_DIFFUSER - exercises the diffuser from
 * the Test Mode UI, bypassing DIF::ActiveModeSetting()'s source guard.
 *
 * @param val      0x00 = shutdown, 0x01..DIF_MODE_MAX = turn on in that
 *                 mode, 0xFF = re-push current/last valid mode with a
 *                 fresh random colour pair.
 * @param relaySeq App-side sequence id to relay the eventual ACK to.
 * @returns AckResult::OK on a valid value, REJECTED otherwise.
 */
static AckResult cmdTestDiffuser(uint8_t val, uint8_t relaySeq) {  // exercises the diffuser from the Test Mode UI
    DIF::ArmRelay(relaySeq);                                            // arm the relay for whichever command below fires

    if (val == 0x00) {                                                   // shutdown requested
        DIF::Shutdown();                                                 // shut the diffuser off
    } else if (val == 0xFF) {                                            // re-push with a fresh random colour pair
        const uint32_t c1 = LED::getRandomColor();                      // roll the first random colour
        const uint32_t c2 = LED::getRandomColor();                      // roll the second random colour
        DIF_Colorx c = { (uint8_t)(c1 >> 16), (uint8_t)(c1 >> 8), (uint8_t)c1,
                         (uint8_t)(c2 >> 16), (uint8_t)(c2 >> 8), (uint8_t)c2 }; // pack both into a dual colour struct
        const uint8_t mode = (DIF::State.Mode >= 1 && DIF::State.Mode <= DIF_MODE_MAX) ? DIF::State.Mode : 1; // reuse the current/last valid mode, or default to 1
        DIF::TurnOn(mode, EE::Get(EE_DIF_EFFECT), &c);                  // turn on with the fresh random colours
    } else if (val <= DIF_MODE_MAX) {                                    // a specific mode requested
        DIF::TurnOn(val, EE::Get(EE_DIF_EFFECT));                        // turn on in that mode, deriving colour from the strip
    } else {                                                              // out-of-range value
        return AckResult::REJECTED;                                      // reject it
    }
    return AckResult::OK;                                                // command accepted
}

/**
 * Action-only helper for SET_TEST_LUX - forces LISENS::State.Lux via the
 * same adaptive-speed path a real ambient-light change takes.
 *
 * @param level Requested lux level.
 * @returns AckResult::OK on a valid level, REJECTED otherwise.
 */
static AckResult cmdTestLux(uint8_t level) {                        // forces a lux level via the test path
    static const int maxLuxLevel = (sizeof(LIGHT_SENS_LUX) / sizeof(LIGHT_SENS_LUX[0])) + 1; // highest valid lux level
    if (level < 1 || level > maxLuxLevel) return AckResult::REJECTED;  // out of range

    LISENS::setLux(level);                                              // force the level through the real lux-change path
    updLux();                                                           // push the new level to the app
    return AckResult::OK;                                               // command accepted
}

/**
 * SET_TEST_MODE handler - latches TestMode and (re)arms the
 * TESTMODE_DURATION auto-cancel, mirroring the original's classic tail:
 * exit cleanup for the mode being left, then the new value, then the
 * task.
 *
 * @param modeValue Raw test mode value to latch.
 * @returns void — latches the new test mode and arms its auto-cancel timer as a side effect.
 */
static void applyTestMode(uint8_t modeValue) {                      // latches test mode, arms the auto-cancel timer
    if (TestMode != modeValue) {                                        // actually changing modes
        if      (TestMode == _testmode_udpraw) UDPRAW::End(false);      // release ambilight streaming, if leaving it
        else if (TestMode == _testmode_dif)    DIF::AutoOff();          // release the diffuser, if leaving it
        else if (TestMode == _testmode_lux)    LISENS::ResetTime();     // release the forced lux level, if leaving it
    }

    TestMode = (__testmode)modeValue;                                   // latch the new test mode

    if (TestMode_tID != SCHED::TASK_ID_NONE) {                         // an auto-cancel timer is already armed
        SCHED::KillId(TestMode_tID);                                    // cancel it
        TestMode_tID = SCHED::TASK_ID_NONE;                             // clear the tracked task id
    }

    if (TestMode != _testmode_none) {                                   // a real test mode is now active
        TestMode_tID = SCHED::AddTask("cmdTestMode", "T_END_TEST_MODE", T_END_TEST_MODE, SCHED::Unit::MS, 1, TESTMODE_DURATION, true); // arm the auto-cancel timer
        termMsgLog(APP_LOG_WRN, APP_SRC_TEST, "APP", "cmdTestMode", "Test mode [%s] armed for [%d] s", TestModeName(TestMode), TESTMODE_DURATION / 1000); // log the arm
    } else {                                                             // test mode was cancelled
        termMsgLog(APP_LOG_INF, APP_SRC_TEST, "APP", "cmdTestMode", "Test mode [CANCELLED] sensors released"); // log the release
    }

    pushTestMode();                                                     // push the new test mode to the app
    updStatus("APP::cmdTestMode");                                      // push a status refresh
}

// -- settings write --------------------------------------------------------

/**
 * Validates and applies a run of {id,value} setting pairs, per-setting
 * range-checked against their handler-table counts where applicable.
 *
 * @param pairs Raw {id,value} byte pairs.
 * @param len   Byte length of pairs (must be even and non-zero).
 * @returns AckResult::OK if every pair applied, REJECTED if any pair was invalid/out of range.
 */
static AckResult applySettingsWrite(const uint8_t *pairs, size_t len) { // validates and applies id/value setting pairs
    if (len == 0 || (len % 2) != 0) return AckResult::REJECTED;        // malformed payload

    bool difSettingChanged = false;                                     // true if any changed setting affects a live diffuser trigger
    bool anyRejected       = false;                                     // true if any pair was invalid/out of range

    for (size_t i = 0; i + 1 < len; i += 2) {                           // walk every {id,value} pair
        uint8_t item  = pairs[i];                                        // this pair's setting id
        uint8_t value = pairs[i + 1];                                    // this pair's new value

        if (item >= EE_MEM_X) { anyRejected = true; continue; }         // out-of-range id, skip this pair

        bool rejected = false;                                          // whether this specific pair's value is invalid
        switch (item) {                                                  // validate against the matching handler-table count, where applicable
            case EE_TV_ON_EFF:     if (value >= TV::TV_ON_HANDLERS_COUNT)     rejected = true; break;
            case EE_TV_OFF_EFF:    if (value >= TV::TV_OFF_HANDLERS_COUNT)    rejected = true; break;
            case EE_TV_ON_HB_EFF:  if (value >= TV::HB_ON_HANDLERS_COUNT)     rejected = true; break;
            case EE_MOTION_ON_EFF: if (value >= MOTION::MOTION_ON_HANDLERS_COUNT) rejected = true; break;
            case EE_HB_EFFECT:     if (value > HB::EFFECT_HANDLERS_COUNT)     rejected = true; break;
            case EE_DIF_EFFECT:    if (value > DIF_EFFECT_COUNT)              rejected = true; break;
            case EE_DIF_BRIGHTNESS: if (value > APP_BRIGHT)                   rejected = true; break;
            default: break;                                              // no extra range check needed
        }
        if (rejected) { anyRejected = true; continue; }                 // skip this invalid pair

        EE::Set(item, value);                                            // commit the value into the in-RAM mirror

        if (item == EE_HB_EFFECT) {                                      // HB idle effect just changed
            HB::EndTask();                                                // stop the currently-running effect
            HB::StartEffect(true, true, false);                          // restart with the new effect
        }

        if (item == EE_TV_RANDOM_COLOR_START && value == 2) {           // TV-on startup mode switched to "harmonious pair"
            EE::Set(EE_HB_DUAL_COLOR, 1);                                // that mode implies HB dual-colour
            difSettingChanged = true;                                    // and the diffuser needs a live re-push
        }

        if (item == EE_DIF_EFFECT || item == EE_DIF_MODE_TV || item == EE_DIF_MODE_MOTION
                || item == EE_DIF_MODE_UDPRAW || item == EE_DIF_MODE_AMBIENT
                || item == EE_DIF_IDLE_MODE || item == EE_HB_DUAL_COLOR
                || item == EE_DIF_BRIGHTNESS || item == EE_DIF_SPEED) {  // any setting the diffuser reads live
            difSettingChanged = true;                                    // flag for a live re-push
        }
    }

    if (difSettingChanged) DIF::PushLiveIfActive();                     // re-push the diffuser's live state if a relevant setting changed
    EE::WriteTime();                                                     // schedule an EEPROM write for whatever changed

    return anyRejected ? AckResult::REJECTED : AckResult::OK;          // report overall success/failure
}

// -- ambient mode ------------------------------------------------------

/**
 * Turns ambient mode on or off, with the usual source-conflict guards.
 *
 * @param on New ambient-mode state.
 * @returns AckResult::OK on success, BLOCKED if another source already owns the strip.
 */
static AckResult applyAmbientMode(bool on) {                        // turns ambient mode on/off with source-conflict guards
    if (UDPRAW::State.Status) return AckResult::BLOCKED;               // ambilight owns the strip - can't toggle ambient mode

    if (on) {                                                            // turning ambient mode on
        if (MOTION::PinStatus(MOTION_PIN_BED)) return AckResult::BLOCKED; // motion is currently triggered - blocked
        if (TV::State.Status) return AckResult::BLOCKED;                // TV is on - blocked

        Am.Status = true;                                                // mark ambient mode as active
        MOTION::State.Status = motOFF;                                  // suspend motion detection while ambient mode owns the strip
        LED::setRandomColor(false);                                     // clear the "random colour pending" flag

        SCHED::Scratch &S = SCHED::ScratchFor(SCHED::AddTask("APP_AmbientMode", "T_AMBIENT_MODE_ON", LED::T_AMBIENT_MODE_ON, SCHED::Unit::MS, SMOOTH_CHANGE_TICK_MS, 0, false)); // register the ambient-on fade task
        S.phase = 1;                                                     // initialize its phase

        uint16_t sumR = 0, sumG = 0, sumB = 0, litCount = 0;             // running sums for the diffuser's average colour
        for (int i = 0; i < LED_NUM; i++) {                               // walk every LED's ambient background colour
            const CRGB &c = LED::State.AmbientBackgroundColor[i];        // this LED's ambient colour
            if ((c.r + c.g + c.b) == 0) continue;                        // skip unlit ("off") entries
            sumR += c.r; sumG += c.g; sumB += c.b; litCount++;           // accumulate for the average
        }
        DIF_Colorx amColor  = { 0, 0, 0, 0, 0, 0 };                      // diffuser colour override, defaults to black
        const bool haveColor = (litCount > 0);                          // whether any real colour was found
        if (haveColor) {                                                  // at least one lit ambient LED
            const uint8_t avgR = sumR / litCount, avgG = sumG / litCount, avgB = sumB / litCount; // compute the average colour
            amColor = DIF_Colorx{ avgR, avgG, avgB, avgR, avgG, avgB };  // stage it for the diffuser
        }

        const uint8_t amMode = EE::Get(EE_DIF_MODE_AMBIENT);            // configured diffuser mode for the ambient trigger
        const bool    difOn  = (DIF::State.Mode >= 1 && DIF::State.Mode <= DIF_MODE_MAX); // whether the diffuser is currently on

        if (amMode != 0) {                                                // ambient mode is configured to trigger the diffuser
            DIF::AutoOn(EE_DIF_MODE_AMBIENT, haveColor ? &amColor : NULL); // trigger the diffuser's ambient-source auto-on
        } else if (difOn) {                                               // not configured to trigger, but diffuser is already on from elsewhere
            DIF::PushLiveIfActive(haveColor ? &amColor : NULL);          // just re-push the live colour
        }

        return AckResult::OK;                                            // ambient mode turned on successfully
    }

    if (!Am.Status) return AckResult::BLOCKED;                          // already off - nothing to turn off

    Am.Status = false;                                                   // mark ambient mode as inactive
    SCHED::KillAllUnlocked();                                            // stop the ambient-mode fade task and anything else unlocked

    MOTION::State.Status = motON;                                       // restore motion detection
    TV::State.Status = false;                                           // ensure TV state is clear

    LED::setAll(0, 0, 0, 0);                                             // blank every LED

    updStatus("APP::cmdAmbientMode");                                   // push the status change
    updDeltaColors();                                                   // push the (now-black) colours

    DIF::AutoOff();                                                     // shut the diffuser off if no other source is active

    return AckResult::OK;                                                // ambient mode turned off successfully
}

// -- inbound dispatch ---------------------------------------------------

static AckResult g_ackResult = AckResult::OK;                       // shared result for the command currently being dispatched

/**
 * LED_SET_COLOR handler - applies a solid colour to the selected LEDs,
 * with different behaviour depending on which mode currently owns the strip.
 *
 * @param payload Raw LED_SET_COLOR payload bytes.
 * @param len     Byte length of payload.
 * @returns void — applies the colour (or sets g_ackResult) as a side effect.
 */
static void handleLedSetColor(const uint8_t *payload, size_t len) { // applies LED_SET_COLOR per the current mode
    LedSetColorPayload p{};                                             // decoded payload
    if (!Unpack(payload, len, p)) { g_ackResult = AckResult::REJECTED; return; } // malformed payload

    bool isUdpraw = UDPRAW::State.Status;                                // ambilight currently owns the strip
    bool isMotion = MOTION::State.Status > motON;                       // motion currently owns the strip

    if (isUdpraw) {                                                      // ambilight is active
        LED::UDPRAW_SetColor(p.r, p.g, p.b, LED::State.StreamBrightness); // apply the colour to the stream's non-TV zones
        updDeltaColors();                                                // flag a colour sync
        DIF_Colorx colorOverride = { p.r, p.g, p.b, p.r, p.g, p.b };    // stage this colour for the diffuser
        DIF::PushLiveIfActive(&colorOverride);                          // re-push the diffuser's live colour
        return;                                                          // done
    }

    if (isMotion) {                                                      // motion is active
        EE::Set(EE_MOTION_RANDOM_COLOR, 0);                              // an explicit colour overrides motion's random-colour mode
        LED::MOTION_SetColor(p.r, p.g, p.b, EE::Get(EE_MOTION_BRIGHTNESS)); // apply the colour to the motion-lit zones
        updDeltaColors();                                                // flag a colour sync
        return;                                                          // done
    }

    LED::setRandomColor(false);                                         // clear the "random colour pending" flag
    LED::setColorToSelected(p.r, p.g, p.b);                             // stage the colour as the target for every selected LED

    SCHED::Scratch &S = SCHED::ScratchFor(SCHED::AddTask("ChangeColor", "T_SMOOTH_CHANGE", LED::T_SMOOTH_CHANGE, SCHED::Unit::MS, SMOOTH_CHANGE_TICK_MS, 20, false)); // register the smooth-change animation task
    S.paramA = 0;   // colour mode

    if (EE::Get(EE_HB_DUAL_COLOR) != 0) {                                // HB was in dual-colour mode
        EE::Set(EE_HB_DUAL_COLOR, 0);                                    // a plain colour set switches HB back to solid
        updSettings();                                                   // push the updated setting to the app
    }

    DIF_Colorx colorOverride = { p.r, p.g, p.b, p.r, p.g, p.b };        // stage this colour for the diffuser
    DIF::PushLiveIfActive(&colorOverride);                              // re-push the diffuser's live colour

    MOTION::State.Status = motOFF;                                      // suspend motion detection - a manual colour set takes precedence
}

/**
 * LED_GET_COLOR handler - forces a full colour sync reply.
 *
 * @returns void — sends a full colour sync as a side effect.
 */
static void handleLedGetColor() {                                   // forces a full colour sync reply
    updColors_Force();                                                  // mark everything dirty and flush immediately
}

/**
 * LED_SET_DUAL_COLOR handler - applies a left/right dual colour, optionally
 * with the shake-triggered animation.
 *
 * @param payload Raw LED_SET_DUAL_COLOR payload bytes.
 * @param len     Byte length of payload.
 * @returns void — applies the dual colour (or sets g_ackResult) as a side effect.
 */
static void handleLedSetDualColor(const uint8_t *payload, size_t len) { // applies a dual-colour set with optional shake
    LedSetDualColorPayload p{};                                         // decoded payload
    if (!Unpack(payload, len, p)) { g_ackResult = AckResult::REJECTED; return; } // malformed payload

    if (UDPRAW::State.Status) { g_ackResult = AckResult::BLOCKED; return; } // ambilight owns the strip
    if (Am.Status)            { g_ackResult = AckResult::BLOCKED; return; } // ambient mode owns the strip
    if (MOTION::State.Status > motON) { g_ackResult = AckResult::BLOCKED; return; } // motion owns the strip

    LED::setRandomColor(false);                                         // clear the "random colour pending" flag
    MOTION::State.Status = motOFF;                                      // suspend motion detection - a manual dual-colour set takes precedence

    LED::State.TargetColor[0] = CRGB(p.r1, p.g1, p.b1);                 // stage the left target colour
    LED::State.TargetColor[1] = CRGB(p.r2, p.g2, p.b2);                 // stage the right target colour

    SCHED::KillAllUnlocked();                                           // clear any in-flight animation before starting a new one

    if (EE::Get(EE_HB_DUAL_COLOR) != 1) {                                // HB wasn't already in dual-colour mode
        EE::Set(EE_HB_DUAL_COLOR, 1);                                    // a dual-colour set switches HB to dual
        updSettings();                                                   // push the updated setting to the app
    }

    DIF_Colorx dualOverride = { p.r1, p.g1, p.b1, p.r2, p.g2, p.b2 };  // stage both colours for the diffuser
    DIF::PushLiveIfActive(&dualOverride);                               // re-push the diffuser's live colour

    if (p.shake) {                                                       // this was a shake-triggered dual colour
        SCHED::Scratch &S = SCHED::ScratchFor(SCHED::AddTask("ChangeDualColor", "T_SHAKE_DUAL_COLOR", LED::T_SHAKE_DUAL_COLOR, SCHED::Unit::MS, SMOOTH_CHANGE_TICK_MS, 0, false)); // register the shake-dual-colour animation task
        S.phase = 1; S.paramA = 0; S.paramB = 0;                        // initialize its scratch state
    } else {                                                             // a normal dual-colour set
        SCHED::Scratch &S = SCHED::ScratchFor(SCHED::AddTask("ChangeDualColor", "T_DUAL_COLOR", LED::T_DUAL_COLOR, SCHED::Unit::MS, SMOOTH_CHANGE_TICK_MS, 0, false)); // register the normal dual-colour animation task
        S.phase = 1;                                                     // initialize its scratch state
    }
}

/**
 * LED_GET_DUAL_COLOR handler - sends the current dual-colour telemetry.
 *
 * @returns void — sends the dual-colour telemetry as a side effect.
 */
static void handleLedGetDualColor() {                               // sends current dual-colour telemetry
    TelemDualColorPayload p{                                            // wire payload struct
        LED::State.CurrentColor[LED::UCOM(0)].r, LED::State.CurrentColor[LED::UCOM(0)].g, LED::State.CurrentColor[LED::UCOM(0)].b,
        LED::State.CurrentColor[LED::UCOM(1)].r, LED::State.CurrentColor[LED::UCOM(1)].g, LED::State.CurrentColor[LED::UCOM(1)].b
    };
    uint8_t buf[TELEM_DUAL_COLOR_SIZE];                                  // packed payload buffer
    size_t n = Pack(p, buf);                                             // pack the struct into wire bytes
    sendTelemetry(Opcode::TELEM_DUAL_COLOR, buf, n);                    // send the telemetry frame
}

/**
 * LED_SET_SELECTION handler - applies the app's LED selection bitmask.
 *
 * @param payload Raw LED_SET_SELECTION payload bytes.
 * @param len     Byte length of payload.
 * @returns void — applies the selection bitmask (or sets g_ackResult) as a side effect.
 */
static void handleLedSetSelection(const uint8_t *payload, size_t len) { // applies the LED selection bitmask
    LedSetSelectionPayload p{};                                         // decoded payload
    if (!Unpack(payload, len, p)) { g_ackResult = AckResult::REJECTED; return; } // malformed payload

    for (int i = 0; i < LED_NUM; i++) {                                  // walk every logical LED
        LED::Select(i, (p.mask[i / 8] & (1 << (i % 8))) != 0);          // apply this LED's bit from the mask
    }
    State.SelectedCacheDirty = true;                                    // the selection cache needs rebuilding
}

/**
 * LED_SET_BRIGHTNESS handler - applies brightness, with different
 * behaviour depending on which mode currently owns the strip.
 *
 * @param payload Raw LED_SET_BRIGHTNESS payload bytes.
 * @param len     Byte length of payload.
 * @returns void — applies the brightness (or sets g_ackResult) as a side effect.
 */
static void handleLedSetBrightness(const uint8_t *payload, size_t len) { // applies brightness per the current mode
    LedSetBrightnessPayload p{};                                        // decoded payload
    if (!Unpack(payload, len, p)) { g_ackResult = AckResult::REJECTED; return; } // malformed payload

    uint8_t br = constrain(p.value, 0, APP_BRIGHT);                     // clamp the requested brightness

    bool isUdpraw = UDPRAW::State.Status;                                // ambilight currently owns the strip
    bool isMotion = MOTION::State.Status > motON;                       // motion currently owns the strip

    if (isUdpraw) {                                                      // ambilight is active
        LED::UDPRAW_SetColor(LED::State.StreamColor.r, LED::State.StreamColor.g, LED::State.StreamColor.b, br); // re-apply the stream colour at the new brightness
        updDeltaColors();                                                // flag a colour sync
        DIF_Colorx colorOverride = { LED::State.StreamColor.r, LED::State.StreamColor.g, LED::State.StreamColor.b,
                                     LED::State.StreamColor.r, LED::State.StreamColor.g, LED::State.StreamColor.b }; // stage the stream colour for the diffuser
        DIF::PushLiveIfActive(&colorOverride);                          // re-push the diffuser's live colour
        return;                                                          // done
    }

    if (isMotion) { g_ackResult = AckResult::BLOCKED; return; }         // motion owns the strip - brightness changes blocked

    LED::setBrightnessToSelected(br);                                   // stage the brightness as the target for every selected LED

    SCHED::Scratch &S = SCHED::ScratchFor(SCHED::AddTask("ChangeBrightness", "T_SMOOTH_CHANGE", LED::T_SMOOTH_CHANGE, SCHED::Unit::MS, SMOOTH_CHANGE_TICK_MS, 50, false)); // register the smooth-change animation task
    S.paramA = 1;   // brightness mode

    MOTION::State.Status = motOFF;                                      // suspend motion detection - a manual brightness set takes precedence
}

/**
 * LED_SET_ENABLE handler - toggles the global LED-strip enabled state.
 *
 * @returns void — toggles the enable state as a side effect.
 */
static void handleLedSetEnable() {                                  // toggles the LED subsystem's enabled state
    LED::State.Enabled = !LED::State.Enabled;                          // flip the enable flag

    if (!LED::State.Enabled) {                                          // just disabled
        TV::State.Status     = false;                                   // clear TV state
        MOTION::State.Status = motOFF;                                  // suspend motion detection
        UDPRAW::State.Status = false;                                   // clear ambilight state

        LED::ForceOffAndKillTasks("Enable_Disable");                    // force every LED off and kill all animation tasks
        DIF::Shutdown();                                                 // shut the diffuser off

        updDeltaColors();                                                // flag a colour sync
    } else {                                                             // just re-enabled
        MOTION::State.Status = motON;                                   // restore motion detection
    }

    updStatus("APP::cmdEnableDisable");                                 // push the status change
}

/**
 * DIFFUSER_TURN_ON handler - validates and forwards a diffuser turn-on
 * request, guarded against an already-active real trigger source.
 *
 * @param payload  Raw payload bytes: mode(1) + effect(1).
 * @param len      Byte length of payload.
 * @param relaySeq App-side sequence id to relay the eventual ACK to.
 * @returns void — forwards the turn-on command (or sets g_ackResult) as a side effect.
 */
static void handleDiffuserTurnOn(const uint8_t *payload, size_t len, uint8_t relaySeq) { // validates and forwards a diffuser turn-on
    if (DIF::ActiveModeSetting() == 0xFF) { g_ackResult = AckResult::BLOCKED; return; } // no real trigger source active - manual turn-on not allowed
    if (len < 2) { g_ackResult = AckResult::REJECTED; return; }        // malformed payload

    uint8_t mode   = payload[0];                                        // requested dispense mode
    uint8_t effect = payload[1];                                        // requested dispense effect
    if (mode > DIF_MODE_MAX || effect > DIF_EFFECT_COUNT) { g_ackResult = AckResult::REJECTED; return; } // out of range

    DIF::ArmRelay(relaySeq);                                            // arm this command's ACK to relay to the app
    DIF::TurnOn(mode, effect);                                          // forward the turn-on command
}

/**
 * DIFFUSER_PARFUM_START handler - validates and forwards a parfum-mode
 * start request.
 *
 * @param payload  Raw DiffuserParfumStartPayload bytes.
 * @param len      Byte length of payload.
 * @param relaySeq App-side sequence id to relay the eventual ACK to.
 * @returns void — forwards the parfum-start command (or sets g_ackResult) as a side effect.
 */
static void handleDiffuserParfumStart(const uint8_t *payload, size_t len, uint8_t relaySeq) { // validates and forwards a parfum start
    DiffuserParfumStartPayload p{};                                     // decoded payload
    if (!Unpack(payload, len, p)) { g_ackResult = AckResult::REJECTED; return; } // malformed payload
    if (p.minutes > DIF_PARFUM_MAX_MIN) { g_ackResult = AckResult::REJECTED; return; } // duration out of range
    if (p.mode < 1 || p.mode > DIF_MODE_MAX) { g_ackResult = AckResult::REJECTED; return; } // mode out of range

    DIF::ArmRelay(relaySeq);                                            // arm this command's ACK to relay to the app
    DIF::Parfum(p.minutes, p.mode);                                     // forward the parfum-start command
}

/**
 * DIAG_HEALTH categories - real, distinct dumps (not the original 22-item
 * per-module '"K" debug switch, which never had a wire opcode in this
 * protocol to begin with - see Debug.h's class doc). Kept small and
 * honest: each one prints genuinely different fields, unlike the app's
 * old debug grid where every entry collapsed to this same HEALTH block
 * regardless of which was tapped.
 */
enum DiagCategory {                                                    // DIAG_HEALTH sub-category ids
    DIAG_CAT_HEALTH  = 0,                                                // general health summary
    DIAG_CAT_NETWORK = 1,                                                // WiFi/MQTT/RTC diagnostics
    DIAG_CAT_LED     = 2,                                                // LED subsystem diagnostics
    DIAG_CAT_MOTION  = 3,                                                // motion diagnostics
    DIAG_CAT_TV      = 4,                                                // TV diagnostics
    DIAG_CAT_TASK    = 5,                                                // scheduler diagnostics
    DIAG_CAT_EEPROM  = 6,                                                // EEPROM settings diagnostics
};

/**
 * Logs a general health summary: uptime, WiFi, free RAM, LED/TV/diffuser
 * state, EEPROM save status.
 *
 * @returns void — logs the health summary as a side effect.
 */
static void diagHealth() {                                          // logs a health summary (uptime, WiFi, RAM, states)
    bool wifiOk = (WiFi.status() == WL_CONNECTED);                     // current WiFi connectivity
    bool ramOk  = (getFreeRam() >= 4000);                               // whether free RAM is above the healthy floor
    unsigned long s = millis() / 1000UL;                                // uptime, seconds
    unsigned long d = s / 86400UL, h = (s % 86400UL) / 3600UL, m = (s % 3600UL) / 60UL, r = s % 60UL; // uptime broken into d/h/m/s
    termMsgLog(APP_LOG_INF, APP_SRC_SYS, "APP", "DiagHealth", "==== HEALTH SUMMARY ===="); // section header
    termMsgLog(APP_LOG_INF, APP_SRC_SYS, "APP", "DiagHealth", "Uptime [%lud %02luh %02lum %02lus]", d, h, m, r); // uptime line
    termMsgLog(APP_LOG_INF, APP_SRC_NET, "APP", "DiagHealth", "WiFi [%s] (%d dBm)", wifiOk ? "OK" : "DOWN", (int)WiFi.RSSI()); // WiFi line
    termMsgLog(APP_LOG_INF, APP_SRC_SYS, "APP", "DiagHealth", "RAM free [%d] of [%d] B%s", getFreeRam(), ARD_RAM_TOTAL, ramOk ? "" : " [LOW]"); // RAM line
    termMsgLog(APP_LOG_INF, APP_SRC_LED, "APP", "DiagHealth", "LEDs [%s]", LED::State.Enabled ? "enabled" : "disabled"); // LED enabled line
    termMsgLog(APP_LOG_INF, APP_SRC_TV,  "APP", "DiagHealth", "TV [%s]", TV::State.Status ? "on" : "off"); // TV line
    termMsgLog(APP_LOG_INF, APP_SRC_DIF, "APP", "DiagHealth", "Diffuser mode [%d] parfum [%d] min", DIF::State.Mode, DIF::State.ParfumMin); // diffuser line
    termMsgLog(APP_LOG_INF, APP_SRC_EE,  "APP", "DiagHealth", "EEPROM [%s]", (EE::State.tID != SCHED::TASK_ID_NONE) ? "save pending" : "up to date"); // EEPROM line
    termMsgLog(APP_LOG_INF, APP_SRC_SYS, "APP", "DiagHealth", "==== %s ====", (wifiOk && ramOk) ? "ALL OK" : "ISSUES FOUND"); // section footer
}

/**
 * Logs WiFi/MQTT/RTC/uptime diagnostics.
 *
 * @returns void — logs the network diagnostics as a side effect.
 */
static void diagNetwork() {                                         // logs WiFi/MQTT/RTC/uptime diagnostics
    IPAddress ip = WiFi.localIP();                                     // current local IP
    static const char* RTC_NAME[] = { "OK", "RETRY", "RETRYING" };    // RTC status id -> display name
    termMsgLog(APP_LOG_INF, APP_SRC_NET, "APP", "DiagNetwork", "==== NETWORK ===="); // section header
    termMsgLog(APP_LOG_INF, APP_SRC_NET, "APP", "DiagNetwork", "WiFi [%s] IP [%d.%d.%d.%d] RSSI [%d] dBm",
        (WiFi.status() == WL_CONNECTED) ? "OK" : "DOWN", ip[0], ip[1], ip[2], ip[3], (int)WiFi.RSSI()); // WiFi/IP/RSSI line
    termMsgLog(APP_LOG_INF, APP_SRC_SYS, "APP", "DiagNetwork", "MQTT [%s]", MQTT::State.Up ? "up" : "down"); // MQTT line
    termMsgLog(APP_LOG_INF, APP_SRC_RTC, "APP", "DiagNetwork", "RTC [%s] date [%02d/%02d/%d] time [%02d:%02d:%02d]",
        (RTC_Status <= rtcRETRYING) ? RTC_NAME[RTC_Status] : "?",
        NET::Date.time[_DD], NET::Date.time[_MM], NET::Date.time[_YY],
        NET::Date.time[_HH], NET::Date.time[_MI], NET::Date.time[_SS]); // RTC status/date/time line
    {
        unsigned long s = millis() / 1000UL;                            // uptime, seconds
        unsigned long d = s / 86400UL, h = (s % 86400UL) / 3600UL, m = (s % 3600UL) / 60UL, r = s % 60UL; // uptime broken into d/h/m/s
        termMsgLog(APP_LOG_INF, APP_SRC_SYS, "APP", "DiagNetwork", "Uptime [%lud %02luh %02lum %02lus]", d, h, m, r); // uptime line
    }
}

/**
 * Resolves the display name of the LED zone a given logical index belongs to.
 *
 * @param i Logical LED index.
 * @returns The zone's display name.
 */
static const char* diagLedZoneName(int i) {                        // returns the zone name for a LED index
    if (i < LED_START_I_COM)  return "TV";                             // TV zone
    if (i < LED_START_I_UCOM) return "COM";                            // COM zone
    if (i < LED_START_I_BED)  return "UCOM";                           // UCOM zone
    if (i < LED_START_I_LAMP) return "BED";                            // BED zone
    if (i < LED_START_I_HB)   return "LAMP";                           // LAMP zone
    return "HB";                                                        // HB zone
}

/**
 * Full per-pixel colour dump, run-length compressed (consecutive same-zone
 * pixels sharing an exact colour collapse to one line) so a solid-colour
 * strip prints as a handful of lines instead of LED_NUM_TOTAL of them -
 * same compression idea as flushColorSync()'s FILL records, just as
 * human-readable text instead of the wire encoding.
 *
 * @returns void — logs the compressed colour dump as a side effect.
 */
static void diagLedColors() {                                       // logs a run-length compressed per-pixel colour dump
    int i = 0;                                                          // scan cursor
    while (i < LED_NUM_TOTAL) {                                         // walk every physical LED
        const CRGB c = LED::State.CurrentColor[i];                      // this run's starting colour
        const char *zone = diagLedZoneName(i);                          // this run's zone
        int run = 1;                                                     // length of the matching-colour run starting at i
        while (i + run < LED_NUM_TOTAL
               && diagLedZoneName(i + run) == zone
               && LED::State.CurrentColor[i + run].r == c.r
               && LED::State.CurrentColor[i + run].g == c.g
               && LED::State.CurrentColor[i + run].b == c.b) {
            run++;                                                       // extend the run while zone and colour keep matching
        }
        if (run > 1) {                                                   // a real run - log it compressed
            termMsgLog(APP_LOG_INF, APP_SRC_LED, "APP", "DiagLed", "  [%d-%d] %s x%d = [%d,%d,%d] br=[%d]",
                i, i + run - 1, zone, run, c.r, c.g, c.b, LED::State.CurrentBrightness[i]); // log the compressed run
        } else {                                                         // a single distinct pixel
            termMsgLog(APP_LOG_INF, APP_SRC_LED, "APP", "DiagLed", "  [%d] %s = [%d,%d,%d] br=[%d]",
                i, zone, c.r, c.g, c.b, LED::State.CurrentBrightness[i]); // log the single pixel
        }
        i += run;                                                        // advance past the run
    }
}

/**
 * Logs the LED subsystem diagnostics summary (enabled state, zone sizes,
 * ambilight state, and the full colour dump).
 *
 * @returns void — logs the LED diagnostics as a side effect.
 */
static void diagLed() {                                             // logs LED subsystem diagnostics summary
    termMsgLog(APP_LOG_INF, APP_SRC_LED, "APP", "DiagLed", "==== LED ===="); // section header
    termMsgLog(APP_LOG_INF, APP_SRC_LED, "APP", "DiagLed", "Enabled [%s]", LED::State.Enabled ? "yes" : "no"); // enabled line
    termMsgLog(APP_LOG_INF, APP_SRC_LED, "APP", "DiagLed", "Strips TV:%d COM:%d UCOM:%d BED:%d LAMP:%d HB:%d total:%d",
        LED_TV_NUM, LED_COM_NUM, LED_UCOM_NUM, LED_BED_NUM, LED_LAMP_NUM, LED_HB_NUM, LED_NUM_TOTAL); // zone size line
    termMsgLog(APP_LOG_INF, APP_SRC_UDPRAW, "APP", "DiagLed", "Ambilight [%s]", UDPRAW::State.Status ? "ON" : "OFF"); // ambilight state line
    diagLedColors();                                                    // log the full compressed colour dump
}

/**
 * Logs motion status and lux level.
 *
 * @returns void — logs the motion diagnostics as a side effect.
 */
static void diagMotion() {                                          // logs motion status and lux level
    static const char* MOTION_NAME[] = { "AUTOOFF", "OFF", "ON", "COM", "BED" }; // status id -> display name
    uint8_t st = (uint8_t)MOTION::State.Status;                        // current motion status
    termMsgLog(APP_LOG_INF, APP_SRC_MOTION, "APP", "DiagMotion", "==== MOTION ===="); // section header
    termMsgLog(APP_LOG_INF, APP_SRC_MOTION, "APP", "DiagMotion", "Status [%s]", (st < 5) ? MOTION_NAME[st] : "?"); // status line
    termMsgLog(APP_LOG_INF, APP_SRC_LUX, "APP", "DiagMotion", "Lux level [%d]", LISENS::State.Lux); // lux line
}

/**
 * Logs TV status, pin reading, and transitioning state.
 *
 * @returns void — logs the TV diagnostics as a side effect.
 */
static void diagTv() {                                              // logs TV status/pin/transitioning state
    termMsgLog(APP_LOG_INF, APP_SRC_TV, "APP", "DiagTv", "==== TV ===="); // section header
    termMsgLog(APP_LOG_INF, APP_SRC_TV, "APP", "DiagTv", "Status [%s] pin [%d] transitioning [%s]",
        TV::State.Status ? "ON" : "OFF", TV::State.PinValue, TV::State.Transitioning ? "yes" : "no"); // status/pin/transitioning line
}

/**
 * Logs scheduler task counts and a full active-task dump.
 *
 * @returns void — logs the task diagnostics as a side effect.
 */
static void diagTask() {                                            // logs scheduler task counts and active dump
    termMsgLog(APP_LOG_INF, APP_SRC_TASK, "APP", "DiagTask", "==== SCHEDULER ===="); // section header
    termMsgLog(APP_LOG_INF, APP_SRC_TASK, "APP", "DiagTask", "Active [%d] peak [%d] total created [%lu]",
        (int)SCHED::TaskCount(), (int)SCHED::MaxTaskCountEverSeen(), (unsigned long)SCHED::TotalTasksCreated()); // task count line
    SCHED::DumpActive();                                               // log every active task's details
}

/**
 * Every EEPROM-backed setting, id/name/current-value - one line per entry,
 * via EE::getDefByIndex() (the same accessor Eeprom.cpp itself uses; the
 * raw EE_SETTINGS_TABLE array is file-scoped to Eeprom.cpp, not directly
 * reachable from here). EE::Get() reads the live in-RAM mirror, not a
 * fresh EEPROM read - same value the rest of the firmware is acting on.
 *
 * @returns void — logs every EEPROM setting as a side effect.
 */
static void diagEeprom() {                                          // logs every EEPROM setting id/name/value
    termMsgLog(APP_LOG_INF, APP_SRC_EE, "APP", "DiagEeprom", "==== EEPROM (%d settings) ====", EE_MEM_X); // section header
    termMsgLog(APP_LOG_INF, APP_SRC_EE, "APP", "DiagEeprom", "Save [%s]", (EE::State.tID != SCHED::TASK_ID_NONE) ? "PENDING" : "up to date"); // save status line
    for (int i = 0; i < EE_MEM_X; i++) {                                // walk every setting
        const EE_SettingDef *def = EE::getDefByIndex((uint8_t)i);      // this setting's definition
        if (!def) continue;                                             // shouldn't happen, guard anyway
        termMsgLog(APP_LOG_INF, APP_SRC_EE, "APP", "DiagEeprom", "  id=[%d] %-24s = %d%s",
            (int)def->id, def->name, (int)EE::Get(def->id), def->type == EE_TYPE_ONOFF ? (EE::Get(def->id) ? " [ON]" : " [OFF]") : ""); // log this setting's id/name/value
    }
}

/**
 * SET_TEST_FAULTS handler - mask=0 clears the override (back to real
 * detection), any other value forces exactly that mask. _txF_init=false
 * forces the next pushFaults() to treat this as a change and resend
 * immediately, rather than waiting for something else to also change.
 *
 * @param payload Raw SetTestFaultsPayload bytes.
 * @param len     Byte length of payload.
 * @returns void — applies/clears the forced fault mask override as a side effect.
 */
static void handleSetTestFaults(const uint8_t *payload, size_t len) { // applies/clears the forced fault mask override
    SetTestFaultsPayload p{};                                          // decoded payload
    if (!Unpack(payload, len, p)) { g_ackResult = AckResult::REJECTED; return; } // malformed payload
    _testFaultsActive = (p.mask != 0);                                  // active only if a non-zero mask was given
    _testFaultsMask   = p.mask;                                          // store the forced mask
    _txF_init = false;                                                  // force the next push to treat this as a change
    pushFaults();                                                       // push the forced mask immediately
}

/**
 * Dispatches one fully-parsed frame. Sets g_ackResult (default OK) as its
 * outcome; RELAY-tier opcodes arm DifLink's relay instead of resolving
 * the ack immediately - see the tail of dispatchFrame().
 *
 * @param opcode   Opcode to dispatch.
 * @param payload  Payload bytes.
 * @param len      Byte length of payload.
 * @param relaySeq App-side sequence id to relay a diffuser ACK to, or 0xFF for none.
 * @returns void — routes to the matching handler as a side effect.
 */
static void dispatch(Opcode opcode, const uint8_t *payload, size_t len, uint8_t relaySeq) { // routes one opcode to its handler
    DLOGV_APP("opcode [%d] len [%d] relaySeq [%d]", (int)opcode, (int)len, (int)relaySeq); // verbose log of the dispatch
    switch (opcode) {                                                    // route by opcode
        case Opcode::HELLO:                                               // handshake
            cmdConnected(State.RxProtocol);                               // perform the full HELLO sync
            break;

        case Opcode::KEEPALIVE:                                           // liveness ping
            break;   // liveness only

        case Opcode::DIAG_HEALTH: {                                       // diagnostic dump request
            Proto::DiagHealthPayload p{};                                  // decoded payload
            uint8_t category = (len >= Proto::DIAG_HEALTH_SIZE && Proto::Unpack(payload, len, p)) ? p.category : DIAG_CAT_HEALTH; // requested category, default to HEALTH
            switch (category) {                                            // dispatch to the matching diag function
                case DIAG_CAT_NETWORK: diagNetwork(); break;
                case DIAG_CAT_LED:     diagLed();     break;
                case DIAG_CAT_MOTION:  diagMotion();  break;
                case DIAG_CAT_TV:      diagTv();      break;
                case DIAG_CAT_TASK:    diagTask();    break;
                case DIAG_CAT_EEPROM:  diagEeprom();  break;
                default:                diagHealth(); break;
            }
            break;
        }

        case Opcode::WIDGET_STATUS_QUERY:                                 // widget background-fetch query
            handleWidgetStatusQuery();                                    // answer with the widget status frame
            break;

        case Opcode::LED_SET_COLOR:       handleLedSetColor(payload, len);      break; // solid colour set
        case Opcode::LED_GET_COLOR:       handleLedGetColor();                  break; // colour sync request
        case Opcode::LED_SET_DUAL_COLOR:  handleLedSetDualColor(payload, len);  break; // dual colour set
        case Opcode::LED_GET_DUAL_COLOR:  handleLedGetDualColor();              break; // dual colour telemetry request
        case Opcode::LED_SET_SELECTION:   handleLedSetSelection(payload, len);  break; // selection bitmask set
        case Opcode::LED_SET_BRIGHTNESS:  handleLedSetBrightness(payload, len); break; // brightness set
        case Opcode::LED_SET_ENABLE:      handleLedSetEnable();                 break; // enable/disable toggle

        case Opcode::SETTINGS_READ_ALL:                                   // full settings dump request
            updSettings();                                                 // send every setting
            updStatus("APP::cmdSettings");                                // also refresh status
            break;

        case Opcode::SETTINGS_READ_ONE: {                                 // single setting read request
            SettingsReadOnePayload q{};                                    // decoded payload
            if (!Unpack(payload, len, q) || q.id >= EE_MEM_X) { g_ackResult = AckResult::REJECTED; break; } // malformed or out-of-range id
            TelemSettingsOnePayload p{ q.id, EE::Get(q.id) };             // wire payload struct
            uint8_t buf[TELEM_SETTINGS_ONE_SIZE];                          // packed payload buffer
            size_t n = Pack(p, buf);                                       // pack the struct into wire bytes
            sendTelemetry(Opcode::TELEM_SETTINGS_ONE, buf, n);            // send the telemetry frame
            break;
        }

        case Opcode::SETTINGS_WRITE:                                      // one or more setting writes
            g_ackResult = applySettingsWrite(payload, len);               // validate and apply
            break;

        case Opcode::SET_AMBIENT_MODE: {                                  // ambient mode toggle
            SetAmbientModePayload q{};                                     // decoded payload
            if (!Unpack(payload, len, q)) { g_ackResult = AckResult::REJECTED; break; } // malformed payload
            g_ackResult = applyAmbientMode(q.on != 0);                    // apply the requested state
            break;
        }

        case Opcode::SET_TEST_MODE: {                                     // test mode set
            SetTestModePayload q{};                                        // decoded payload
            if (!Unpack(payload, len, q) || q.mode > _testmode_motionBed) { g_ackResult = AckResult::REJECTED; break; } // malformed or out-of-range mode
            applyTestMode(q.mode);                                         // latch the new test mode
            break;
        }

        case Opcode::SET_TEST_DIFFUSER: {                                 // diffuser test action
            SetTestDiffuserPayload q{};                                    // decoded payload
            if (!Unpack(payload, len, q)) { g_ackResult = AckResult::REJECTED; break; } // malformed payload
            g_ackResult = cmdTestDiffuser(q.value, relaySeq);             // exercise the diffuser
            if (g_ackResult == AckResult::OK) applyTestMode((q.value == 0x00) ? ((TestMode == _testmode_dif) ? _testmode_none : TestMode) : _testmode_dif); // sync the test-mode indicator
            break;
        }

        case Opcode::SET_TEST_LUX: {                                      // forced lux level
            SetTestLuxPayload q{};                                         // decoded payload
            if (!Unpack(payload, len, q)) { g_ackResult = AckResult::REJECTED; break; } // malformed payload
            g_ackResult = cmdTestLux(q.level);                             // force the level
            if (g_ackResult == AckResult::OK) applyTestMode(_testmode_lux); // sync the test-mode indicator
            break;
        }

        case Opcode::SET_TELNET_ENABLE: {                                 // SmartTV telnet server toggle
            // UDP-only: Telnet is a same-LAN diagnostic tool, so its
            // controls are deliberately not reachable from MQTT (a cloud
            // broker link, potentially off-LAN) - also keeps it reachable
            // via the app's direct UDP link even while MQTT is suspended
            // during an active UDPRAW stream (see .ino's MQTT-suspend
            // comment).
            if (State.RxProtocol != APP_TRANSPORT_UDP) { g_ackResult = AckResult::REJECTED; break; } // reject if not received over local UDP
            SetTelnetEnablePayload q{};                                    // decoded payload
            if (!Unpack(payload, len, q)) { g_ackResult = AckResult::REJECTED; break; } // malformed payload
            TELNET::SetEnabled(q.on != 0);                                 // toggle the telnet server
            termMsgLog(APP_LOG_WRN, APP_SRC_SYS, "APP", "SetTelnetEnable", "Telnet console [%s]", q.on ? "ENABLED" : "disabled"); // log the change
            break;
        }

        case Opcode::SET_TELNET_VERBOSITY: {                              // telnet mirror verbosity level
            if (State.RxProtocol != APP_TRANSPORT_UDP) { g_ackResult = AckResult::REJECTED; break; }  // UDP-only, see SET_TELNET_ENABLE above
            SetTelnetVerbosityPayload q{};                                 // decoded payload
            if (!Unpack(payload, len, q)) { g_ackResult = AckResult::REJECTED; break; } // malformed payload
            if (q.level > 2) { g_ackResult = AckResult::CLAMPED; q.level = 2; } // clamp out-of-range levels
            TELNET::SetVerbosity(q.level);                                  // apply the new verbosity level
            static const char* VERBOSITY_NAME[] = { "normal", "debug", "verbose" }; // level id -> display name
            termMsgLog(APP_LOG_WRN, APP_SRC_SYS, "APP", "SetTelnetVerbosity", "Telnet verbosity [%s]", VERBOSITY_NAME[q.level]); // log the change
            break;
        }

        case Opcode::SET_DEBUG_FLAGS: {                                   // per-module runtime debug flag set
            SetDebugFlagsPayload q{};                                      // decoded payload
            if (!Unpack(payload, len, q) || q.module >= DBG::MOD_COUNT) { g_ackResult = AckResult::REJECTED; break; } // malformed or out-of-range module
            DBG::Set((DBG::Module)q.module, q.normal != 0, q.verbose != 0); // apply the new flag state
            termMsgLog(APP_LOG_WRN, APP_SRC_SYS, "APP", "SetDebugFlags", "module [%d] normal [%d] verbose [%d]", (int)q.module, (int)q.normal, (int)q.verbose); // log the change
            sendTelemDebugFlags();                                         // push the updated masks
            break;
        }

        case Opcode::DEBUG_FLAGS_QUERY: {                                 // debug flags state query
            sendTelemDebugFlags();                                         // push the current masks
            break;
        }

        case Opcode::SET_TEST_FAULTS: {                                   // forced fault mask override
            handleSetTestFaults(payload, len);                             // apply/clear the override
            break;
        }

        case Opcode::SET_MQTT_CREDENTIALS: {                              // MQTT credential provisioning
            // payload: userLen(1B)+user+passLen(1B)+pass, raw bytes (01_PROTOCOL.md SS3)
            if (len < 2) { g_ackResult = AckResult::REJECTED; break; }    // too short to even hold the length prefixes
            uint8_t userLen = payload[0];                                  // username length prefix
            if (len < (size_t)(1 + userLen + 1)) { g_ackResult = AckResult::REJECTED; break; } // too short for the declared username
            uint8_t passLen = payload[1 + userLen];                        // password length prefix
            if (len < (size_t)(1 + userLen + 1 + passLen)) { g_ackResult = AckResult::REJECTED; break; } // too short for the declared password
            char user[MQTTCRED_USER_MAX + 1];                              // decoded username buffer
            char pass[MQTTCRED_PASS_MAX + 1];                              // decoded password buffer
            uint8_t uCopy = min(userLen, (uint8_t)MQTTCRED_USER_MAX);      // clamp the username copy length
            uint8_t pCopy = min(passLen, (uint8_t)MQTTCRED_PASS_MAX);      // clamp the password copy length
            memcpy(user, payload + 1, uCopy); user[uCopy] = '\0';         // copy + terminate the username
            memcpy(pass, payload + 2 + userLen, pCopy); pass[pCopy] = '\0'; // copy + terminate the password
            g_ackResult = MQTTCRED::SetCredentials(user, pass);            // verify + (on success) adopt the pair
            break;
        }

        case Opcode::DIFFUSER_STATUS_QUERY: {                             // diffuser status request
            DiffuserStatusQueryPayload q{};                                 // decoded payload
            bool verbose = Unpack(payload, len, q) ? (q.verbose != 0) : true; // whether to force every dirty-gated field to resend
            DIF::ArmRelay(relaySeq);                                        // arm this command's ACK to relay to the app
            DIF::RequestStatus(verbose);                                    // send the status query to the diffuser
            if (verbose && DIF::State.ParfumMin > 0) {                     // a verbose query with an active parfum window
                TelemParfumRemainingPayload pr{ DIF::State.ParfumMin };     // wire payload struct
                uint8_t buf[TELEM_PARFUM_REMAINING_SIZE];                    // packed payload buffer
                sendTelemetry(Opcode::TELEM_PARFUM_REMAINING, buf, Pack(pr, buf)); // force-resend the parfum minutes too
            }
            break;
        }

        case Opcode::DIFFUSER_HISTORY_QUERY:                              // diffuser refill history request
            DIF::ArmRelay(relaySeq);                                       // arm this command's ACK to relay to the app
            DIF::RequestHistory();                                         // send the history query to the diffuser
            break;

        case Opcode::DIFFUSER_HISTORY_REMOVE: {                           // diffuser history entry removal
            DiffuserHistoryRemovePayload q{};                               // decoded payload
            if (!Unpack(payload, len, q)) { g_ackResult = AckResult::REJECTED; break; } // malformed payload
            DIF::RemoveHistoryEntry(q.index, relaySeq);                    // forward the removal request
            break;
        }

        case Opcode::DIFFUSER_MANUAL_REFILL:                               // manual refill notification
            DIF::ArmRelay(relaySeq);                                       // arm this command's ACK to relay to the app
            DIF::ManualRefill();                                           // forward the notification
            break;

        case Opcode::DIFFUSER_SHUTDOWN:                                    // diffuser shutdown
            DIF::ArmRelay(relaySeq);                                       // arm this command's ACK to relay to the app
            DIF::Shutdown();                                               // forward the shutdown command
            break;

        case Opcode::DIFFUSER_TURN_ON:                                     // diffuser turn-on
            handleDiffuserTurnOn(payload, len, relaySeq);                  // validate and forward
            break;

        case Opcode::DIFFUSER_PARFUM_START:                                 // parfum-mode start
            handleDiffuserParfumStart(payload, len, relaySeq);             // validate and forward
            break;

        case Opcode::DIFFUSER_PARFUM_CANCEL:                                // parfum-mode cancel
            DIF::ArmRelay(relaySeq);                                       // arm this command's ACK to relay to the app
            DIF::ParfumCancel();                                            // forward the cancel command
            break;

        default:                                                            // unrecognized opcode
            g_ackResult = AckResult::UNSUPPORTED;                          // report unsupported
            break;
    }
}

/**
 * Entry point for a fully-received binary frame's payload, shared by UDP's
 * own Loop() and MQTT::Dispatch(). Wakes from suspend, defers the next
 * keep-alive, de-dups a retransmitted seq (re-acks without re-running,
 * unless a diffuser relay is still pending for it), enforces the single-
 * active-transport gate (everything except HELLO is dropped on the
 * inactive transport), dispatches, then sends the ACK - deferred if a
 * DIFFUSER_* relay is still awaiting the diffuser's own reply.
 *
 * @param data      Raw frame bytes.
 * @param len       Byte length of data.
 * @param transport Transport this frame arrived on (APP_TRANSPORT_UDP/MQTT).
 * @returns void — parses, dedups, dispatches, and ACKs the frame as a side effect.
 */
void dispatchFrame(const uint8_t *data, int len, uint8_t transport) { // parses a frame, dedups, dispatches, sends ACK
    ParsedFrame f = ParseFrame(data, (size_t)len);                     // parse the raw bytes into a structured frame
    if (!f.ok) {                                                        // malformed frame
        DLOG_APP("malformed frame, [%d] bytes, transport [%d]", len, (int)transport); // log the failure
        return;                                                          // nothing more to do
    }
    DLOG_APP("frame opcode [%d] seq [%d] transport [%d] suspended=[%d]", (int)f.opcode, (int)f.seq, (int)transport, (int)State.Suspended); // log the frame

    if (State.Suspended) State.Suspended = false;                     // any real frame wakes the link from suspend
    SCHED::ResetTime(State.KeepAliveID);                               // defer the next keepalive - this frame proves the link is live

    if (f.opcode == (uint8_t)Opcode::KEEPALIVE) return;                // liveness only, nothing further to do

    State.RxProtocol = transport;                                      // remember which transport this frame arrived on

    if (f.opcode != (uint8_t)Opcode::HELLO && State.RxProtocol != State.ActiveProtocol) return; // drop non-HELLO frames on the inactive transport

    bool wantAck = (f.flags & (uint8_t)Flag::ACK_REQ) != 0;            // whether the sender wants an ACK

    if (wantAck && State.LastSeqValid && f.seq == State.LastSeq
            && (uint32_t)(TimeNow - State.LastSeqTime) < APP_ACK_DEDUP_MS) { // this is a retransmit of the last-processed seq, within the dedup window
        if (!DIF::IsAppSeqPending(f.seq)) sendAck(f.seq, State.LastSeqResult); // re-ack with the cached result without re-running, unless a relay is still pending
        return;                                                          // don't re-dispatch
    }

    g_ackResult = AckResult::OK;                                        // reset the shared result before dispatching

    PROFILE::Arm(PROFILE::REASON_APP_MSG);                              // arm a timing-profiler window for this message
    dispatch((Opcode)f.opcode, f.payload, f.payloadLen, wantAck ? f.seq : 0xFF); // route to the matching handler

    updStatus("APP::dispatchFrame");                                    // push any resulting status changes

    if (wantAck) {                                                       // the sender wants an ACK
        State.LastSeq       = f.seq;                                     // cache this seq for future dedup
        State.LastSeqValid  = true;                                      // mark the cache as valid
        State.LastSeqResult = (uint8_t)g_ackResult;                      // cache the result for future dedup
        State.LastSeqTime   = TimeNow;                                   // cache the timestamp for the dedup window

        if (!DIF::IsAppSeqPending(f.seq)) sendAck(f.seq, (uint8_t)g_ackResult); // send the ACK now, unless a diffuser relay is still pending
    }
}

/**
 * Thin wrapper over MQTTCRED::SetCredentials, exposed for other modules
 * that need to provision credentials without depending on MqttCred.h directly.
 *
 * @param user Candidate MQTT username.
 * @param pass Candidate MQTT password.
 * @returns The verify/adopt result from MQTTCRED::SetCredentials().
 */
Proto::AckResult SaveMqttCredentials(const char *user, const char *pass) { // thin wrapper over MQTTCRED::SetCredentials
    return MQTTCRED::SetCredentials(user, pass);                       // delegate directly
}

// -- entry points ---------------------------------------------------------

/**
 * Opens the APP UDP socket on APP_UDP_PORT. Call after any WiFi reconnect.
 *
 * @returns void — (re)opens the app-link UDP socket as a side effect.
 */
void UdpSet() {                                                      // opens the APP UDP socket on APP_UDP_PORT
    APP_UDP.begin(APP_UDP_PORT);                                        // bind the socket
}

/**
 * Initializes the session id, resets link state, opens the UDP socket if
 * WiFi is already up, and registers the watchdog background tasks. Call
 * once in setup().
 *
 * @returns void — initializes the app-link subsystem as a side effect.
 */
void Setup() {                                                       // inits session id, registers watchdog tasks
    State.SessionId    = (uint16_t)random(0x0001, 0xFFFF);            // roll a fresh session id for this boot
    State.Suspended    = false;                                        // start unsuspended
    State.KeepAliveID  = SCHED::TASK_ID_NONE;                          // no keepalive task registered yet

    if (NET::IsConnected()) {                                          // WiFi already up
        UdpSet();                                                       // open the socket now
    }

    SCHED::AddTask("APP_Setup", "T_WatchdogCheck", T_WatchdogCheck, SCHED::Unit::MS, APP_WATCHDOG_MS, 0, true); // register the stale-IP watchdog
    SCHED::AddTask("APP_Setup", "T_DebugFlagsWatchdog", T_DebugFlagsWatchdog, SCHED::Unit::MS, DEBUG_FLAGS_CHECK_MS, 0, true); // register the debug-flags watchdog
}

/**
 * Receives and dispatches one incoming UDP frame per loop() iteration.
 * Round-robin polled (every 3rd call) same as the original, sharing the
 * loop() cycle fairly with DifLink's own poll phase.
 *
 * @returns void — receives and dispatches one UDP frame as a side effect.
 */
void Loop() {                                                        // round-robin polls and dispatches one incoming UDP frame
    if (!NET::Connected_Cached()) return;                              // no WiFi - nothing to receive

    static uint8_t udpPollPhase = 0;                                    // rotating phase counter, throttles polling
    if (++udpPollPhase % 3 != 0) return;                                // only poll on every 3rd call

    int pkSize = APP_UDP.parsePacket();                                 // check for (and begin reading) a waiting packet
    if (pkSize <= 0) return;                                            // nothing waiting

    if (pkSize >= APP_UDP_MAX_BUFFER_SIZE) { APP_UDP.flush(); return; } // oversized packet, discard it

    APP_RECV_IP = APP_UDP.remoteIP();                                   // remember the sender's IP for replies

    static uint8_t recvBuf[APP_UDP_MAX_BUFFER_SIZE];                    // reusable receive buffer
    int len = APP_UDP.read(recvBuf, APP_UDP_MAX_BUFFER_SIZE);          // read the packet into the buffer
    if (len <= 0) return;                                               // read failed or empty

    Ard.LastReceive    = TimeNow;                                       // record this as a liveness signal (any transport)
    Ard.LastUdpReceive = TimeNow;                                       // record this as a liveness signal (UDP specifically)
    dispatchFrame(recvBuf, len, APP_TRANSPORT_UDP);                    // route the frame through the shared dispatcher
}

} // namespace APP
