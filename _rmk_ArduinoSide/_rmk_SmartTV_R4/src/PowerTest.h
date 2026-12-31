#pragma once                                                          // include this header only once per source file
/**
 * File: PowerTest.h
 * Description: Supply stability test for the Supply graph in LEDsTools.
 *              While it runs, the supply is measured and sent every 0.5 s.
 *              On request it also drives every load to its maximum (all
 *              LEDs white, diffuser continuous with white light), watches
 *              the limits and then puts everything back.
 *              Nothing is written to the EEPROM.
 * Author: FuzzBC
 * Date: 2026-12-31
 */
#include <Arduino.h>                                                    // core Arduino types
#include <protocol_opcodes.h>                                           // Proto::AckResult, SetPowerTestPayload

namespace PWRTEST {                                                     // supply stability test namespace

static const uint16_t SAMPLE_MS = 500;                                  // time between two measurements

enum Mode : uint8_t {                                                   // SET_POWER_TEST's mode field
    CMD_END     = 0,                                                    // stop everything
    CMD_MEASURE = 1,                                                    // measure only, or leave the maximum load
    CMD_MAXIMUM = 2,                                                    // measure and go to the maximum load in steps
    CMD_RENEW   = 3                                                     // "I am still here"; never starts anything
};

enum Reason : uint8_t {                                                 // why the maximum load ended, TELEM_POWER_TEST's reason field
    NONE = 0, OVER_CURRENT = 1, LOW_VOLTAGE = 2, OVER_RANGE = 3, SENSOR_LOST = 4, TIME_UP = 5 // 0 = running, or ended on request
};

Proto::AckResult Command(const Proto::SetPowerTestPayload &p);          // handles SET_POWER_TEST
void Tick(uint32_t now);                                                // call every loop(), right after INA::Tick()
bool Active();                                                          // true while the 0.5 s measuring runs
bool Locked();                                                          // true while the test owns every LED, nobody else may draw
void Redraw();                                                        // shows a changed maximum-brightness setting during the test

} // namespace PWRTEST
