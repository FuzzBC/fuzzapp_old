/* ------------------------------------------------------------------------ */
/* _rmk_SmartTV_R4.ino -- module-split rebuild                              */
/* FuZzAPP SmartTV R4 -- Arduino UNO R4 WiFi                                 */
/* ------------------------------------------------------------------------ */
/*
 * Clean-room rewrite of _ArduinoSide/_FuZzAPP_SmartTV_R4 -- see
 * _rmk_docs/00_PLAN.md for the full rebuild plan and _rmk_Shared/01_PROTOCOL.md
 * for the binary wire protocol this firmware now speaks on both links.
 * setup()/loop() just wire together each module's own Setup()/Loop() -
 * all real behaviour lives in src/*.
 */
#include "src/Globals.h"
#include "src/Scheduler.h"
#include "src/Led.h"
#include "src/Lisens.h"
#include "src/Hb.h"
#include "src/Tv.h"
#include "src/Motion.h"
#include "src/Eeprom.h"
#include "src/Udpraw.h"
#include "src/Bme.h"
#include "src/Net.h"
#include "src/AppLink.h"
#include "src/DifLink.h"
#include "src/Mqtt.h"
#include "src/MqttCred.h"
#include "src/Telnet.h"
#include "src/Debug.h"

void setup() {
    Serial.begin(SERIAL_BAUD);
    randomSeed(analogRead(A0));
    delay(2000);   // wait for Serial Monitor

    Debug::log("~ SETUP ~ %s", FW_NAME);

    NET::Setup();           // WiFi connect (blocking, bounded) + first NTP attempt
    NET::RTC_Begin();       // NTP sync (must follow WiFi) - no-op if Setup() already got it
    UDPRAW::UdpSet();       // ambilight UDP socket, port 5568 (see UDPRAW::Setup()'s own WiFi guard)
    UDPRAW::Setup();
    APP::Setup();           // phone UDP socket, port 8472
    DIF::Setup();           // diffuser UDP socket, port 8439 + its two locked tasks
    MQTTCRED::Load();       // cached MQTT user/pass, own EEPROM anchor
    MQTT::Setup();          // HiveMQ Cloud TLS link (parallel to UDP)
    BME::Setup();           // I2C temperature/humidity
    LISENS::Setup();        // analog ambient light sensor
    EE::Read();             // load persisted settings (schema+CRC gated, see Eeprom.cpp)
    EE::SelfTest();         // verify last boot's EEPROM pattern actually survived

    LED::Setup();           // NeoPixel strips + pixel-order shuffle + refresh task

    TELNET::Setup();        // listens on port 23, mirroring stays OFF until SET_TELNET_ENABLE

    pinMode(MOTION_PIN_COM, INPUT);
    pinMode(MOTION_PIN_BED, INPUT_PULLUP);

    delay(1000);

    Debug::log("~ LOOP ~");
}

// Wraps one loop() phase with a micros()-timed PROFILE::Record() sample -
// see Profile.h. The bracketing micros() calls run unconditionally (cheap:
// 2 calls + a subtraction), Record() itself only actually stores the
// sample while a recording window is armed.
#define PROF(ph, stmt) do { uint32_t __profT0 = micros(); stmt; PROFILE::Record(PROFILE::ph, micros() - __profT0); } while (0)

void loop() {
    TimeNow = millis();

    // USB-CDC Serial has no connect callback and plain (bool)Serial turned
    // out not to be a trustworthy one either - live-tested this session:
    // it reads true just from the cable being enumerated, not from a
    // terminal actually having the port open, so a (bool)Serial edge could
    // fire once at boot and never again for the rest of the session
    // (exactly the "banner never shows up" symptom that was reported).
    // Debug::SerialLive() (Debug.cpp) is the real signal instead - a
    // silent ping/pong the FlashConsole Compiler app auto-replies to -
    // and its own false->true edge is what triggers the banner now.
    // SerialLivenessLoop() must run first so SerialLive() reflects this
    // tick's freshest state before anything reads it below.
    PROF(PH_SERIAL_LIVENESS, Debug::SerialLivenessLoop());
    static bool wasSerialLive = false;
    bool isSerialLive = Debug::SerialLive();
    if (isSerialLive && !wasSerialLive) {
        APP::sendWelcomeBanner("SERIAL");
    }
    wasSerialLive = isSerialLive;

    PROF(PH_APP_LOOP, APP::Loop());
    PROF(PH_DIF_LOOP, DIF::Loop());
    PROF(PH_DIF_TICK_ASYNC, DIF::TickAsyncSend());   // advance any staged diffuser send one non-blocking step
    PROF(PH_SCHED_RUN, SCHED::RunTasks(TimeNow));

    // UDPRAW::Loop() moved ahead of MQTT::Loop() so State.Status below
    // reflects THIS tick's stream state, not last tick's - see the MQTT
    // suspend comment right below for why the ordering matters here.
    if (LED::State.Enabled) {
        PROF(PH_UDPRAW_LOOP, UDPRAW::Loop());
        PROF(PH_TV_STATUS, TV::Status());
    }

    // MQTT::Loop() suspended for the entire duration a stream is active -
    // live-measured this session with the loop-phase profiler (Profile.h):
    // MQTT::Loop() alone consumed 62.7% of a 60s window (avg 10.1ms/call,
    // one call up to 30.7ms - PubSubClient's own loop() does blocking TLS
    // socket reads, worse under a weak RSSI), and together with APP::Loop()
    // (one call spiked to 10.3s) left UDPRAW::Loop() - the function that
    // actually drains the ambilight socket - scheduled only 5 times in 60
    // seconds. An earlier attempt this session gated DIF::Loop()+MQTT::Loop()
    // together only AFTER UDPRAW::State.Status was already true and showed
    // no improvement - it couldn't have: reaching that first true requires
    // UDPRAW::Loop() to get a turn at all, which is exactly what MQTT was
    // starving. This version skips MQTT unconditionally for the rest of
    // THIS tick the moment Status is true (checked fresh, right after
    // UDPRAW::Loop() above), so the very tick a stream starts already
    // stops competing for the WiFi link. DIF::Loop() stays ungated - the
    // profiler showed it's cheap (avg ~1.4ms), not a contributor.
    if (!UDPRAW::State.Status) {
        PROF(PH_MQTT_LOOP, MQTT::Loop());
    }

    if (LED::State.Enabled) {
        if (!UDPRAW::State.Status) {
            // TELNET::Loop() (and MOTION/LED refresh below) deliberately
            // skipped while a stream is active - same "nothing non-essential
            // runs while UDPRAW owns the strip" rule the original firmware
            // applied everywhere else (LED::Refresh, MOTION::Status,
            // NET::Check, dual-colour/ambient-mode commands - see 01_
            // PROTOCOL.md's port notes). Telnet didn't exist as a runtime
            // toggle in the original, so it never had a precedent here, but
            // TELNET_Srv.available() being polled unconditionally every
            // single iteration - on a WiFiS3 API already documented
            // elsewhere (Telnet.cpp) as unreliable/slow on this board - is
            // exactly the kind of per-tick cost that rule exists to avoid.
            PROF(PH_TELNET_LOOP, TELNET::Loop());
            PROF(PH_MOTION_STATUS, MOTION::Status());
            if (LED::ShouldRefresh(TimeNow)) {
                PROF(PH_LED_REFRESH, LED::Refresh(TimeNow));
            }
        }
    } else {
        PROF(PH_TELNET_LOOP, TELNET::Loop());
    }

    // Coalesced app colour sync: flush at most one TELEM_COLOR_SYNC frame
    // per FPS period, draining every LED marked dirty since the last flush.
    PROF(PH_APP_COLORSYNC, APP::TickColorSync(TimeNow));

    PROFILE::Tick();
}
