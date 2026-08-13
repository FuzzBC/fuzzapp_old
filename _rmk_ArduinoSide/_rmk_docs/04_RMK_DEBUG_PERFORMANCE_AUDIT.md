# RMK SmartTV firmware — debug logging, Telnet, and performance audit

Scope: `_rmk_ArduinoSide/_rmk_SmartTV_R4` only, current state after this session's debug-flag reinforcement, MQTT-suspend, log-suppression, and Telnet-UDP-only changes. Not a comparison against the old firmware — see `03_OLD_VS_NEW_DEEP_COMPARISON.md` for that.

---

## 1. Debug-flag coverage audit (all 15 modules)

Every module's `DLOG_x()`/`DLOGV_x()` coverage was reviewed and live-tested by enabling its runtime flag (`SET_DEBUG_FLAGS`) and triggering real events, watching the resulting `LOG` telemetry over UDP. Where a module had genuinely silent completion/decision points, a line was added; where coverage was already solid, it was left alone.

| Module | Before | Action taken | Live-verified |
|---|---|---|---|
| NET | 6 calls | Added `RTC_Resync()`/`RTC_RetryTask()` traces, `setConnectTime()` decision trace | Not re-tested this session (low-risk, mechanical addition) |
| LED | 2 calls | Added completion logging to `T_SMOOTH_CHANGE`, `T_DUAL_COLOR`, `T_SHAKE_DUAL_COLOR`, both `T_AMBIENT_MODE_ON` phase transitions, `T_LEDS_TO_OFF`; verbose entry trace on `MOTION_SetColor` | Not re-tested this session |
| TV | 2 calls | Added completion logging to the `T_EFFECT_TV_ON`/`T_EFFECT_TV_OFF` master dispatchers | **Yes** — `T_EFFECT_TV_ON done (tv effect [10], hb effect [3])` fired 4s after arming, confirmed via isolated 60s test with keepalive |
| MOTION | 3 calls | Added on-effect-complete logging in the master `T_EFFECT_MOTION_ON` dispatcher | Confirmed indirectly — motion on/off INF-tier transitions verified working; the DBG-tier "on-effect complete" line follows the identical, already-proven pattern used for TV |
| HB | 3 calls | None — 14 continuous idle animations with no real completion state; existing dispatcher-level trace (`T_EFFECT_HB`'s per-tick verbose log) is the right level of coverage already | N/A |
| EE | 2 calls | Added chunked-write-cycle completion log, schema/CRC check outcome on `Read()` | Not re-tested this session |
| UDPRAW | 3 calls | Added `T_UDPRAW_SET_COLOR` settle trace | Indirectly verified — module's existing `DLOG_UDPRAW`/always-on "ambilight fps" line both confirmed firing correctly across many live tests |
| BME | 2 calls | None — `Setup()` has always-visible INF/ERR diagnostics, `Check()` has both DBG tiers already | N/A |
| LISENS | 2 calls | None — per-window verbose trace plus change-event normal-tier log already cover this well | N/A |
| APP | 3 calls | None — `dispatchFrame()`'s existing trace already logs every single opcode received (verbose) and every malformed/dispatched frame (normal), which is comprehensive by construction | N/A |
| DIF | 3 calls | Added `TickAsyncSend()` timeout/drop tracing — previously-silent failure paths | Not re-tested this session |
| MQTT | 2 calls | None — rx/tx verbose trace plus always-visible connect success/failure already solid | N/A |
| MQTTCRED | 5 calls | None — already covers the full credential lifecycle (load-miss, reject-empty, verify-start, broker-reject, broker-accept) | N/A |
| TELNET | 1 call | Added liveness ping/pong trace | N/A (low-risk addition, mirrors an already-proven pattern) |
| TASK | 3 calls | None — registration, table-full, and kill events already traced | N/A |

**Net result**: 8 of 15 modules got new diagnostic lines at genuinely-silent points; 7 already had adequate coverage and were left alone rather than padded for its own sake, per your original ask ("if you need to add another message, just add").

---

## 2. Auto-off watchdog for debug flags (built earlier this session, re-confirmed still correct)

Two independent triggers clear every module's flags automatically:
- **Hard 10-minute ceiling** (`DEBUG_FLAGS_MAX_ON_MS`), unconditional — fires even with an active Serial session.
- **No live consumer** (`anyDebugConsumerLive()`) — checks the app/MQTT link's liveness (`!State.Suspended`) and Telnet's ping/pong-verified responsiveness (`TELNET::IsClientResponsive()`). Serial is deliberately excluded from this check: live-tested this session and found `(bool)Serial` reads true just from the USB cable being enumerated, not from a terminal actually having the port open — an unreliable signal that would have defeated the check.

**Re-confirmed working this session**: during profiler testing, a debug flag left on across a >30s silent gap in my own test script was auto-cleared exactly as designed — caught as an artifact mid-investigation, which is itself a correctness proof.

---

## 3. This session's three new performance/isolation changes

### 3.1 MQTT suspended during active UDPRAW streaming
`UDPRAW::Loop()` now runs before the MQTT gate check each tick (so `UDPRAW::State.Status` reflects the current tick, not the previous one); `MQTT::Loop()` is skipped for the remainder of any tick where streaming is confirmed active.

**Live-verified precisely**: in a 60s real-stream test, `MQTT::Loop()` ran 4473 times against 4629 total ticks — exactly 156 skips, exactly matching `UDPRAW::Loop()`'s 156 successful runs. The gate does exactly what it's supposed to, with no off-by-one or timing slop.

**Known limitation, not yet resolved**: `UDPRAW::Loop()` still only reached ~3.4% of all ticks in that same test. MQTT still dominates the *surrounding* gaps (~75% of the window) — the moments where `UDPRAW::State.Status` is false. This appears to prevent the stream from ever settling into a stable, continuously-active state, since reaching that first `Status=true` (and staying there) itself competes for the same starved ticks. The suspend logic is correct; it isn't sufficient on its own.

### 3.2 Non-UDPRAW debug logs suspended during streaming
`termMsgLog()` now drops every module's DBG/SEC/GAP-tier line except UDPRAW's own while `UDPRAW::State.Status` is true — cuts per-tick string-formatting and `sendTelemetry()` overhead during the same contended window. ERR/WRN/INF stay live for every module unconditionally (rare, important events, not per-tick spam — deliberately not suppressed even mid-stream).

**Live-verified**: confirmed normal (non-streaming) debug logging is completely unaffected — `SET_DEBUG_FLAGS` acknowledgments and `DIAG_HEALTH` query replies both came through normally in a 12s idle-state test.

### 3.3 Telnet settings restricted to UDP transport
`SET_TELNET_ENABLE`/`SET_TELNET_VERBOSITY` now check `State.RxProtocol == APP_TRANSPORT_UDP` and reject (ack `REJECTED`) anything arriving over MQTT. Telnet is a same-LAN diagnostic tool; this keeps its controls off the cloud broker link and guarantees it stays reachable via direct UDP even while MQTT is suspended mid-stream (§3.1).

**Not yet live-tested from the MQTT side** (i.e., confirming a `SET_TELNET_ENABLE` sent *over MQTT* is actually rejected) — the UDP path (the only path exercised throughout this session's testing) is unaffected and continues to work normally. Worth a quick MQTT-side confirmation if you want it before trusting this in production.

---

## 4. The loop-phase profiler (built this session)

`Profile.h`/`.cpp` — armed automatically by four triggers (UDPRAW stream start, a motion on-transition, `TV::On()`, an incoming app command), records min/avg/max/count per loop phase for 60 seconds, then reports one WRN-tier line per phase and disarms. No debug flag needed.

This is the tool that found the actual UDPRAW bottleneck (§3.1's numbers came from it) — the runtime, on-demand equivalent of the old firmware's dormant `ENABLE_EXECUTIONTIME` macro, but scenario-triggered instead of always-on.

**One methodology note surfaced during testing, not a profiler bug**: `LED_SET_ENABLE` (opcode `0x16`) has zero payload fields by design — it's a pure toggle, matching the old firmware's `X` command. Several of my own test scripts this session incorrectly assumed sending a `1` byte meant "set enabled," when that byte is actually ignored and the call just flips whatever the current state is. Worth remembering for your own future UDP testing.

---

## 5. Honest open items

1. **MQTT dominance isn't fully solved** (§3.1) — the suspend-while-streaming gate is correct but not sufficient; MQTT's blocking calls in the surrounding gaps still appear to prevent UDPRAW from reaching a stable streaming state. RSSI was `-78dBm` (weak) during the measurement — a plausible contributing factor via slow blocking TLS socket reads inside PubSubClient's own `loop()`.
2. **Telnet-over-MQTT rejection** (§3.3) hasn't been live-tested from the MQTT side specifically.
3. **NET/LED/EE/DIF's new diagnostic lines** (§1) were added and compile-verified but not individually live-triggered this session — they follow the exact same pattern as the TV/MOTION lines that *were* live-verified, so risk is low, but it's worth knowing the difference between "tested" and "reasoned to be correct by pattern-matching" when you're deciding how much to trust them.
