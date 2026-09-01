// File: Log.cpp
// Description: debug output sink (Serial + Telnet), formatting, console reports.
//              Ported 1:1 from _FuZzAPP_Diffuser.ino's LOG namespace.
// Author: FuzzBC
// Date: 2026-08-27
#include "Log.h"                                                        // this module's own declarations
#include "Globals.h"                                                    // extern global state (g_powered, g_mode, etc.)
#include "ModeButton.h"                                                 // MODE::modeName()
#include "Strip.h"                                                      // STRIP::stripStatusCode()/stripStatusName()
#include "Usage.h"                                                      // USAGE::averageRefillCycleSec()
#include "Parfum.h"                                                     // PARFUM::parfumRemainingMin()
#include "../_rmk_Diffuser_DEF.h"                                       // compile-time constants (OTA_HOSTNAME, REFILL_HISTORY_SIZE, ...)
#include <stdarg.h>                                                     // va_list/va_start/va_end for printf-style formatting
#include <ctype.h>                                                      // tolower() for case-insensitive keyword matching
#include <string.h>                                                    // strlen()/strstr() for text formatting/matching

namespace LOG {

/**
 * Writes a string followed by a newline to both debug sinks.
 *
 * @param s Null-terminated string to write.
 * @returns void.
 */
void dbgPrintln(const char *s) { dbgWrite(s); dbgWrite("\n"); }        // write the string, then a bare newline

/**
 * Serial/Telnet "D" command - full diffuser/strip/buzzer/network debug dump.
 *
 * @returns void.
 */
void cmdDebugInfo() {
    dbgPrintln("──────── DEBUG INFO ────────");                       // section banner
    dbgPrintf ("%-14s: %s\n", "Firmware", OTA_HOSTNAME);              // OTA hostname identifies this build
    dbgPrintf ("%-14s: %s\n", "Uptime", uptimeStr(millis()));         // time since boot
    dbgPrintln("── Network ──");                                       // sub-section banner
    dbgPrintf ("%-14s: %s\n", "WiFi", WiFi.status() == WL_CONNECTED ? "connected" : "DOWN"); // current WiFi link state
    dbgPrintf ("%-14s: %d dBm\n", "Signal", (int)WiFi.RSSI());        // received signal strength
    dbgPrintf ("%-14s: %s\n", "IP", WiFi.localIP().toString().c_str()); // assigned local IP address
    dbgPrintf ("%-14s: %s\n", "MAC", WiFi.macAddress().c_str());     // this device's MAC address
    dbgPrintf ("%-14s: %u B\n", "Free heap", (unsigned)ESP.getFreeHeap()); // remaining free heap, for leak-watching
    dbgPrintln("── Diffuser ──");                                      // sub-section banner
    dbgPrintf ("%-14s: %s\n", "Power", g_powered ? "ON" : "OFF");    // whether the diffuser is considered powered
    dbgPrintf ("%-14s: %s%s\n", "Mode", MODE::modeName(g_mode),      // current mode name, plus an out-of-water flag if set
               g_outOfWater ? "  [OUT OF WATER]" : "");
    dbgPrintf ("%-14s: last settings=%s (have=%s)   retried=%s\n", "Auto-retry", // most recent applied Dn payload and its retry state
               MODE::modeName(g_lastDnMode), g_haveLastDn ? "yes" : "no", g_shutdownRetried ? "yes" : "no");
    if (g_parfumActive) {                                               // a timed parfum window is currently running
        dbgPrintf("%-14s: ACTIVE - %u/%u min remaining\n", "Parfum", PARFUM::parfumRemainingMin(), g_parfumSetMin); // remaining vs configured duration
        if (g_parfumPendingKind == PARFUM_PEND_ON)                    // a turn-on command is queued behind the timer
            dbgPrintf("%-14s: turn on -> %s\n", "Parfum queue", MODE::modeName(g_parfumPendingMode)); // report the queued target mode
        else if (g_parfumPendingKind == PARFUM_PEND_OFF)              // a turn-off command is queued behind the timer
            dbgPrintf("%-14s: turn off\n", "Parfum queue");           // report the queued turn-off
        else if (g_parfumHavePrevDn)                                   // nothing queued, but a prior mode was captured to restore
            dbgPrintf("%-14s: none - expiry reverts to %s\n", "Parfum queue", MODE::modeName(g_parfumPrevMode)); // report the restore target
        else                                                             // nothing queued, and no prior mode captured
            dbgPrintf("%-14s: none - expiry shuts down (no prior mode)\n", "Parfum queue"); // report the shutdown-on-expiry outcome
    } else                                                               // no parfum window active
        dbgPrintf("%-14s: inactive\n", "Parfum");                     // report the inactive state
    if (g_modeTargetActive)                                            // a mode-button press sequence is in progress
        dbgPrintf("%-14s: -> %s, %s\n", "Targeting", MODE::modeName(g_modeTarget), // report the target mode and press state
                  g_modePending ? "press sent, awaiting buzzer" : "advancing");
    dbgPrintf ("%-14s: env=%.1f   active=%s   burst=%u   quiet=%u   totalBeeps=%lu\n", "Buzzer", // buzzer envelope-follower internal state
               g_buzEnv, g_buzToneActive ? "yes" : "no", g_buzBurst, g_buzQuiet, g_buzTotalCount);
    dbgPrintln("── Strip ──");                                          // sub-section banner
    uint8_t code = STRIP::stripStatusCode();                          // encoded current strip mode/effect
    dbgPrintf ("%-14s: %u (%s)   dual=%s\n", "Status", code, STRIP::stripStatusName(code), g_effectDual ? "yes" : "no"); // decoded status name and dual-colour flag
    dbgPrintf ("%-14s: %u/255\n", "Brightness", g_stripBrightness);  // current brightness scale
    dbgPrintf ("%-14s: %ums/frame\n", "Speed", g_effectTickMs);      // current animated-effect frame period
    dbgPrintf ("%-14s: #%02X%02X%02X\n", "Base1", g_effectBase1.r, g_effectBase1.g, g_effectBase1.b); // primary effect seed colour
    dbgPrintf ("%-14s: #%02X%02X%02X\n", "Base2", g_effectBase2.r, g_effectBase2.g, g_effectBase2.b); // secondary effect seed colour
    dbgPrintf ("%-14s: %s\n", "No-water alert", g_oowAlertActive ? "active" : "no"); // whether the out-of-water chase alert is running
    dbgPrintf ("%-14s: %s\n", "WiFi seq", g_wifiConnecting ? "connecting" : "idle"); // whether the WiFi-connecting cue is active
    dbgPrintln("── Usage ──");                                          // sub-section banner
    dbgPrintf ("%-14s: %s (effective, mode-weighted)\n", "Since refill", uptimeStr((unsigned long)g_usageAccumSec * 1000UL)); // accumulated usage time since last refill
    dbgPrintf ("%-14s: %u/%u cycles   avg=%s   lifetime refills=%lu\n", "History", // refill-history summary
               g_refillHistoryCount, REFILL_HISTORY_SIZE,
               uptimeStr((unsigned long)USAGE::averageRefillCycleSec() * 1000UL), g_totalRefillCount);
    if (g_refillHistoryCount > 0) {                                    // enough history exists to estimate a remaining time
        uint32_t avg = USAGE::averageRefillCycleSec();                // average historical cycle duration
        dbgPrintf("%-14s: %s remaining until next refill (at current mode's rate)\n", "Estimate", // estimated time until the next refill is due
                  avg > g_usageAccumSec ? uptimeStr((unsigned long)(avg - g_usageAccumSec) * 1000UL) : "due now");
    }
    {                                                                     // scoped block - EEPROM-save timing locals don't need to escape
        unsigned long sinceSaveMs  = millis() - g_usageLastSaveMs;    // time since the last successful EEPROM save
        unsigned long sinceCheckMs = millis() - g_usageLastCheckMs;  // time since the last checkpoint check
        unsigned long nextCheckMs  = (sinceCheckMs < USAGE_EEPROM_CHECKPOINT_MS) // time remaining until the next checkpoint check
                                    ? (USAGE_EEPROM_CHECKPOINT_MS - sinceCheckMs) : 0UL;
        bool dirty = (g_usageAccumSec != g_usageLastSavedAccumSec); // whether unsaved usage changes are pending
        dbgPrintf("%-14s: last save %s ago (%s)\n", "EEPROM", uptimeStr(sinceSaveMs), // time since last save and whether it's stale
                  dirty ? "unsaved change pending" : "up to date, nothing to save");
        dbgPrintf("%-14s  next checkpoint in %s (skipped if still unchanged; sooner if a refill finalizes)\n", "", // time until the next periodic checkpoint
                  uptimeStr(nextCheckMs));
    }
    dbgPrintln("─────────────────────────────");                      // closing banner
}

/**
 * Serial/Telnet "H"/"?" command - prints the console command reference.
 *
 * @returns void.
 */
void cmdHelp() {
    dbgPrintln("──────── COMMANDS ────────");                         // section banner
    dbgPrintln("M0-M4      Drive diffuser to mode (M0 = off, long-press shutdown)"); // mode-select command
    dbgPrintln("P<min>     Parfum mode: P30 = insist 30 min (1-360), P0 = cancel + off"); // parfum command
    dbgPrintln("E          Cycle to next animated strip effect");     // effect-cycle command
    dbgPrintln("Crrggbb    Set solid strip colour (manual test - full brightness)"); // manual colour-set command
    dbgPrintln("S          Quick status (mode / strip)");             // quick-status command
    dbgPrintln("D          Debug info (full state dump - mode, strip, buzzer, WiFi)"); // full debug-dump command
#ifdef DIF_TEST_MODE
    dbgPrintln("T          Run self-test - sweeps every command (no WiFi/OTA), verbose"); // self-test command, test builds only
#endif
    dbgPrintln("? or H     This help");                                // help command
    dbgPrintln("Q          Close this telnet session (telnet only)"); // telnet-quit command
    dbgPrintln("──────────────────────────");                         // closing banner
}

/**
 * Serial/Telnet "S" command - prints a short power/mode/parfum/strip summary.
 *
 * @returns void.
 */
void cmdQuickStatus() {
    dbgPrintf ("%-8s: %s\n", "Power", g_powered ? "ON" : "OFF");     // whether the diffuser is considered powered
    dbgPrintf ("%-8s: %s%s\n", "Mode", MODE::modeName(g_mode), g_outOfWater ? "  [OUT OF WATER]" : ""); // current mode name plus out-of-water flag
    if (g_parfumActive)                                                // a timed parfum window is currently running
        dbgPrintf("%-8s: ACTIVE - %u min remaining\n", "Parfum", PARFUM::parfumRemainingMin()); // report remaining minutes
    uint8_t code = STRIP::stripStatusCode();                          // encoded current strip mode/effect
    dbgPrintf ("%-8s: %s\n", "Strip", STRIP::stripStatusName(code)); // decoded status name
}

/**
 * printf-style wrapper over dbgWrite() - formats into a stack buffer, then writes it.
 *
 * @param fmt printf-style format string.
 * @param ... Format arguments matching `fmt`.
 * @returns void.
 */
void dbgPrintf(const char *fmt, ...) {
    char buf[256];                                                      // stack buffer for the formatted line
    va_list ap;                                                          // variadic argument list
    va_start(ap, fmt);                                                  // begin reading args after `fmt`
    vsnprintf(buf, sizeof(buf), fmt, ap);                             // format into the buffer, bounded to its size
    va_end(ap);                                                          // done reading variadic args
    dbgWrite(buf);                                                      // write the formatted line to both sinks
}

/**
 * Writes a raw buffer to Serial and Telnet.
 *
 * @param buf Null-terminated string to write; a null pointer is a silent no-op.
 * @returns void.
 */
void dbgWrite(const char *buf) {
    if (!buf) return;                                                   // guard against a null buffer
    Serial.print(buf);                                                  // always mirror to Serial
    telnetWrite(buf);                                                  // also mirror to Telnet, if a client is connected
}

/* formatMSG - lightweight printf-style formatter (SmartTV spec subset).
   Specifiers: %s %~Ns %d %X %T %F %l. Returns a pointer to an internal
   static 512-byte buffer (not re-entrant) - see uptimeStr()'s comment for
   the same caveat and the call-site workaround it requires. */
/**
 * Lightweight custom printf-style formatter supporting a small specifier
 * subset (%s, %~Ns left/right-padded string, %d, %X, %T bool, %F float, %l
 * unsigned long), matching the SmartTV firmware's own format spec subset.
 *
 * @param fmt Format string using this function's specifier subset.
 * @param ... Format arguments matching `fmt`.
 * @returns Pointer to an internal static 512-byte buffer holding the formatted text (not re-entrant).
 */
char* formatMSG(const char *fmt, ...) {
    static char _b[512];                                               // static output buffer (not re-entrant - see doc comment)
    int i = 0;                                                          // write cursor into _b
    va_list ap;                                                          // variadic argument list
    va_start(ap, fmt);                                                  // begin reading args after `fmt`

    while (*fmt && i < 511) {                                          // scan the format string, leaving room for the terminator
        if (*fmt != '%') { _b[i++] = *fmt++; continue; }               // literal character - copy through unchanged
        if (*++fmt == '%') { _b[i++] = '%'; fmt++; continue; }        // "%%" - literal percent sign

        bool lead = (*fmt == '~') && (++fmt, true);                   // "~" prefix requests left-padding instead of right-padding
        int  w    = 0;                                                  // parsed field width, if any
        bool hasW = (*fmt >= '0' && *fmt <= '9');                     // whether a width digit sequence follows
        if (hasW) { w = atoi(fmt); while (*fmt >= '0' && *fmt <= '9') fmt++; } // parse the width and advance past its digits

        switch (*fmt) {                                                  // dispatch on the specifier character
            case 's': {                                                  // %s / %Ns / %~Ns - string, optionally padded
                const char *s = va_arg(ap, const char*);               // the string argument
                int sl = strlen(s), sp = (hasW && w > sl) ? w - sl : 0; // its length and how much padding is needed
                if (hasW &&  lead) for (int k = 0; k < sp && i < 511; k++) _b[i++] = ' '; // left-pad (right-align) if requested
                i += snprintf(&_b[i], sizeof(_b)-i, "%s", s);          // write the string itself
                if (hasW && !lead) for (int k = 0; k < sp && i < 511; k++) _b[i++] = ' '; // right-pad (left-align) otherwise
                break;
            }
            case 'd': { int v = va_arg(ap, int);                       // %d / %Nd - signed integer, optionally zero-padded
                i += hasW ? snprintf(&_b[i], sizeof(_b)-i, "%0*d", w, v) // zero-pad to the given width
                          : snprintf(&_b[i], sizeof(_b)-i, "%d",   v); break; } // or plain decimal
            case 'X': { int v = va_arg(ap, int);                       // %X / %NX - uppercase hex, optionally zero-padded
                i += hasW ? snprintf(&_b[i], sizeof(_b)-i, "%0*X", w, v) // zero-pad to the given width
                          : snprintf(&_b[i], sizeof(_b)-i, "%02X", v); break; } // default to 2-digit hex
            case 'T': { bool b = (bool)va_arg(ap, int);                // %T - boolean, printed as True/False
                i += snprintf(&_b[i], sizeof(_b)-i, "%s", b ? "True" : "False"); break; }
            case 'F': { double f = va_arg(ap, double);                 // %F / %NF - floating point, optional precision
                i += hasW ? snprintf(&_b[i], sizeof(_b)-i, "%.*f", w, f) // fixed precision if a width was given
                          : snprintf(&_b[i], sizeof(_b)-i, "%f",   f); break; } // default precision otherwise
            case 'l': { unsigned long ul = va_arg(ap, unsigned long); // %l / %Nl - unsigned long, optionally zero-padded
                i += hasW ? snprintf(&_b[i], sizeof(_b)-i, "%0*lu", w, ul) // zero-pad to the given width
                          : snprintf(&_b[i], sizeof(_b)-i, "%lu",   ul); break; } // or plain decimal
            default:                                                     // unrecognized specifier - pass both characters through literally
                if (i < 511) _b[i++] = '%';                            // the percent sign itself
                if (i < 511) _b[i++] = *fmt;                           // the unrecognized specifier character
        }
        fmt++;                                                          // advance past the specifier character just handled
    }
    _b[i] = '\0';                                                       // null-terminate the formatted result
    va_end(ap);                                                         // done reading variadic args
    return _b;                                                          // hand back the static buffer
}

/** True if msg reads like a problem report, not routine state - used to
    pick ERR vs INF below (see logMsg()). */
/**
 * Checks whether a message reads like a problem report (vs routine state),
 * by scanning for a small set of case-insensitive keyword markers.
 *
 * @param msg Null-terminated message text to scan.
 * @returns True if any problem-indicating keyword was found; false otherwise.
 */
static bool looksLikeProblem(const char *msg) {
    static const char *const markers[] = {                             // keywords that indicate an error/problem condition
        "error", "fail", "invalid", "bad ", "reject", "unsup", "lock", "no water", "timeout"
    };
    char lower[224];                                                    // lowercased copy of the message, for case-insensitive matching
    size_t n = 0;                                                       // write cursor into `lower`
    for (; msg[n] && n < sizeof(lower) - 1; n++) lower[n] = (char)tolower((unsigned char)msg[n]); // lowercase each character
    lower[n] = '\0';                                                    // null-terminate the lowercased copy
    for (size_t i = 0; i < sizeof(markers) / sizeof(markers[0]); i++) // check every marker keyword
        if (strstr(lower, markers[i])) return true;                   // found one - this looks like a problem
    return false;                                                       // no marker matched - routine message
}

/** Line format: "[LEVEL] [TAG] message" - matches the SmartTV RMK
    firmware's termMsgLog() output ("[%s] [%s::%s] %s", level, ns, func,
    text - see AppLink.cpp) instead of this board's own older "tag # msg" /
    "tag ! msg" convention (itself a port of the ORIGINAL SmartTV
    firmware's PRNT::formatMSG style, now superseded on that side). tag
    plays the same role SmartTV's ns (module name) does; this board never
    tracked a separate per-function name the way SmartTV's __func__-driven
    DLOG_*() macros do, so that part of the bracket is simply omitted
    rather than faked. Level is still inferred from looksLikeProblem()
    (ERR vs INF) - callers weren't updated to pass one explicitly, so
    behaviour is otherwise unchanged, just re-skinned to read the same as
    the SmartTV's Serial/Telnet output now that both boards' Telnet
    sessions can reasonably be watched side by side. */
/**
 * Formats and writes one tagged, level-inferred log line to both sinks.
 *
 * @param tag Short module tag identifying the log line's source.
 * @param fmt printf-style format string for the message body.
 * @param ... Format arguments matching `fmt`.
 * @returns void.
 */
void logMsg(const char *tag, const char *fmt, ...) {
    char buf[224];                                                      // stack buffer for the formatted message body
    va_list ap;                                                          // variadic argument list
    va_start(ap, fmt);                                                  // begin reading args after `fmt`
    vsnprintf(buf, sizeof(buf), fmt, ap);                             // format the message body into the buffer
    va_end(ap);                                                          // done reading variadic args
    dbgWrite(formatMSG("[%s] [%s] %s\n", looksLikeProblem(buf) ? "ERR" : "INF", tag, buf)); // wrap with inferred level + tag, then write
}

/** Telnet terminals expect CRLF; translate LF -> CRLF so lines don't stack
    at the same column. Serial is unaffected. */
/**
 * Writes a buffer to the connected Telnet client, translating LF to CRLF.
 *
 * @param buf Null-terminated string to write; a null pointer or no connected client is a silent no-op.
 * @returns void.
 */
void telnetWrite(const char *buf) {
    if (!buf) return;                                                   // guard against a null buffer
    if (!g_telnetCli || !g_telnetCli.connected()) return;             // no Telnet client currently connected - nothing to write to
    for (const char *p = buf; *p; ++p) {                              // walk the buffer one character at a time
        if (*p == '\n') g_telnetCli.write('\r');                      // insert a CR before every LF, for proper terminal line breaks
        g_telnetCli.write(*p);                                         // write the character itself
    }
}

/** Format ms as "Dd HHh MMm SSs" into a static buffer (not re-entrant - see
    cmdDebugInfo()'s two-separate-calls workaround). */
/**
 * Formats a millisecond duration as "Dd HHh MMm SSs".
 *
 * @param ms Duration in milliseconds.
 * @returns Pointer to an internal static buffer holding the formatted text (not re-entrant).
 */
const char* uptimeStr(unsigned long ms) {
    static char buf[24];                                                // static output buffer (not re-entrant - see doc comment)
    unsigned long s = ms / 1000UL;                                    // total whole seconds
    unsigned long d = s / 86400UL;                                    // whole days
    unsigned long h = (s % 86400UL) / 3600UL;                        // remaining whole hours
    unsigned long m = (s % 3600UL)  / 60UL;                          // remaining whole minutes
    unsigned long r = s % 60UL;                                       // remaining whole seconds
    snprintf(buf, sizeof(buf), "%lud %02luh %02lum %02lus", d, h, m, r); // assemble the formatted duration string
    return buf;                                                         // hand back the static buffer
}

} // namespace LOG
