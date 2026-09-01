// File: Wifi.cpp
// Description: WiFi connection sequencing and status LED. Ported 1:1 from
//              _FuZzAPP_Diffuser.ino's WIFI namespace.
// Author: FuzzBC
// Date: 2026-08-27
#include "Wifi.h"                                                       // this module's own declarations
#include "Globals.h"                                                    // extern global WiFi/mode/strip state
#include "Log.h"                                                        // LOG::logMsg()/dbgWrite()/vlogMsg macro
#include "Strip.h"                                                      // STRIP::stripOff()/tickStripWifiCue()/tickStripFade()
#include "ModeButton.h"                                                 // MODE::pulseModeShort()/pulseModeRaw()/applyShutdown()/tickPinRelease()
#include "ProtoLink.h"                                                  // PROTOLINK::udpOpen()
#include "../_rmk_Diffuser_DEF.h"                                       // compile-time constants (WIFI_SSID, OTA_HOSTNAME, ...)
#include <ArduinoOTA.h>                                                 // over-the-air firmware update support

namespace WIFI {

/**
 * Starts a non-blocking WiFi.begin() connection attempt and switches the
 * strip to the connecting cue animation.
 *
 * @returns void.
 */
static void beginWifiConnect() {
    WiFi.begin(WIFI_SSID, WIFI_PASS);                                 // start the non-blocking connection attempt
    g_wifiConnecting = true;                                          // mark a connection attempt as now in progress
    g_wifiConnNextMs = millis();                                       // schedule the first connecting-cue tick immediately
    g_stripMode      = STRIP_WIFI_CUE;                                // switch the strip's rendering mode to the connecting cue
    g_animPhase      = 0;                                              // reset the animation phase for the fresh cue
}

/** Kick off step-by-step MODE detection; call once per successful WiFi
    (re)connect. Only the FIRST connect of a power-on cycle runs this - see
    g_coldBoot's declaration in Globals.h. */
/**
 * Begins the post-connect MODE-stepping calibration sequence, used to
 * discover the current mode by stepping the button and watching for the
 * mirrored shutdown beep. Deferred/skipped if a parfum window is active or
 * the device is already off.
 *
 * @returns void.
 */
static void startWifiSequence() {
    if (g_parfumActive) {                                              // a parfum window is running - don't disturb it with calibration presses
        vlogMsg("SEQ", "parfum active - calibration deferred");     // verbose-log the deferral
        g_seqPhase = SEQ_DONE;                                        // mark the sequence as (trivially) done - no calibration this boot
        return;                                                         // nothing more to do
    }
    g_modeTargetActive = false;                                       // clear any stale mode-target sequence before starting calibration
    g_modeTargetWraps  = false;                                       // clear its wrap flag along with it
    g_modePending      = false;                                       // clear any stale pending-press flag

    if (!g_powered) {                                                   // already off - nothing to calibrate against
        vlogMsg("SEQ", "already OFF - calibration not needed");     // verbose-log the skip
        g_seqPhase = SEQ_DONE;                                        // mark the sequence as (trivially) done
        return;                                                         // nothing more to do
    }
    g_seqPhase        = SEQ_MODE_STEP;                                // begin the mode-stepping phase
    g_seqModeAttempts = 0;                                             // reset the attempt counter for this sequence
    g_seqNextMs       = millis();                                      // schedule the first step immediately
    vlogMsg("SEQ", "WiFi connected - stepping MODE until shutdown beep detected"); // verbose-log the start of calibration
}

/**
 * Performs a blocking WiFi connect with timeout, used only during setup().
 * Services pin-release, connecting-progress, and strip-cue ticks while
 * waiting, so the boot sequence stays visually responsive.
 *
 * @returns void.
 */
void connectWiFi() {
    if (WiFi.status() == WL_CONNECTED) return;                       // already connected - nothing to do
    LOG::logMsg("WIFI", "connecting to %s", WIFI_SSID);             // announce the connection attempt
    WiFi.mode(WIFI_STA);                                               // ensure station mode, not AP mode
    beginWifiConnect();                                                // start the non-blocking connection attempt
    unsigned long deadline = millis() + WIFI_BOOT_CONNECT_TIMEOUT_MS; // absolute time to give up waiting during boot
    while (g_wifiConnecting) {                                         // block here (but keep servicing subsystems) until connected or timed out
        MODE::tickPinRelease();                                        // keep releasing the MODE pin on schedule even while blocked here
        tickWifiConnecting();                                          // poll the connection attempt's progress
        STRIP::tickStripWifiCue();                                    // keep animating the connecting cue while waiting
        STRIP::tickStripFade();                                        // keep fading LED colours while waiting
        if (g_wifiConnecting && (long)(millis() - deadline) >= 0) {  // still not connected, and the boot timeout has elapsed
            LOG::logMsg("WIFI", "connect timed out after %lums - continuing boot, retrying in background", WIFI_BOOT_CONNECT_TIMEOUT_MS); // announce the timeout
            g_wifiConnecting = false;                                  // give up blocking here - the main loop's tickWifi() will keep retrying
            return;                                                     // let setup() continue without WiFi for now
        }
        yield();                                                        // let the WiFi stack's background tasks run while spinning here
    }
}

/**
 * Finishes a successful WiFi connection: stops the connecting cue, starts
 * Telnet and UDP, and triggers the mode-calibration sequence on cold boot only.
 *
 * @returns void.
 */
void finishWifiConnect() {
    g_wifiConnecting = false;                                          // the connection attempt is now resolved
    STRIP::stripOff();                                                 // clear the connecting cue from the strip
    LOG::logMsg("WIFI", "OK: %s", WiFi.localIP().toString().c_str()); // announce the successful connection and assigned IP
    g_telnetSrv.begin();                                               // start the Telnet console server
    g_telnetSrv.setNoDelay(true);                                     // disable Nagle's algorithm for responsive console output
    PROTOLINK::udpOpen();                                              // open (or re-open) the Link A UDP socket
    if (g_coldBoot) {                                                   // this is the very first connect since power-on
        g_coldBoot = false;                                            // only run the calibration sequence once per power-on cycle
        startWifiSequence();                                           // begin the mode-calibration sequence
    } else {                                                             // this is a reconnect after a WiFi drop, not a fresh boot
        vlogMsg("SEQ", "reconnect - skipping MODE resync (not a fresh boot)"); // verbose-log the skip
    }
}

/**
 * Configures and starts ArduinoOTA with its start/end/progress/error callbacks.
 *
 * @returns void.
 */
void setupOTA() {
    ArduinoOTA.setHostname(OTA_HOSTNAME);                             // advertise this device under its configured OTA hostname
    ArduinoOTA.setPassword(OTA_PASSWORD);                             // require the configured OTA password
    ArduinoOTA.onStart([]() {                                          // callback fired when an OTA update begins
        LOG::logMsg("OTA", "start: %s",                              // announce the update kind (firmware sketch or filesystem image)
            (ArduinoOTA.getCommand() == U_FLASH) ? "sketch" : "filesystem");
    });
    ArduinoOTA.onEnd([]()                     { LOG::logMsg("OTA", "done - rebooting"); ESP.restart(); }); // callback fired on successful completion - reboot into the new firmware
    ArduinoOTA.onProgress([](unsigned int p, unsigned int t) {       // callback fired periodically during transfer
#ifdef DIF_DEBUG_VERBOSE
        LOG::dbgPrintf("[OTA   ] %u%%\r", p / (t / 100));           // verbose builds: print a live percentage on one line
#else
        (void)p; (void)t;                                             // non-verbose builds: suppress unused-parameter warnings
#endif
    });
    ArduinoOTA.onError([](ota_error_t e) {                            // callback fired if the update fails
        const char* reason =                                           // map the error code to a human-readable reason
            e == OTA_AUTH_ERROR    ? "Auth Failed"    :
            e == OTA_BEGIN_ERROR   ? "Begin Failed"   :
            e == OTA_CONNECT_ERROR ? "Connect Failed" :
            e == OTA_RECEIVE_ERROR ? "Receive Failed" :
            e == OTA_END_ERROR     ? "End Failed"     : "Unknown";
        LOG::logMsg("OTA", "error[%u]: %s", e, reason);              // announce the failure and its reason
    });
    ArduinoOTA.begin();                                                 // start listening for OTA update requests
    LOG::logMsg("OTA", "ready - hostname: %s", OTA_HOSTNAME);        // announce that OTA is ready and under which hostname
}

/**
 * Blinks the status LED while WiFi is disconnected, or holds it solid
 * (active-LOW off) once connected.
 *
 * @returns void.
 */
void tickLed() {
    if (WiFi.status() == WL_CONNECTED) digitalWrite(LED_PIN, HIGH); // connected - hold the LED off (active-LOW)
    else                               digitalWrite(LED_PIN, !digitalRead(LED_PIN)); // disconnected - toggle the LED to blink
}

/**
 * Detects a lost WiFi connection and restarts the connect sequence.
 *
 * @returns void.
 */
void tickWifi() {
    if (WiFi.status() == WL_CONNECTED) return;                       // still connected - nothing to do
    if (g_wifiConnecting) return;                                     // a connection attempt is already in progress - don't start another
    LOG::logMsg("WIFI", "lost - reconnecting...");                  // announce the detected loss
    WiFi.disconnect();                                                 // fully disconnect before retrying, for a clean reconnect attempt
    beginWifiConnect();                                                // start a fresh non-blocking connection attempt
}

/**
 * Polls a non-blocking WiFi connect attempt's progress, printing a periodic
 * dot and finishing the connection once it succeeds.
 *
 * @returns void.
 */
void tickWifiConnecting() {
    if (!g_wifiConnecting) return;                                    // no connection attempt in progress - nothing to poll
    if (WiFi.status() == WL_CONNECTED) { finishWifiConnect(); return; } // the attempt has succeeded - finish up and stop polling
    unsigned long now = millis();                                      // current time
    if (now < g_wifiConnNextMs) return;                               // not yet due for the next progress dot
    LOG::dbgWrite(".");                                                // print a progress dot while still connecting
    g_wifiConnNextMs = now + WIFI_SEQ_STEP_MS;                       // schedule the next progress dot
}

/**
 * Steps the MODE button through the post-connect calibration sequence, one
 * press per call once each prior press's confirmation has settled.
 *
 * @returns void.
 */
void tickWifiSequence() {
    if (!wifiSequenceActive()) return;                                // no calibration sequence in progress - nothing to do
    if (g_modePending) return;                                        // a press is already awaiting buzzer confirmation - wait for it
    if (g_modePinPending) return;                                     // the MODE pin is still being held from a prior press - wait for release

    unsigned long now = millis();                                      // current time
    if (now < g_seqNextMs) return;                                    // not yet due for the next calibration step

    if (g_seqModeAttempts >= WIFI_SEQ_MODE_MAX_ATTEMPTS) {           // exceeded the safety cap on calibration attempts
        LOG::logMsg("SEQ", "MODE step cap reached - forcing long-press shutdown"); // announce the forced fallback
        MODE::pulseModeRaw(BTN_LONG_MS);                              // force a long-press to guarantee a known (off) state
        MODE::applyShutdown();                                         // adopt the off state to match the forced shutdown
        g_seqPhase = SEQ_DONE;                                         // mark the calibration sequence as finished (via the fallback)
        return;                                                          // nothing more to do this call
    }

    MODE::pulseModeShort();                                           // press the button once, stepping the mode forward
    g_modePending = true;                                              // mark a press as now in flight, awaiting buzzer confirmation
    g_modePendMs  = now;                                                // record when this press started, for its own timeout tracking
    g_seqModeAttempts++;                                                // count this attempt toward the safety cap
    vlogMsg("SEQ", "MODE step press #%u", g_seqModeAttempts);        // verbose-log this calibration step
}

/**
 * Reports whether the post-connect calibration sequence is currently in progress.
 *
 * @returns True if the sequence is active (not NONE and not DONE); false otherwise.
 */
bool wifiSequenceActive() {
    return g_seqPhase != SEQ_NONE && g_seqPhase != SEQ_DONE;         // active in either of the in-progress phases
}

} // namespace WIFI
