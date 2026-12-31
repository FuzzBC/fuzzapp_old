#pragma once                                                          // include this header only once per source file
/**
 * File: WifiFx.h
 * Description: "Connecting to WiFi" light effect on the 10 COM LEDs, and the
 *              lock that keeps every other effect away from them meanwhile.
 * Author: FuzzBC
 * Date: 2026-12-22
 */
#include <Arduino.h>                                                    // core Arduino types

namespace WIFIFX {                                                      // WiFi connecting effect namespace

void Tick();                                                            // starts, draws and ends the effect; call it often, it never waits
void Wait(uint32_t ms);                                                 // waits ms milliseconds while the effect keeps moving
bool Locked(int gIdx);                                                  // true while the effect owns this LED, nobody else may draw it
bool Finishing();                                                       // true during the two green blinks, long blocking calls should wait

} // namespace WIFIFX
