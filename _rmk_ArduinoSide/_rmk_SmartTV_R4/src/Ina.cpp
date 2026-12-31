/**
 * File:        Ina.cpp
 * Description: INA219 voltage/current sensor on the 12 V supply input.
 *              Tick() reads it once per second and hands the values to
 *              APP::updPower(), which sends TELEM_POWER only on a change.
 *              Uses plain Wire calls, a library would only cost memory.
 *              The bus itself is started by BME::Setup().
 * Author:      FuzzBC
 * Date:        2026-12-31
 */
#include "Ina.h"                                                      // this file's own declarations
#include "Globals.h"                                                  // Wire, UDPRAW::State, log levels
#include "PowerTest.h"                                                // PWRTEST::Active, SAMPLE_MS
#include "AppLink.h"                                                  // APP::updPower, APP::termMsgLog

namespace INA {                                                       // INA219 supply-monitor namespace

INAx State;                                                           // the single supply reading of this board

static const uint8_t  I2C_ADDR   = 0x40;                              // module address with A0 and A1 left open
static const uint8_t  REG_CONFIG = 0x00;                              // settings register
static const uint8_t  REG_SHUNT  = 0x01;                              // voltage across the shunt, 10 uV per step
static const uint8_t  REG_BUS    = 0x02;                              // supply voltage, 4 mV per step, in bits 15-3
// 32 V range, +-320 mV shunt range, both averaged over 128 samples (68 ms
// each) so the fast LED dimming does not make the reading jump, continuous.
static const uint16_t CONFIG     = 0x3FFF;                            // settings value described above
static const int16_t  SHUNT_MAX  = 32000;                             // end of the +-320 mV range = 3.2 A on 0.1 ohm
static const uint16_t READ_MS    = 1000;                              // time between two readings
static const uint16_t STREAM_MS  = 5000;                              // same while an ambilight stream needs the WiFi link
static const uint16_t RETRY_MS   = 10000;                             // time between two searches for a missing sensor
static const uint8_t  MAX_FAILS  = 3;                                 // failed readings in a row before the sensor counts as gone

/**
 * Reads one 16-bit register.
 *
 * @param reg Register number.
 * @param out Receives the value, untouched on failure.
 * @returns true if the sensor answered.
 */
static bool readReg(uint8_t reg, uint16_t &out) {                     // reads one 16-bit register
    Wire.beginTransmission(I2C_ADDR);                                 // address the sensor
    Wire.write(reg);                                                  // select the register
    if (Wire.endTransmission() != 0) return false;                    // no answer
    if (Wire.requestFrom(I2C_ADDR, (uint8_t)2) != 2) return false;    // both bytes must arrive
    const uint8_t hi = Wire.read();                                   // high byte comes first
    const uint8_t lo = Wire.read();                                   // then the low byte
    out = ((uint16_t)hi << 8) | lo;                                   // join them
    return true;                                                      // value is valid
}

/**
 * Looks for the sensor and writes its settings.
 *
 * @returns true if the sensor accepted them.
 */
static bool begin() {                                                 // looks for the sensor and sets it up
    Wire.beginTransmission(I2C_ADDR);                                 // address the sensor
    Wire.write(REG_CONFIG);                                           // select the settings register
    Wire.write((uint8_t)(CONFIG >> 8));                               // high byte first
    Wire.write((uint8_t)(CONFIG & 0xFF));                             // then the low byte
    return Wire.endTransmission() == 0;                               // 0 = the sensor accepted all of it
}

/**
 * Reads the sensor when it is due and reports a change to the app. While
 * no sensor answers it only tries again every RETRY_MS.
 *
 * @param now Current TimeNow snapshot.
 * @returns void - updates State and may send TELEM_POWER as a side effect.
 */
void Tick(uint32_t now) {                                             // reads the sensor when it is due
    static uint32_t last  = 0;                                        // time of the last reading or search
    static uint16_t wait  = 0;                                        // time to wait after it, 0 = search at once after boot
    static uint8_t  fails = 0;                                        // failed readings in a row
    static bool     ready = false;                                    // the sensor was found and set up
    const uint16_t due = (ready && PWRTEST::Active()) ? PWRTEST::SAMPLE_MS : wait; // the stability test needs a reading every 0.5 s
    if ((uint32_t)(now - last) < due) return;                         // not due yet
    last = now;                                                       // remember this turn

    if (!ready) {                                                     // not found so far
        ready = begin();                                              // try to set it up
        wait  = ready ? READ_MS : RETRY_MS;                           // first reading needs its averaging time, so it comes next turn
        if (!ready) { APP::updPower(); return; }                      // still nothing there, repeat the zeros for the app
        fails = 0;                                                    // start counting again
        APP::termMsgLog(APP_LOG_INF, APP_SRC_BME, "INA", __func__, "INA219 found on I2C address [0x%02X]", I2C_ADDR); // log it
        return;                                                       // nothing measured yet, Status stays NO_SENSOR until then
    }

    wait = UDPRAW::State.Status ? STREAM_MS : READ_MS;                // leave the WiFi link to a running stream
    uint16_t shunt = 0, bus = 0;                                      // raw register values
    if (!readReg(REG_SHUNT, shunt) || !readReg(REG_BUS, bus)) {       // the sensor did not answer
        if (++fails < MAX_FAILS) return;                              // may be a single disturbance, keep the last values
        State.MilliVolts = 0; State.MilliAmps = 0;                    // the old values are no longer true
        State.Status = NO_SENSOR;                                     // no reading any more
        ready = false;                                                // back to searching
        wait = RETRY_MS;                                              // first search a little later
        APP::termMsgLog(APP_LOG_ERR, APP_SRC_BME, "INA", __func__, "INA219 stopped answering"); // log it
        APP::updPower();                                              // send zeros to the app
        return;                                                       // done for this turn
    }
    fails = 0;                                                        // a good reading ends the count

    const int16_t raw = (int16_t)shunt;                               // the shunt value is signed
    State.MilliVolts = (uint16_t)((bus >> 3) * 4);                    // 4 mV per step
    State.MilliAmps  = raw / 10;                                      // 10 uV on 0.1 ohm = 0.1 mA per step
    State.Status     = (raw >= SHUNT_MAX || raw <= -SHUNT_MAX) ? OVERRANGE : OK; // at the end of the range the real current is higher
    State.Count++;                                                    // tell the stability test that this one is new
    APP::updPower();                                                  // send it if it changed enough
}

/**
 * Prints the last reading, on the BME page of the diagnostics.
 *
 * @returns void - logs two lines as a side effect.
 */
void Debug() {                                                        // prints the last reading
    APP::termMsgLog(APP_LOG_INF, APP_SRC_BME, "INA", __func__, "==== INA219 supply ===="); // section header
    if (State.Status == NO_SENSOR) APP::termMsgLog(APP_LOG_INF, APP_SRC_BME, "INA", __func__, "Sensor [NOT FOUND] on I2C address [0x%02X]", I2C_ADDR); // nothing there
    else APP::termMsgLog(APP_LOG_INF, APP_SRC_BME, "INA", __func__, "Supply [%u] mV [%d] mA%s", State.MilliVolts, State.MilliAmps, State.Status == OVERRANGE ? " [OVER RANGE]" : ""); // last reading
}

} // namespace INA
