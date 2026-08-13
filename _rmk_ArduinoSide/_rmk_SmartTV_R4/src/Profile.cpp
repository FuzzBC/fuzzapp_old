#include "Profile.h"
#include "Globals.h"
#include "Debug.h"

namespace PROFILE {

const char* const REASON_UDPRAW  = "UDPRAW";
const char* const REASON_MOTION  = "MOTION";
const char* const REASON_TV_ON   = "TV_ON";
const char* const REASON_APP_MSG = "APP_MSG";

static const char* const PHASE_NAME[PH_COUNT] = {
    "SerialLiveness", "APP::Loop", "DIF::Loop", "DIF::TickAsyncSend", "MQTT::Loop",
    "SCHED::RunTasks", "UDPRAW::Loop", "TV::Status", "TELNET::Loop", "MOTION::Status",
    "LED::Refresh", "APP::TickColorSync",
};

struct PhaseStats {
    uint32_t count;
    uint32_t sumUs;
    uint32_t minUs;
    uint32_t maxUs;
};

static bool       s_armed  = false;
static const char *s_reason = nullptr;
static uint32_t   s_startMs = 0;
static PhaseStats s_stats[PH_COUNT];

static void resetStats() {
    for (int i = 0; i < PH_COUNT; i++) {
        s_stats[i].count = 0;
        s_stats[i].sumUs = 0;
        s_stats[i].minUs = 0xFFFFFFFFUL;
        s_stats[i].maxUs = 0;
    }
}

void Arm(const char *reason) {
    if (s_armed) return;
    s_armed   = true;
    s_reason  = reason;
    s_startMs = millis();
    resetStats();
    // Debug::log(), not APP::termMsgLog() - this must stay Serial/Telnet-only
    // (never sent to the app over UDP/MQTT telemetry), even with every
    // per-module debug flag off. termMsgLog() always forwards WRN-tier
    // lines to the app regardless of flag state (only DBG/SEC/GAP are
    // flag-gated), which is exactly what put these in the phone's TERM
    // console unexpectedly.
    Debug::log("[WRN] [APP::Profile] window armed, reason=[%s], recording for [%lu] ms", reason, (unsigned long)PROFILE_WINDOW_MS);
}

void Record(Phase p, uint32_t deltaUs) {
    if (!s_armed || p < 0 || p >= PH_COUNT) return;
    PhaseStats &s = s_stats[p];
    s.count++;
    s.sumUs += deltaUs;
    if (deltaUs < s.minUs) s.minUs = deltaUs;
    if (deltaUs > s.maxUs) s.maxUs = deltaUs;
}

static void report() {
    uint32_t elapsedMs = millis() - s_startMs;
    Debug::log("[WRN] [APP::Profile] ==== window [%s] done after [%lu] ms ====", s_reason, (unsigned long)elapsedMs);
    for (int i = 0; i < PH_COUNT; i++) {
        const PhaseStats &s = s_stats[i];
        if (s.count == 0) continue;
        uint32_t avgUs = s.sumUs / s.count;
        Debug::log("[WRN] [APP::Profile] %s: n=[%lu] min=[%lu]us avg=[%lu]us max=[%lu]us total=[%lu]us",
            PHASE_NAME[i], (unsigned long)s.count, (unsigned long)s.minUs, (unsigned long)avgUs, (unsigned long)s.maxUs, (unsigned long)s.sumUs);
    }
    s_armed = false;
}

void Tick() {
    if (!s_armed) return;
    if ((uint32_t)(millis() - s_startMs) >= PROFILE_WINDOW_MS) {
        report();
    }
}

} // namespace PROFILE
