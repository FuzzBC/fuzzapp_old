#include "Debug.h"
#include "Telnet.h"
#include "Globals.h"
#include <stdio.h>
#include <stdarg.h>
#include <string.h>

namespace Debug {

static uint32_t s_lastPingMs = 0;
static uint32_t s_lastPongMs = 0;
static bool s_wasSerialUp = false;

/** Sends the liveness ping on LIVENESS_PING_MS while (bool)Serial is true,
    and drains any incoming bytes looking for the pong. A fresh false->true
    edge gets an optimistic grace period (lastPongMs stamped "now", an
    immediate ping queued) so output isn't held back before the first
    ping-pong round trip completes. Call once per .ino loop() iteration. */
void SerialLivenessLoop() {
    bool isUp = (bool)Serial;
    if (isUp && !s_wasSerialUp) {
        s_lastPongMs = millis();
        s_lastPingMs = 0;
    }
    s_wasSerialUp = isUp;
    if (!isUp) return;

    uint32_t now = millis();
    if ((uint32_t)(now - s_lastPingMs) >= LIVENESS_PING_MS) {
        Serial.write((uint8_t)LIVENESS_PING_BYTE);
        s_lastPingMs = now;
    }
    while (Serial.available() > 0) {
        if (Serial.read() == LIVENESS_PONG_BYTE) s_lastPongMs = now;
    }
}

/** True while (bool)Serial AND the last pong is within LIVENESS_TIMEOUT_MS
    - see Globals.h's comment on why (bool)Serial alone isn't trusted. */
bool SerialLive() {
    if (!(bool)Serial) return false;
    return (uint32_t)(millis() - s_lastPongMs) < LIVENESS_TIMEOUT_MS;
}

/** Writes one line to Serial only while SerialLive() - this board's Serial
    is native USB (TinyUSB), and writing with nothing enumerated/reading
    can block. Same guard the original firmware used for its Serial output
    on this same hardware, which is why it's safe for termMsgLog()
    (AppLink.cpp) to mirror every INF-and-above call here unconditionally
    instead of only the 2 boot-banner lines this module started with. */
void printSerial(const char *line) {
    if (SerialLive()) Serial.print(line);
}

/** printSerial() + mirrors to the Telnet client (no-op there while
    disabled/unconnected - see Telnet.cpp). Does not append a newline -
    callers pass one if they want one, same as the original PRNT::_print(). */
void print(const char *line) {
    printSerial(line);
    TELNET::Mirror(line);
}

/** printf-style helper, newline-terminated. Truncates silently past 160
    chars - every real call site in this codebase is well under that. */
void log(const char *format, ...) {
    char buf[160];
    va_list args;
    va_start(args, format);
    vsnprintf(buf, sizeof(buf), format, args);
    va_end(args);

    size_t len = strlen(buf);
    if (len < sizeof(buf) - 1) {
        buf[len] = '\n';
        buf[len + 1] = '\0';
    }
    print(buf);
}

} // namespace Debug
