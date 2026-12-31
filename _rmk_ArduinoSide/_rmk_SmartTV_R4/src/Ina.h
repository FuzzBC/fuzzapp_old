#pragma once                                                          // include this header only once per source file
/**
 * File: Ina.h
 * Description: INA219 voltage/current sensor (I2C 0x40, 0.1 ohm shunt) on
 *              the 12 V supply input. The board works the same without it:
 *              it then sends 0 V and 0 A to the app.
 * Author: FuzzBC
 * Date: 2026-12-31
 */
#include <Arduino.h>                                                    // core Arduino types

namespace INA {                                                         // INA219 supply-monitor namespace

enum Status : uint8_t {                                                 // wire values of TELEM_POWER's status field
    NO_SENSOR = 0,                                                      // nothing answers at the sensor's address
    OK        = 1,                                                      // both readings are valid
    OVERRANGE = 2                                                       // current is above what the sensor can measure (3.2 A)
};

typedef struct INAx {                                                   // last supply reading
    uint16_t MilliVolts = 0;                                            // supply voltage, mV
    int16_t  MilliAmps  = 0;                                            // supply current, mA (negative = VIN+ and VIN- swapped)
    uint8_t  Status     = NO_SENSOR;                                    // one of the Status values above
    uint8_t  Count      = 0;                                            // goes up by one with every good reading
} INAx;                                                                 // supply reading type

extern INAx State;                                                      // the single supply reading of this board

void Tick(uint32_t now);                                                // reads the sensor when it is due; call every loop(), after BME::Setup()
void Debug();                                                           // prints the last reading, part of the BME diagnostics page

} // namespace INA
