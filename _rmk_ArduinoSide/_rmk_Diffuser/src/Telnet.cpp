// File: Telnet.cpp
// Description: console (Serial + Telnet, port 23). Ported 1:1 from
//              _FuZzAPP_Diffuser.ino's TELNET namespace - this one is real and already
//              works, unlike the SmartTV's (see _rmk_docs/00_PLAN.md SS9 R1).
// Author: FuzzBC
// Date: 2026-08-27
#include "Telnet.h"                                                     // this module's own declarations
#include "Globals.h"                                                    // extern global mode/strip/telnet state
#include "Log.h"                                                        // LOG::logMsg()/dbgPrintf()/cmdHelp()/etc.
#include "ModeButton.h"                                                 // MODE::cmdModeTarget()/modeName()
#include "Strip.h"                                                      // STRIP::stripApplyEffectNext()/applyDnPayload()/etc.
#include "Parfum.h"                                                     // PARFUM::parfumStart()/parfumStop()
#include "ProtoLink.h"                                                  // PROTOLINK::cmdStatusQuery()
#include "Test.h"                                                       // TEST::runSelfTest() (DIF_TEST_MODE builds only)
#include "../_rmk_Diffuser_DEF.h"                                       // compile-time constants (MODE_MAX, PARFUM_MAX_MIN, ...)

namespace TELNET {

/**
 * Parses a "PrefixNN" style numeric console command (e.g. "M3").
 *
 * @param s Trimmed, uppercased command string to parse.
 * @param prefix Expected leading character.
 * @param maxVal Maximum accepted numeric value.
 * @param out Output reference receiving the parsed value on success.
 * @returns True if `s` matched the prefix and a valid numeric value within range; false otherwise.
 */
static bool parseCmd(const String &s, char prefix, uint8_t maxVal, uint8_t &out) {
    if (s.length() < 2 || s.charAt(0) != prefix) return false;        // must have at least a prefix and one digit, and match the prefix
    uint16_t v = 0;                                                     // accumulator for the parsed numeric value
    for (uint8_t i = 1; i < s.length(); i++) {                       // walk every character after the prefix
        char c = s.charAt(i);                                          // this character
        if (c < '0' || c > '9') return false;                        // not a digit - the command is malformed
        v = v * 10 + (c - '0');                                       // accumulate this digit into the running value
        if (v > maxVal) return false;                                 // value has already exceeded the allowed maximum
    }
    out = (uint8_t)v;                                                  // parsed successfully - hand back the value
    return true;                                                        // report success
}

/**
 * Parses and dispatches one console command line (Serial or Telnet).
 *
 * @param s Raw command line text (mutated in place: trimmed, CR stripped, uppercased).
 * @returns void.
 */
void handleCmd(String s) {
    s.trim(); s.replace("\r", ""); s.toUpperCase();                  // normalize whitespace, line endings, and case before parsing
    if (!s.length()) return;                                           // blank line - nothing to dispatch
    uint8_t v = 0;                                                      // scratch value for parseCmd() output
    if      (parseCmd(s, 'M', MODE_MAX, v)) MODE::cmdModeTarget(v); // "M<n>" - drive to a specific mode
    else if (s.charAt(0) == 'P' && s.length() >= 2) {                // "P<n>" - parfum command
        long mins = s.substring(1).toInt();                           // parsed minutes value (0 if non-numeric, per toInt()'s contract)
        bool numeric = true;                                           // whether every character after 'P' was actually a digit
        for (uint8_t i = 1; i < s.length(); i++)                     // walk every character after the prefix
            if (s.charAt(i) < '0' || s.charAt(i) > '9') { numeric = false; break; } // found a non-digit - not a valid numeric argument
        if (!numeric || mins > PARFUM_MAX_MIN) LOG::logMsg("CMD", "bad parfum minutes: [%s] (0-%d)", s.c_str(), PARFUM_MAX_MIN); // reject malformed or out-of-range input
        else if (mins == 0) { if (g_parfumActive) PARFUM::parfumStop("console"); else vlogMsg("PARFUM", "already inactive"); } // "P0" cancels an active window, or no-ops if already inactive
        else                PARFUM::parfumStart((uint16_t)mins);     // start a parfum window for the requested duration
    }
    else if (s == "E") { STRIP::stripApplyEffectNext(); LOG::logMsg("STRIP", "effect (manual)"); } // "E" cycles to the next animated strip effect
    else if (s.charAt(0) == 'C' && s.length() == 7) {                // "Crrggbb" - manual solid colour set
        unsigned int rgb = 0;                                          // parsed 24-bit RGB value
        if (sscanf(s.c_str() + 1, "%6x", &rgb) == 1) {               // parse the 6 hex digits after 'C'
            DnPayload p{}; p.dual = false; p.effect = 0;              // build a single-colour, static (no-effect) payload
            p.brightness = 255; p.speedMs = STRIP_EFFECT_TICK_MS;   // full brightness, default effect speed (unused for static)
            p.r1 = (rgb >> 16) & 0xFF; p.g1 = (rgb >> 8) & 0xFF; p.b1 = rgb & 0xFF; // unpack the RGB channels from the hex value
            STRIP::applyDnPayload(p);                                 // apply the manual colour directly to the strip
        } else LOG::logMsg("CMD", "bad colour: [%s]", s.c_str());   // the hex value failed to parse
    }
    else if (s == "S")            { PROTOLINK::cmdStatusQuery(); LOG::cmdQuickStatus(); } // "S" - send a status reply and print a quick summary
    else if (s == "D")            LOG::cmdDebugInfo();                // "D" - print the full debug info dump
    else if (s == "?" || s == "H") LOG::cmdHelp();                   // "?" or "H" - print the command help reference
#ifdef DIF_TEST_MODE
    else if (s == "T")            TEST::runSelfTest();               // "T" - run the self-test sweep (test builds only)
#endif
    else LOG::logMsg("CMD", "unknown: [%s] - send ? or H for help", s.c_str()); // anything else - report the unrecognized command
}

/**
 * Accepts a new Telnet client connection (dropping any existing one), and
 * reads/dispatches incoming command lines from the currently connected client.
 *
 * @returns void.
 */
void tickTelnet() {
    if (g_telnetSrv.hasClient()) {                                    // a new client is waiting to be accepted
        WiFiClient nc = g_telnetSrv.available();                     // accept the pending connection
        if (nc) {                                                        // the accept actually produced a valid client
            if (g_telnetCli && g_telnetCli.connected()) {            // a previous client is still connected
                LOG::logMsg("TELNET", "new client connecting - dropping previous one"); // announce the takeover
                g_telnetCli.stop();                                    // only one Telnet client is supported at a time - drop the old one
            }
            g_telnetCli = nc;                                          // adopt the new client as the current one
            g_telnetCli.setNoDelay(true);                             // disable Nagle's algorithm for responsive console output
            g_telnetBuf = "";                                          // reset the incoming-line buffer for the fresh session
            LOG::dbgPrintf ("\n──────── %s TELNET ────────\n", OTA_HOSTNAME); // welcome banner naming this device
            LOG::dbgPrintf ("%-10s: %s\n", "IP", WiFi.localIP().toString().c_str()); // report this device's IP
            LOG::dbgPrintf ("%-10s: %s\n", "MAC", WiFi.macAddress().c_str()); // report this device's MAC address
            LOG::dbgPrintf ("%-10s: %d dBm\n", "Signal", (int)WiFi.RSSI()); // report the WiFi signal strength
            LOG::dbgPrintf ("%-10s: %s\n", "Uptime", LOG::uptimeStr(millis())); // report time since boot
            LOG::dbgPrintf ("%-10s: %s%s\n", "Mode", MODE::modeName(g_mode), // report the current mode, plus out-of-water flag
                       g_outOfWater ? "  [OUT OF WATER]" : "");
            LOG::dbgPrintf ("%-10s: %s\n", "Strip", STRIP::stripStatusName(STRIP::stripStatusCode())); // report the current strip status
            LOG::cmdHelp();                                            // print the command help reference for the new session
        }
    }

    if (!g_telnetCli || !g_telnetCli.connected()) {                  // no client is currently connected
        if (g_telnetCli) g_telnetCli.stop();                         // release any half-dead client object, just in case
        return;                                                         // nothing more to do without a connected client
    }
    while (g_telnetCli.available()) {                                 // drain every byte currently buffered from the client
        char c = g_telnetCli.read();                                  // read the next byte
        if (c == '\r') continue;                                       // ignore CR - only LF marks a complete line
        if (c == '\n') {                                                // a complete line has been received
            String s = g_telnetBuf; g_telnetBuf = "";                // take the accumulated line and reset the buffer
            String q = s; q.trim(); q.toUpperCase();                 // normalized copy, just for the quit-check below
            if (q == "Q") {                                             // "Q" closes this Telnet session
                LOG::telnetWrite("──────── session closed ────────\n"); // announce the closure to the client itself
                g_telnetCli.stop();                                    // close the connection
                g_telnetBuf = "";                                      // clear the buffer for the next session
                LOG::logMsg("TELNET", "client quit (Q)");            // announce the quit to the debug log
                return;                                                 // stop processing - the client is gone
            }
            handleCmd(s);                                              // dispatch the completed line as a normal command
        } else {                                                         // an ordinary character - accumulate it into the line buffer
            g_telnetBuf += c;                                          // append the character
            if (g_telnetBuf.length() > 128)                          // guard against an unbounded line (no LF ever arriving)
                g_telnetBuf = g_telnetBuf.substring(g_telnetBuf.length() - 128); // keep only the most recent 128 characters
        }
    }
    if (!g_telnetCli.connected()) { g_telnetCli.stop(); LOG::logMsg("TELNET", "disconnected"); } // the client disconnected mid-read - clean up and announce it
}

} // namespace TELNET
