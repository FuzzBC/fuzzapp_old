// File: ModeButton.cpp
// Description: virtual MODE button state machine. Ported 1:1 from
//              _FuZzAPP_Diffuser.ino's MODE namespace.
// Author: FuzzBC
// Date: 2026-08-27
#include "ModeButton.h"                                                 // this module's own declarations
#include "Globals.h"                                                    // extern global mode/power/timing state
#include "Log.h"                                                        // LOG::logMsg()/vlogMsg macro
#include "Strip.h"                                                      // STRIP::stripOff()/applyDnPayload()
#include "Wifi.h"                                                       // WIFI::wifiSequenceActive()
#include "ProtoLink.h"                                                  // PROTOLINK::cmdStatusQuery()
#include "../_rmk_Diffuser_DEF.h"                                       // compile-time constants (MODE_MAX, BTN_SHORT_MS, ...)

namespace MODE {

/**
 * Advances the virtual mode one step: powers on at mode 1 if currently
 * off, increments toward MODE_MAX if already powered, or shuts down if
 * already at the maximum mode - mirroring the physical MODE button's
 * forward-only, wrap-through-OFF stepping behaviour.
 *
 * @returns void.
 */
void applyModeAdvance() {
    g_modePending = false;                                              // this press has now been accounted for
    if (!g_powered) {                                                    // currently off - a press powers on at mode 1
        g_powered    = true; g_mode = 1;                              // adopt the powered-on state at mode 1
        g_powerOnMs  = millis();                                        // start the power-on clock
        g_outOfWater = false;                                           // a fresh power-on clears any prior out-of-water state
        // g_shutdownRetried is NOT touched here - this path also fires mid-retry
        // (Buzzer's auto-restart steps mode 0->N through this same function),
        // so clearing it here would re-arm the one-shot retry before the retry
        // proved itself, causing an endless retry loop instead of one retry.
        // Only re-armed by cmdDiffuserOn() on a genuine new start.
    } else if (g_mode < MODE_MAX) {                                    // powered on, and not yet at the highest mode
        g_mode++;                                                        // advance to the next mode
    } else {                                                              // powered on and already at the highest mode - next press shuts down
        applyShutdown();                                                 // transition to the off state
        LOG::logMsg("MODE", "-> OFF");                                // announce the shutdown
    }
}

/**
 * Advances the mode one step, then continues progress toward any active
 * mode-target sequence.
 *
 * @returns void.
 */
void applyModeTargetAdvance() {
    applyModeAdvance();                                                  // apply the single forward step
    continueModeTarget();                                                // continue driving toward the target, if one is active
}

/** Only actually blanks the strip when OFF is the real destination - an
    out-of-water shutdown, or a direct Df/M0 request. If a mode-target chain
    is still active and aiming for a real mode (1..MODE_MAX), this is just
    the forced pass-through the physical MODE button takes on its way to a
    lower-numbered mode (hardware only ever advances forward, wrapping
    through OFF) - continueModeTarget() steps on immediately after. */
/**
 * Sets the powered-off state, blanking the strip unless this is merely a
 * forced pass-through OFF on the way to a lower-numbered target mode.
 *
 * @returns void.
 */
void applyShutdown() {
    g_powered     = false;                                              // adopt the powered-off state
    g_mode        = 0;                                                  // mode 0 represents off
    g_modePending = false;                                              // no press is pending once shut down
    bool passingThrough = g_modeTargetActive && g_modeTargetWraps && !g_outOfWater; // true if this OFF is just a forced wrap step, not the real destination
    if (passingThrough) return;                                        // don't blank the strip - a real mode is still the actual target
    STRIP::stripOff();                                                  // this is a genuine shutdown - blank the strip
    if (g_oowAlertActive) { g_oowAlertActive = false; LOG::logMsg("WATER", "out-of-water alert stopped (shutdown)"); } // stop any active out-of-water alert
}

/**
 * Clears the deferred UDP status-reply flag, cancelling any pending reply.
 *
 * @returns void.
 */
void clearPendingStatusReply() {
    g_udpStatusReplyMode = UDP_STATUS_NONE;                            // no deferred reply is pending any more
}

/** DIFFUSER_TURN_ON - apply strip payload p immediately, drive MODE to
    target m in parallel. m must be 1..MODE_MAX (M0/off is invalid here -
    use the shutdown opcode instead). */
/**
 * Handles the DIFFUSER_TURN_ON opcode: applies the strip payload
 * immediately and drives the mode toward the requested target in parallel.
 *
 * @param m Target mode, 1..MODE_MAX (0/off is invalid here - use the shutdown opcode instead).
 * @param p Decoded strip payload (colours/effect/brightness/speed) to apply.
 * @param isWaterRetry True if this call is an automatic retry after an out-of-water condition, false for a genuine new request.
 * @returns True if the request was accepted (mode change started or already at target); false if rejected.
 */
bool cmdDiffuserOn(uint8_t m, const DnPayload &p, bool isWaterRetry) {
    if (WIFI::wifiSequenceActive()) { LOG::logMsg("UDP_R", "turn-on request ignored - WiFi self-test sequence active"); return false; } // reject while the WiFi calibration sequence owns the MODE pin
    if (!isWaterRetry) {                                                 // a genuine new request, not an automatic retry
        g_shutdownRetried = false;                                     // re-arm the one-shot out-of-water auto-retry for this fresh start
    }
    if (g_outOfWater) {                                                  // currently flagged as out of water
        LOG::logMsg("WATER", "turn-on request received - clearing out-of-water, retrying normal start"); // announce the recovery attempt
        if (g_oowAlertActive) { g_oowAlertActive = false; LOG::logMsg("WATER", "out-of-water alert stopped (retrying)"); } // stop the chase alert, since a fresh attempt is starting
        g_outOfWater = false;                                           // clear the out-of-water flag to allow a normal start
    }
    if (m == 0 || m > MODE_MAX) { LOG::logMsg("UDP_R", "turn-on request rejected - mode %u is invalid (must be 1-%u)", m, MODE_MAX); return false; } // reject an out-of-range or off target

    g_lastDnMode    = m;                                                // remember this request's target mode
    g_lastDnPayload = p;                                                // remember this request's strip payload, for auto-retry replay
    g_haveLastDn    = true;                                             // record that a valid last-Dn payload now exists

    STRIP::applyDnPayload(p);                                          // apply the strip payload immediately, regardless of mode-change timing

    if (g_powered && g_mode == m) {                                    // already at the requested mode
        PROTOLINK::cmdStatusQuery();                                   // reply with current status right away - no mode change needed
        return true;                                                     // request accepted, nothing more to do
    }

    g_udpStatusReplyMode = UDP_STATUS_AFTER_TARGET;                   // arrange to reply once the mode-target sequence completes
    bool accepted = cmdModeTarget(m);                                  // start (or continue) driving the mode toward the target
    if (!accepted) clearPendingStatusReply();                         // the mode-target request was rejected - cancel the deferred reply
    return accepted;                                                    // report whether the mode-change request was accepted
}

/**
 * Requests a mode change (or shutdown, for target 0), starting the
 * physical button-press sequence needed to reach it.
 *
 * @param t Target mode, 0 (shutdown) through MODE_MAX.
 * @returns True if the request was accepted; false if rejected (invalid target, or WiFi sequence active).
 */
bool cmdModeTarget(uint8_t t) {
    if (WIFI::wifiSequenceActive())  { LOG::logMsg("MODE", "mode change ignored - WiFi self-test sequence active"); return false; } // reject while the WiFi calibration sequence owns the MODE pin
    if (t > MODE_MAX)         { LOG::logMsg("MODE", "mode %u rejected - out of range (0-%u)", t, MODE_MAX); return false; } // reject an out-of-range target
    if (t == 0) {                                                        // target 0 means shutdown
        if (g_parfumActive) {                                            // a parfum window is running - cancel it on shutdown
            g_parfumActive      = false;                                // deactivate the parfum window
            g_parfumSetMin      = 0;                                    // clear its configured duration
            g_parfumPendingKind = PARFUM_PEND_NONE;                    // clear any queued command behind it
            g_parfumHavePrevDn  = false;                                // clear any captured prior-mode restore state
            LOG::logMsg("PARFUM", "cancelled - switched off");        // announce the cancellation
        }
        if (g_oowAlertActive) {                                          // an out-of-water alert is currently active
            g_oowAlertActive = false;                                   // stop it - shutting down supersedes the alert
            LOG::logMsg("WATER", "out-of-water alert stopped (switched off)"); // announce the stop
        }
        STRIP::stripOff();                                              // blank the strip immediately for the shutdown
        g_modeTargetWraps = false;                                     // a direct shutdown request is never a wrap-through pass
        if (!g_powered) {                                                // already off - nothing more to do
            vlogMsg("MODE", "already off");                            // verbose-log the no-op
            sendPendingStatusReply(UDP_STATUS_AFTER_SHUTDOWN);         // still satisfy any deferred reply expecting shutdown completion
            return true;                                                 // request accepted (trivially satisfied)
        }
        LOG::logMsg("MODE", "shutdown requested (long-press)");      // announce the real shutdown request
        g_shutdownCmdPending = true;                                   // record that a shutdown press is now in flight
        pulseModeRaw(BTN_LONG_MS);                                     // drive the long-press duration that triggers hardware shutdown
        return true;                                                     // request accepted
    }
    if (g_powered && g_mode == t) {                                    // already at the requested mode
        vlogMsg("MODE", "already %s", modeName(t));                  // verbose-log the no-op
        sendPendingStatusReply(UDP_STATUS_AFTER_TARGET);              // still satisfy any deferred reply expecting this target
        return true;                                                     // request accepted (trivially satisfied)
    }
    g_modeTarget       = t;                                             // record the desired target mode
    g_modeTargetActive = true;                                         // mark a mode-target sequence as now active
    // Hardware only ever steps MODE forward, wrapping through OFF - a wrap
    // is only needed when the target is numerically lower than where we are
    // now. An ascending target reaches it directly, never touching OFF, so
    // a shutdown mid-ascending-sequence is a real drop, not a step.
    g_modeTargetWraps  = g_powered && (t < g_mode);                   // true only if reaching the target requires wrapping through OFF
    { int steps = g_powered ? (int)t - (int)g_mode : (int)t;         // number of forward steps needed to reach the target
      LOG::logMsg("MODE", "%s -> %s [%d step(s)]",                   // announce the planned transition and step count
                modeName(g_mode), modeName(t), steps); }
    continueModeTarget();                                              // begin driving the first step of the sequence
    return true;                                                        // request accepted
}

/**
 * Presses the button (or finishes the sequence) once the target mode is
 * reached - drives one step of an active mode-target sequence per call.
 *
 * @returns void.
 */
void continueModeTarget() {
    if (!g_modeTargetActive || g_modePending) return;                  // no sequence active, or a press is already in flight - nothing to do
    if (g_mode == g_modeTarget) {                                      // the target mode has now been reached
        g_modeTargetActive = false;                                     // the sequence is complete
        LOG::logMsg("MODE", "now %s", modeName(g_mode));             // announce arrival at the target mode
        sendPendingStatusReply(UDP_STATUS_AFTER_TARGET);              // satisfy any deferred reply waiting on this
        return;                                                          // done - no further press needed
    }
    pulseModeShort();                                                   // press the button once toward the target
    g_modePending  = true;                                              // mark a press as now in flight, awaiting buzzer confirmation
    g_modePendMs   = millis();                                          // record when this press started, for the confirm timeout
}

/**
 * Looks up a mode's display name by index.
 *
 * @param m Mode index, 0 (off) through MODE_MAX.
 * @returns The mode's display name, or "?" if out of range.
 */
const char* modeName(uint8_t m) {
    if (m == 0) return "OFF";                                          // mode 0 is always "OFF"
    if (m <= MODE_MAX) return MODE_NAMES[m - 1];                      // valid mode - look up its name (1-based to 0-based)
    return "?";                                                         // out of range - unknown
}

/**
 * Drives the MODE pin low for a given duration, simulating a button press.
 *
 * @param dur Duration to hold the pin low, in milliseconds.
 * @returns void.
 */
void pulseModeRaw(unsigned long dur) {
    pinMode(MODE_PIN, OUTPUT);                                          // switch the pin to output to drive it
    digitalWrite(MODE_PIN, LOW);                                       // pull the pin low, simulating the button being pressed
    g_modeReleaseMs  = millis() + dur;                                 // record when the pin should be released
    g_modePinPending = true;                                            // mark the release as pending, for tickPinRelease() to act on
}

/**
 * Drives the MODE pin low for a short (normal-press) duration.
 *
 * @returns void.
 */
void pulseModeShort() {
    pinMode(MODE_PIN, OUTPUT);                                          // switch the pin to output to drive it
    digitalWrite(MODE_PIN, LOW);                                       // pull the pin low, simulating the button being pressed
    g_modeReleaseMs  = millis() + BTN_SHORT_MS;                       // record when the pin should be released, using the short-press duration
    g_modePinPending = true;                                            // mark the release as pending, for tickPinRelease() to act on
}

/**
 * Sends the deferred UDP status reply if the given mode matches the pending one.
 *
 * @param mode The reply mode this caller expects to be pending.
 * @returns void.
 */
void sendPendingStatusReply(UdpStatusReplyMode mode) {
    if (g_udpStatusReplyMode != mode) return;                          // a different (or no) reply is pending - not this caller's to send
    clearPendingStatusReply();                                          // consume the pending flag before sending, to avoid double-sends
    PROTOLINK::cmdStatusQuery();                                       // send the deferred status reply now
}

/**
 * Detects a pending mode-press that never received its buzzer confirmation
 * within the timeout window, and cancels the sequence if so.
 *
 * @returns void.
 */
void tickModeTimeout() {
    if (g_modePending && (millis() - g_modePendMs) > MODE_CONFIRM_MS) { // a press is pending and has exceeded the confirm timeout
        g_modePending      = false;                                     // the press is no longer considered in flight
        g_modeTargetActive = false;                                     // abandon the mode-target sequence - it can't be trusted to complete
        g_modeTargetWraps  = false;                                     // clear the wrap flag along with the abandoned sequence
        LOG::logMsg("MODE", "pending press TIMED OUT - no buzzer confirm"); // announce the timeout
        sendPendingStatusReply(UDP_STATUS_AFTER_TARGET);               // satisfy either deferred-reply kind that might be waiting
        sendPendingStatusReply(UDP_STATUS_AFTER_SHUTDOWN);             // (only one, if either, will actually match and send)
    }
}

/**
 * Releases the MODE pin back to input mode once its hold duration has elapsed.
 *
 * @returns void.
 */
void tickPinRelease() {
    unsigned long now = millis();                                       // current time
    if (g_modePinPending && now >= g_modeReleaseMs)  { pinMode(MODE_PIN,  INPUT); g_modePinPending = false; } // release time reached - return the pin to Hi-Z input
}

} // namespace MODE
