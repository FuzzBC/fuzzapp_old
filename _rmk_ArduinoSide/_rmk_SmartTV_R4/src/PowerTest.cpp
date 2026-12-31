/**
 * File:        PowerTest.cpp
 * Description: Supply stability test, see PowerTest.h. The limits are
 *              checked here and not on the PC, so the load also drops when
 *              the PC or the WiFi link is gone. While the test owns the
 *              LEDs all other code keeps running and recording colours,
 *              only its writes to the strips are dropped (see
 *              LED::H_writeStripPixel()), so the end just draws them again.
 * Author:      FuzzBC
 * Date:        2026-12-31
 */
#include "PowerTest.h"                                                // this file's own declarations
#include "Globals.h"                                                  // strips, LED counts, DIF mode constants, log levels
#include "Ina.h"                                                      // INA::State
#include "Led.h"                                                      // LED::setPixel, LED::Show
#include "DifLink.h"                                                  // DIF::TurnOnMax, DIF::RestoreAfterTest
#include "AppLink.h"                                                  // APP::sendPowerTest, APP::termMsgLog

namespace PWRTEST {                                                   // supply stability test namespace

static const uint32_t LEASE_MS = 6000;                                // the test ends when the PC is silent this long
static const uint32_t STEP_MS  = 4000;                                // time spent on each brightness step
static const uint8_t  STEP_PCT = 20;                                  // size of one brightness step, percent
static const uint32_t MAX_MS   = 120000;                              // longest time at the maximum load, steps included

static bool     g_active  = false;                                    // the 0.5 s measuring runs
static uint8_t  g_level   = 0;                                        // LED load in percent, 0 = the test does not own the LEDs
static uint8_t  g_reason  = NONE;                                     // why the last maximum load ended
static bool     g_blind   = false;                                    // the maximum load was started without a sensor, so there are no limits to check
static bool     g_difOn   = false;                                    // the diffuser takes part in the maximum load
static uint16_t g_maxMa   = 0;                                        // current limit, mA
static uint16_t g_minMv   = 0;                                        // voltage limit, mV
static uint32_t g_lease   = 0;                                        // time of the last command from the PC
static uint32_t g_maxFrom = 0;                                        // time the maximum load started
static uint32_t g_sent    = 0;                                        // time of the last sample sent
static uint8_t  g_count   = 0;                                        // INA::State.Count of the last sample sent

bool Active() { return g_active; }                                    // see PowerTest.h
bool Locked() { return g_level != 0; }                                // see PowerTest.h

/**
 * Lights every LED white. The maximum-brightness settings apply, so
 * 100 % is the brightest white the board can show in normal use.
 *
 * @param pct Level, percent of LED_BRIGHTNESS_MAX.
 * @returns void - pushes all three strips as a side effect.
 */
static void drawWhite(uint8_t pct) {                                  // lights every LED white at the given level
    const uint8_t level = (uint16_t)LED_BRIGHTNESS_MAX * pct / 100;   // the same value for red, green and blue
    const uint8_t v     = LED::Limit(level, EE_TV_MAX);               // 12 V strips
    const uint8_t hb    = LED::Limit(level, EE_HB_MAX);               // HeartBeat
    stripFront.fill(stripFront.Color(v, v, v));                       // TV, COM and UCOM
    stripBack.fill(stripBack.Color(v, v, v));                         // BED and LAMP
    stripHB.fill(stripHB.Color(hb, hb, hb));                          // HeartBeat
    stripHB.setPixelColor(0, 0);                                      // this one is never lit in normal use either, see LED::setPixel()
    stripFront.show();                                                // push the front strip
    stripBack.show();                                                 // push the back strip
    stripHB.show();                                                   // push the HeartBeat strip
}

/**
 * Shows a maximum-brightness setting that was changed during the test.
 *
 * @returns void - no-op unless the maximum load is on.
 */
void Redraw() { if (g_level != 0) drawWhite(g_level); }               // same step, new maximums

/**
 * Leaves the maximum load: gives the LEDs back and restores the diffuser.
 *
 * @param reason Why, one of the Reason values.
 * @returns void - no-op if the maximum load is not on.
 */
static void release(uint8_t reason) {                                 // ends the maximum load
    if (g_level == 0) return;                                         // not on
    g_level  = 0;                                                     // unlock first, otherwise the writes below are dropped
    g_reason = reason;                                                // tell the PC why
    for (int i = 0; i < LED_NUM_TOTAL; i++) {                         // walk every LED
        const CRGB c = LED::State.CurrentColor[i];                    // colour recorded while the test owned it
        LED::setPixel(i, c.r, c.g, c.b, LED::State.CurrentBrightness[i], false); // draw it for real
    }
    stripFront.show();                                                // show it now, also during an ambilight stream
    stripBack.show();                                                 // same for the back strip
    stripHB.show();                                                   // and the HeartBeat strip
    if (g_difOn) DIF::RestoreAfterTest();                             // back to what it did before
    g_difOn = false;                                                  // no longer part of the test
    APP::termMsgLog(reason == NONE || reason == TIME_UP ? APP_LOG_INF : APP_LOG_WRN, APP_SRC_TEST, "PWRTEST", __func__,
        "maximum load ended, reason [%u], [%u] mV [%d] mA", reason, INA::State.MilliVolts, INA::State.MilliAmps); // log it
}

/**
 * Ends the whole test.
 *
 * @returns void - sends one last sample with state 0 as a side effect.
 */
static void end() {                                                   // ends the test
    if (!g_active) return;                                            // nothing runs
    release(NONE);                                                    // give everything back
    g_active = false;                                                 // back to the normal measuring pace
    APP::sendPowerTest(0, 0, g_reason, 0);                            // tell the PC
}

/**
 * Checks the limits against the last reading.
 *
 * @returns One of the Reason values, NONE while all is well.
 */
static uint8_t check() {                                              // compares the last reading with the limits
    if (INA::State.Status == INA::NO_SENSOR) return g_blind ? NONE : SENSOR_LOST; // losing the sensor ends the test, never having one does not
    g_blind = false;                                                  // it works (now), so the limits count from here on
    if (INA::State.Status == INA::OVERRANGE) return OVER_RANGE;       // more than the sensor can measure
    if (INA::State.MilliAmps > (int32_t)g_maxMa) return OVER_CURRENT; // above the current limit
    if (INA::State.MilliVolts < g_minMv) return LOW_VOLTAGE;          // below the voltage limit
    return NONE;                                                      // within the limits
}

/**
 * Handles SET_POWER_TEST. The maximum load is refused when the supply is
 * outside the limits already. Without a sensor it runs unchecked: only the
 * steps, the 120 s, the stop command and the lost PC still limit it.
 *
 * @param p Decoded payload.
 * @returns The result for the ACK.
 */
Proto::AckResult Command(const Proto::SetPowerTestPayload &p) {       // handles SET_POWER_TEST
    if (p.mode > CMD_RENEW) return Proto::AckResult::REJECTED;        // unknown mode
    if (p.mode == CMD_RENEW && !g_active) return Proto::AckResult::BLOCKED; // nothing to renew, for example after a restart of the board
    g_lease = TimeNow;                                                // the PC is there
    if (p.mode == CMD_RENEW) return Proto::AckResult::OK;             // only that
    if (p.mode == CMD_END) { end(); return Proto::AckResult::OK; }    // stop everything

    release(NONE);                                                    // both start from the normal state
    g_reason = NONE;                                                  // forget how the last one ended
    if (!g_active) { g_active = true; g_sent = TimeNow; }             // measure every 0.5 s from now on
    if (p.mode == CMD_MEASURE) return Proto::AckResult::OK;           // that is all

    g_maxMa = p.max_ma;                                               // limits for this run
    g_minMv = p.min_mv;                                               // both are checked on every reading
    g_blind = INA::State.Status == INA::NO_SENSOR;                    // the user may run it without a sensor
    if (check() != NONE) return Proto::AckResult::BLOCKED;            // already outside the limits

    g_difOn   = DIF::State.Mode <= DIF_MODE_MAX && !DIF::State.ForcedShutdown && DIF::State.ParfumMin == 0; // leave it alone when it is empty, silent, locked or in a timed run
    if (g_difOn) DIF::TurnOnMax();                                    // continuous, white, full brightness
    g_maxFrom = TimeNow;                                              // the steps start now
    g_level   = STEP_PCT;                                             // first step, this also locks the LEDs
    drawWhite(g_level);                                               // show it
    APP::termMsgLog(APP_LOG_WRN, APP_SRC_TEST, "PWRTEST", __func__, "maximum load started, limits [%u] mA [%u] mV%s, diffuser [%s]", g_maxMa, g_minMv, g_blind ? " NOT CHECKED, no sensor" : "", g_difOn ? "on" : "left alone"); // log it
    return Proto::AckResult::OK;                                      // started
}

/**
 * Runs the test: watches the PC, the limits and the time, raises the load
 * step by step and sends one sample per reading.
 *
 * @param now Current TimeNow snapshot.
 * @returns void.
 */
void Tick(uint32_t now) {                                             // runs the test
    if (!g_active) return;                                            // no test
    if ((uint32_t)(now - g_lease) > LEASE_MS) { end(); return; }      // the PC is gone

    const bool fresh = INA::State.Count != g_count;                   // a new reading has arrived
    if (g_level != 0) {                                               // the maximum load is on
        const uint32_t age = now - g_maxFrom;                         // how long already
        const uint8_t  bad = check();                                 // is a limit broken?
        if (bad != NONE)        release(bad);                         // drop the load at once
        else if (age >= MAX_MS) release(TIME_UP);                     // the test is complete
        else {                                                        // go on
            const uint32_t pct  = (age / STEP_MS + 1) * STEP_PCT;     // level for this age
            const uint8_t  want = pct > 100 ? 100 : pct;              // the last step is 100 %
            if (want != g_level) {                                    // next step
                g_level = want;                                       // remember it
                drawWhite(want);                                      // show it
                if (g_difOn) DIF::TurnOnMax();                        // repeated in case the first packet got lost
            }
        }
    }

    const uint16_t late = (INA::State.Status == INA::NO_SENSOR) ? 0 : 200; // without a sensor there is no reading to wait for
    if (!fresh && (uint32_t)(now - g_sent) < (uint32_t)SAMPLE_MS + late) return; // wait for the next reading, but not longer than that
    g_count = INA::State.Count;                                       // this reading is now used
    g_sent  = now;                                                    // restart the interval
    APP::sendPowerTest(g_level ? 2 : 1, g_level, g_reason, g_difOn ? 1 : 0); // send the sample
}

} // namespace PWRTEST
