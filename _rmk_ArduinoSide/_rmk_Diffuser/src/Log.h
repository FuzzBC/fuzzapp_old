#pragma once // include this header at most once per translation unit
// File: Log.h
// Description: debug output sink (Serial + Telnet), formatting, console reports.
//              Ported 1:1 from _FuZzAPP_Diffuser.ino's LOG namespace.
// Author: FuzzBC
// Date: 2026-08-27
#include <Arduino.h>                                                    // core Arduino types/String

namespace LOG {

void cmdDebugInfo();                                                     // print full state dump (network/diffuser/strip/usage)
void cmdHelp();                                                          // print console command list
void cmdQuickStatus();                                                   // print short power/mode/parfum/strip summary
void dbgPrintf(const char *fmt, ...);                                   // printf-style wrapper over dbgWrite
void dbgWrite(const char *buf);                                         // write buffer to Serial and Telnet
void dbgPrintln(const char *s);                                         // write string plus newline to sinks
char* formatMSG(const char *fmt, ...);                                  // lightweight custom printf formatter (%s/%d/%X/%T/%F/%l)

// LITE - always emitted: state changes, commands that did something, errors,
// boot/network events. Use vlogMsg() (Globals.h macro) for VERBOSE-only lines.
void logMsg(const char *tag, const char *fmt, ...);                    // tagged, level-inferred log line

void telnetWrite(const char *buf);                                      // write buffer to Telnet client, LF to CRLF
const char* uptimeStr(unsigned long ms);                                // format ms as "Dd HHh MMm SSs"

} // namespace LOG
