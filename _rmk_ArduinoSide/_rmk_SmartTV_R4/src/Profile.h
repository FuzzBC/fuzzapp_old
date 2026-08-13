#pragma once
// Profile.h - opt-in per-phase loop() execution-time recorder, for
// diagnosing whether a specific real-world situation (ambilight
// streaming, a motion trigger, a TV on/off transition, an incoming app
// command) correlates with any one phase of loop() slowing down. This is
// the runtime equivalent of the original firmware's compile-time-only
// ENABLE_EXECUTIONTIME macro (per-phase micros() timing for APP::Loop/
// DIF::Loop/MQTT::Loop/scheduler/UDPRAW/TV/MOTION/LED.show()) - same idea,
// armed on demand instead of always compiled in, and reported over the
// normal LOG channel instead of Serial-only.
//
// Armed automatically by each of the four trigger call sites (see
// PROFILE::Arm()); once armed, PROFILE::Record() (called once per loop()
// phase, see the .ino) accumulates count/min/avg/max per Phase for up to
// PROFILE_WINDOW_MS (60s), then PROFILE::Tick() (called once per .ino
// loop() iteration) notices the window has elapsed, reports one WRN-tier
// line per phase, and disarms - no debug flag needed to see the result,
// same "cheap and always visible" precedent as UDPRAW::Loop()'s
// "ambilight fps" line. Only one recording runs at a time; a re-arm while
// already armed for a DIFFERENT reason is ignored (first trigger wins) so
// overlapping situations (e.g. an app command arriving mid-stream) don't
// reset an in-progress window.
#include <Arduino.h>

namespace PROFILE {

enum Phase {
    PH_SERIAL_LIVENESS = 0,
    PH_APP_LOOP,
    PH_DIF_LOOP,
    PH_DIF_TICK_ASYNC,
    PH_MQTT_LOOP,
    PH_SCHED_RUN,
    PH_UDPRAW_LOOP,
    PH_TV_STATUS,
    PH_TELNET_LOOP,
    PH_MOTION_STATUS,
    PH_LED_REFRESH,
    PH_APP_COLORSYNC,
    PH_COUNT
};

extern const char* const REASON_UDPRAW;
extern const char* const REASON_MOTION;
extern const char* const REASON_TV_ON;
extern const char* const REASON_APP_MSG;

/** Starts a 60s recording window if nothing is already armed. No-op while
    a window (for this or any other reason) is already in progress. */
void Arm(const char *reason);

/** Adds one phase-timing sample. No-op while nothing is armed - the
    micros() calls bracketing each phase in the .ino still happen either
    way (cheap: 2 calls + a subtraction), but the sample itself is
    discarded when not recording. */
void Record(Phase p, uint32_t deltaUs);

/** Call exactly once per .ino loop() iteration, after every phase has
    reported via Record(). No-op while nothing is armed. Auto-reports (one
    line per phase) and disarms once PROFILE_WINDOW_MS has elapsed since
    Arm(). */
void Tick();

} // namespace PROFILE
