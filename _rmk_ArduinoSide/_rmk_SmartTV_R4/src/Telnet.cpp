#include "Telnet.h"
#include "Globals.h"
// APP::sendWelcomeBanner()/termMsgLog() for the client-accept banner/trace
// below. This client-accept branch is UNRELIABLE on this board, not
// simply "never fires" as an earlier version of this comment claimed:
// live-tested repeatedly (direct TCP connect + a UDP-triggered
// termMsgLog() line that should arrive on the Telnet socket) - one
// attempt got the line through cleanly, four immediately following
// attempts (same board, same session, nothing else changed) got nothing
// at all, TCP connect always reporting success regardless. WiFiS3's
// WiFiServer::available() genuinely seems to recognize a pending client
// only sometimes here. Root cause is inside the WiFiS3 library, not this
// code; not chased further since the UDP/MQTT LOG frame termMsgLog()
// always sends (see AppLink.cpp) and already covers live diagnostics
// without depending on this working. Left wired since it clearly CAN
// work - useful if a future WiFiS3 update makes it reliable.
#include "AppLink.h"

namespace TELNET {

static uint32_t s_lastPingMs = 0;
static uint32_t s_lastPongMs = 0;
static bool s_wasClientUp = false;

/** Starts the WiFiServer listening on TELNET_PORT. Mirroring stays off
    (TELNETx::Enabled defaults false, never persisted) until SetEnabled(true)
    is called - see AppLink.cpp's SET_TELNET_ENABLE handler. Call once in
    setup(), after WiFi connects. */
void Setup() {
    TELNET_Srv.begin();
}

/** Sends the liveness ping on LIVENESS_PING_MS while a client looks
    connected, and drains incoming bytes looking for the pong. A fresh
    connection gets the same optimistic grace period as Debug.cpp's Serial
    version - see its comment. */
static void livenessTick() {
    bool isUp = IsClientConnected();
    if (isUp && !s_wasClientUp) {
        s_lastPongMs = millis();
        s_lastPingMs = 0;
    }
    s_wasClientUp = isUp;
    if (!isUp) return;

    uint32_t now = millis();
    if ((uint32_t)(now - s_lastPingMs) >= LIVENESS_PING_MS) {
        DLOGV_TELNET("liveness ping sent");
        TELNET_Cli.write((uint8_t)LIVENESS_PING_BYTE);
        s_lastPingMs = now;
    }
    while (TELNET_Cli.available() > 0) {
        if (TELNET_Cli.read() == LIVENESS_PONG_BYTE) {
            DLOGV_TELNET("liveness pong received");
            s_lastPongMs = now;
        }
    }
}

/** Accepts a new client (evicting whatever was connected before - single
    slot, same policy as the Diffuser's Telnet) and drops a dead one.
    Call every loop() iteration. */
void Loop() {
    if (!TELNET::State.Enabled) {
        if (TELNET_Cli.connected()) TELNET_Cli.stop();
        return;
    }

    // WiFiS3's WiFiServer has no hasClient() (unlike ESP8266/ESP32) -
    // available() itself is both the "is one waiting" check and the accept
    // step; it returns an unconnected WiFiClient when nothing's pending.
    WiFiClient incoming = TELNET_Srv.available();
    if (incoming) {
        if (TELNET_Cli.connected()) TELNET_Cli.stop();
        TELNET_Cli = incoming;
        APP::termMsgLog(APP_LOG_WRN, APP_SRC_SYS, "APP", "Telnet::Loop", "client accepted, connected=[%d]", (int)TELNET_Cli.connected());
        APP::sendWelcomeBanner("TELNET");
    }

    livenessTick();
}

void SetEnabled(bool on) {
    DLOG_TELNET("enabled [%d] -> [%d]", (int)TELNET::State.Enabled, (int)on);
    TELNET::State.Enabled = on;
    if (!on && TELNET_Cli.connected()) TELNET_Cli.stop();
}

bool IsEnabled() {
    return TELNET::State.Enabled;
}

bool IsClientConnected() {
    return TELNET::State.Enabled && TELNET_Cli && TELNET_Cli.connected();
}

bool IsClientResponsive() {
    if (!IsClientConnected()) return false;
    return (uint32_t)(millis() - s_lastPongMs) < LIVENESS_TIMEOUT_MS;
}

void SetVerbosity(uint8_t level) {
    TELNET::State.Verbosity = level;
}

uint8_t Verbosity() {
    return TELNET::State.Verbosity;
}

/** Mirrors one line to the connected client - no-op while disabled or no
    client is attached. Called by Debug::print(). */
void Mirror(const char *line) {
    // NOTE: deliberately no DLOG*_TELNET() call anywhere in this function -
    // termMsgLog() (AppLink.cpp) calls Mirror() to reach the Telnet client,
    // so any DLOG*_TELNET() call here would feed straight back into
    // termMsgLog() -> Mirror() again the instant DBG_TELNET(_V) is on and
    // SET_TELNET_VERBOSITY is raised to match - infinite recursion.
    if (!IsClientResponsive()) return;
    TELNET_Cli.print(line);
}

} // namespace TELNET
