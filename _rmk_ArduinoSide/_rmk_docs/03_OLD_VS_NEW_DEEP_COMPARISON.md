# SmartTV R4: old firmware vs. new (rmk) firmware — deep comparison report

Compiled from a parallel research pass (protocol byte-savings, LED/TV/effects mechanics, full feature inventory) plus live hardware testing this session. Old = `_ArduinoSide/_FuZzAPP_SmartTV_R4` (frozen, read-only). New = `_rmk_ArduinoSide/_rmk_SmartTV_R4` (this rebuild).

---

## Part 1 — Protocol data savings, with worked examples

### Frame overhead

**Old** has no single envelope — three different, unchecksummed conventions depending on the command:
- Bare commands (no ACK wanted): 0 bytes overhead, e.g. `k` (keepalive) is exactly 1 byte.
- ACK-wanted commands: `"#" + 2-hex seq` prefix (+3 bytes on the request), answered by a separate 4-byte `"#SSR"` reply.
- Term-log lines: `'*' + level(1 hex) + source(2 hex) + seq(2 hex)` = 6 ASCII bytes before any text.
- The `'L','K'` colour-sync path: a bare 2-byte binary tag, no seq, no ACK, no checksum.
- **No checksum anywhere**, on any of the three styles. A bit-flipped UDP payload is parsed as-is.

**New** has exactly one envelope, always the same size:
```
MAGIC(1) + FLAGS(1) + SEQ(1) + OPCODE(1)  ...payload (0-247B)...  CRC8(1)
```
Fixed overhead = **5 bytes**, every opcode, command or telemetry. Requesting an ACK is free (`ACK_REQ` is a bit in `FLAGS`, already being sent) — unlike old's +3-byte `"#SS"` prefix.

**CRC8** (Dallas/Maxim, poly 0x31) covers every frame. `ParseFrame()` drops a frame on mismatch (no NACK — the sequence/opcode can't be trusted enough to address a reply). Strict reliability upgrade: old has zero error detection on any of its three envelope styles.

### Six worked examples (byte-for-byte)

**LED colour set** — old `"LC0A1E64"` (8B) vs new `F2 01 07 10 0A 1E 64 <CRC8>` (8B) — **0%**, but new adds a checksum and, priced with an ACK round-trip, old needs 15B total vs new's 14B (**-7%**).

**TV test-mode on** — old `"@01"` (3B) vs new `F2 01 12 41 01 <CRC8>` (6B) — **+100%** (fixed-overhead-dominated, see "where new is bigger" below).

**Diagnostic query** — old `K09` reply is **Serial-only**, never reaches the app at all; the nearest UDP-reachable old command is `!00` (3B request). New `DIAG_HEALTH` (6B request) is uniformly reachable over the same opcode space as everything else — closes a real functional gap, not just a size comparison.

**Status telemetry push** — old `"s01020002 01"`-style (11B) vs new `F2 04 1A 30 01 02 00 02 01 <CRC8>` (10B) — **-9%**.

**Colour-sync (`LK`/`TELEM_COLOR_SYNC`)** — the compression algorithm itself is **unchanged**: both firmwares run-length-encode into FILL (`op+start+count+r+g+b` = 6B, paints up to 255 LEDs) and SETN (`op+count+N×{idx,r,g,b}` = 2+4N bytes) records. On 61 LEDs set to one colour: naive per-LED encoding = 244B, one FILL record = 6B — a **97.5% reduction**, identical under both protocols. Where the protocols *do* differ is the envelope: old's bare `'L','K'` tag (2B) undercuts new's mandatory 5-byte envelope, so a single-colour full-strip FILL is old=8B vs new=11B (**+37.5%, one of the clearest "new is bigger" cases**) — though at realistic steady-state (~250B worst-case packets), the 3-byte delta is noise.

**Diffuser dual-colour turn-on** — old `"Dn02FF80000040FFC8011E"` (22B) vs new (11B payload + 5B envelope = 16B) — **-27.3%**.

### Summary table (31 rows, independently derived from dispatch code)

| Command / Opcode | Old (B) | New (B) | Δ |
|---|---|---|---|
| `k` KEEPALIVE | 1 | 5 | +400% |
| `Z`/HELLO | 1 | 6 | +500% (adds real version negotiation) |
| `LC` LED_SET_COLOR | 8 | 8 | 0% |
| `LD` LED_SET_DUAL_COLOR | 14 | 12 | -14.3% |
| `LO`+61 chars LED_SET_SELECTION | 63 | 13 | **-79.4%** |
| `LB` LED_SET_BRIGHTNESS | 4 | 6 | +50% |
| `X` LED_SET_ENABLE | 1 | 5 | +400% |
| `LK` FILL TELEM_COLOR_SYNC (1 colour) | 8 | 11 | +37.5% |
| `LD` reply TELEM_DUAL_COLOR | 14 | 11 | -21.4% |
| `LM` TELEM_MAX_BRIGHTNESS | ~4 | 6 | +50% |
| `E` TELEM_ENABLE | 2 | 6 | +200% |
| `S` SETTINGS_READ_ALL (request) | 1 | 5 | +400% |
| `Sii` SETTINGS_READ_ONE (request) | 3 | 6 | +100% |
| `SiiVV` SETTINGS_WRITE (1 pair) | 5 | 7 | +40% |
| `SiiVV`×10 pairs SETTINGS_WRITE | 41 | 25 | -39.0% |
| `S`+50×2hex TELEM_SETTINGS_FULL | 201 | 55 | **-72.6%** |
| `Siivv` TELEM_SETTINGS_ONE reply | 5 | 7 | +40% |
| `s` TELEM_STATUS | 11 | 10 | -9.1% |
| `H` TELEM_CLIMATE | 5 | 7 | +40% |
| `M` TELEM_LUX | 5 | 6 | +20% |
| `w` TELEM_LINK | 5 | 7 | +40% |
| `A1` SET_AMBIENT_MODE | 2 | 6 | +200% |
| `@01` SET_TEST_MODE | 3 | 6 | +100% |
| `@Dvv` SET_TEST_DIFFUSER | 4 | 6 | +50% |
| `@Lvv` SET_TEST_LUX | 4 | 6 | +50% |
| `Ds` DIFFUSER_STATUS_QUERY (request) | 2 | 6 | +200% |
| `Dh` DIFFUSER_HISTORY_QUERY (request) | 2 | 5 | +150% |
| `Dr` DIFFUSER_MANUAL_REFILL | 2 | 5 | +150% |
| `Df` DIFFUSER_SHUTDOWN | 2 | 5 | +150% |
| `Dn` DIFFUSER_TURN_ON (single) | 16 | 13 | -18.75% |
| `Dn` DIFFUSER_TURN_ON (dual) | 22 | 16 | -27.3% |
| `Dp` DIFFUSER_PARFUM_START | 7 | 8 | +14.3% |
| `Ds` reply TELEM_DIFFUSER_STATUS (extended) | 24 | 16 | -33.3% |
| `Dh` reply TELEM_DIFFUSER_HISTORY (10 entries) | 44 | 26 | **-40.9%** |
| `p` TELEM_PARFUM_REMAINING | 5 | 7 | +40% |
| `#SSR` ACK reply | 4 | 6 | +50% |

### Where the new protocol is NOT smaller

Roughly **two-thirds of individual command/telemetry types get larger**, not smaller. Old's ASCII-hex costs 2 characters per byte of real data (expensive, but only matters once there's meaningful data), while new's fixed 5-byte overhead is a flat tax on every frame regardless of payload size:

- **Zero/near-zero-payload commands are hit hardest**: `X` LED enable toggle (1B→5B, +400%), `S` read-all request (1B→5B, +400%), `k` keepalive (1B→5B, +400%).
- **The highest-frequency path in the system, `TELEM_COLOR_SYNC`, is also larger** (+37.5% on a single-colour FILL) — old's 2-byte tag undercuts new's mandatory 5-byte envelope even though the compressed payload is byte-identical. This is the one place a size regression could cost real aggregate bandwidth, though steady-state analysis shows it's noise against ~250B worst-case packets.
- The ACK reply itself is 50% larger (4B→6B).

**New wins big only once a payload exceeds ~5-6 bytes of real data** (settings dump -72.6%, selection mask -79.4%, diffuser history -40.9%) — exactly the packets that matter for bandwidth. Below that crossover, the fixed envelope is a net byte loss, traded for CRC coverage and one uniform parser instead of three envelope conventions.

### Non-size benefits

Every new frame is CRC8-protected (old has zero error detection). Fields are typed and struct-packed instead of hand-parsed with `strtoul()`/`HexByte()` against ad hoc length checks scattered through ~30 one-letter `case` branches. The single `protocol_table.json` source of truth is code-generated into matching C++, Java, and JS — closing off the comment/code-drift bugs the old hand-maintained ASCII scheme was already accumulating.

---

## Part 2 — Ultra-detailed mechanics: LED colour changes, TV on/off, effects

**Headline finding: these three subsystems are unusually high-fidelity ports.** The pixel math, effect catalog, lux-compensation formulas, and even one specific production bugfix are byte-for-byte identical between old and new, including comments in several places. The real differences are architectural (scheduler substrate, transport framing), not behavioral.

### How an LED's colour actually changes

Both firmwares funnel every colour/brightness change through one function (old `.ino:2476`, new `Led.cpp:152`, both called from ~115 sites): `setPixel(p, r, g, b, brVal, s)`. Per call: hard-clamp brightness to the zone ceiling (`HB_BRIGHTNESS_MAX=100` / `LED_BRIGHTNESS_MAX=120`) as a backstop; scale `(r*brVal+1)>>8`; store the un-scaled hue in `CurrentColor[p]` (collapsed to black at brVal==0, deliberate — see change-tracking below); write scaled RGB to the physical strip via `H_writeStripPixel()`; mark the LED "changed" if the un-scaled colour moved; optionally call `Show()`.

`Show()` doesn't push to hardware — it just flags `NeedsUpdate = true`. The actual `stripFront/Back/HB.show()` calls happen in the periodic `Refresh()` task, rate-limited by `EE_OTHER_LED_FPS`/`LED_FPS_TABLE`. So an effect can call `setPixel()` dozens of times per tick without spamming the wire.

**Three colour buffers per LED, identical in both firmwares**: `CurrentColor`/`CurrentBrightness` (what's rendering now), `TargetColor` (an effect's scratch "steering toward" buffer), `StoredColor` (the persisted "home" colour). Stepping helpers `TG_Step`/`TG_BRIGHTNESS`/`TG_COLOR`/`TG_TEMPCOLOR` and their `_ToTargetColor`/`_ToCurrentColor`/`_ToStoredColor` convenience wrappers are line-for-line identical, even sharing doc comments. **Smoothing/fading is unchanged**: every animation advances by a fixed per-tick increment toward a target, one scheduler tick at a time.

`PixelOrder[]`/`HeartbeatOrder[]` Fisher-Yates shuffling is identical in both — used by several "reveal in random order" effects (TV-on 1 & 11, TV-off 1 & 2, motion-on 3).

**Lux-adaptive brightness already existed in old — not new-only.** `getLuxBrightness()`/`getLuxAdaptFactor()`/`getLuxAdaptDelay()`/`getLuxAdaptInc()` are verbatim-identical formulas in both (confirmed by direct read). A stored 0-120 brightness remaps to 3-120 then offsets by ambient lux level (1-4); every animation's per-tick delay shrinks and increment grows by the same lux factor, so animations play faster in a brighter room.

**An already-fixed production bug, carried forward unchanged**: `TG_BRIGHTNESS()`'s doc comment (present nearly word-for-word in both) describes a real incident — an uncapped lux-boosted brightness target above the hardware ceiling caused `TG_Step` to never report convergence, freezing the HB Quad-Point/Center-Bloom TV-on animations partway through. The fix (clamp the target inside `TG_BRIGHTNESS` itself) is present in both — not something the rewrite fixed, just faithfully ported.

**What actually changed**: the scheduler substrate (see Part 3) and, for app colour-sync specifically, old sends a raw self-tagged `'L','K'`-prefixed UDP datagram directly, while new wraps the identical FILL/SETN payload as the body of a generic `TELEM_COLOR_SYNC` opcode — a transport change, not a change to the compression algorithm.

### How the TV turns on/off

**There is no relay in either firmware.** `TV::Status()` reads `analogRead(TV_PIN)/TV_ADC_DIVIDER` — this detects the physical television's own power/backlight state via a voltage-divider tap, it does not switch TV power. Debounce (`TV_DEBOUNCE_TIME=70ms`, `TV_READ_STATUS_TIME=1000ms`) and thresholds are identical in both, including the test-mode override constants (`TV_TEST_PIN_ON=0`, `TV_TEST_PIN_OFF=30`).

`On()`/`Off()` prepare colours and hand off to an animation task — same in both:
1. `LogPush()` into a 30-entry ring buffer (both firmwares — see Part 3's gap on this never being exposed).
2. Log the transition. **This is the one place logging visibly changed**: old uses `PRNT::_print()` (Serial-only, always compiled). New uses `APP::termMsgLog(APP_LOG_INF,...)` — the structured app-log envelope, so this event is now visible in the app/Telnet console, not just a serial monitor.
3. Reshuffle `PixelOrder[]` (both); `Off()` additionally reshuffles `HeartbeatOrder[]` (both).
4. `On()` computes starting colours per `EE_TV_RANDOM_COLOR_START` (0=keep stored, 1=fresh random-per-LED via a biased HSV-wheel draw, 2=a harmonious random pair via complementary/split-complementary/triadic/tetradic hue offsets), and calls `DIF::AutoOn(EE_DIF_MODE_TV,...)`.
5. Sets `TV::State.Transitioning = true` (cleared only once both the TV sub-effect and HB helper report done) — this flag exists specifically because "any LED still differs from target" was tried first and was a real bug (HB's default fade-on only steps brightness, never colour, so that comparison never converged).

**The effect catalog is identical in count, name, and order**: `TV_ON_HANDLERS[]` 12 entries, `HB_ON_HANDLERS[]` 4, `TV_OFF_HANDLERS[]` 8, in both firmwares (old `_DEF.h:1227-1261`, new `Tv.cpp:1608-1642`). Effects 4/5 and 6/7 are literal aliases (same handler, EE-parameter-differentiated) in both. Since it's the same catalog, visual behaviour is unchanged — e.g. effect 10 (LiquidFill) fills LAMP→BED→UCOM→COM→TV-bottom→TV-sides-row-by-row→TV-top like liquid rising floor to ceiling; effect 9 (QuadPointHB) sweeps the TV ring center-to-edges while HB does a quad-anchor expansion in parallel.

**What changed**: purely scheduler mechanics (global `TASK.Phase` → per-task `Scratch`) and the log-transport upgrade above.

### How effects work now

**The scheduler itself is the one substantial architectural change.** Old depends on the external `TaskJockeyMod` library (linked-list storage, `taskId_t`) with per-task animation state (`Phase/ParamA/ParamB`) kept in **one shared global struct** used by every running task — a real risk when a TV sub-effect and its HB helper run inline on the same tick. New replaces this with an in-tree `SCHED` namespace (`MAX_TASKS=32`) where every task gets its own private `Scratch` slot addressed by `TaskId`. Per the header's own comment, this specifically targets a documented history of production bugs: "stuck-lit motion, brightness climbing back after a test, LEDs going silently black." Callback signature kept identical to minimize each ported effect's diff.

**Motion-on effects: 6 in both, same order, same names** (`Default`, `1_FromMiddle`, `2_LineMoving`, `3_Random`, `4_Cascade`, `5_TheCollision`). Visually (verified line-for-line):
- **0 Default**: BED(+COM unless bed-only)+HB all bloom brightness simultaneously from each zone's center outward.
- **1 FromMiddle**: same bloom, staged one pixel-pair per tick — visibly "unzips" outward.
- **2 LineMoving**: a scan point sweeps left-to-right at 15%, then right-to-left at 100%, then a final uniform bloom to 100%.
- **3 Random**: every LED lights individually in shuffled order — a sparkle-fill, not a directional sweep.
- **4 Cascade**: HB fills first at double speed; BED(+COM) only starts once HB is fully lit.
- **5 TheCollision**: leftmost/rightmost pixels of each zone step inward together until they meet at center, then the zone blooms to full.

**Divide-brightness falloff and random-colour mode**: identical formulas in both (`reduction = baseBr*(distSteps*15)/100`; `getRandomColor()`'s hash-then-rejection-sample-by-hue-distance biasing).

**The collision tick-safety-cap is a real, pre-existing production bug — already fixed in old, faithfully ported, not something the rewrite introduced.** Effect 5's bloom phase could get one pixel (reproducibly, an HB pixel) stuck never converging, stalling the task in an infinite per-tick colour-sync resend — confirmed live to starve the command socket and leak ~40-50B/s of RAM until crash. The fix: a tick counter (`MOTION_COLLISION_BLOOM_MAX_TICKS=150`, identical constant in both) that force-snaps any non-converged pixel straight to target once exceeded. Present in both firmwares verbatim.

**Net summary**: no effects were added or dropped anywhere in TV-on, TV-off, HB-on-helpers, or motion-on. Every table's count, order, and per-effect behaviour matches exactly. The only thing that materially changed across all three effect families is the scheduler substrate underneath them.

---

## Part 3 — Full feature inventory: what's lost, what's new, what changed

### 3.1 Missing or reduced vs. old

**Debug/diagnostics (`K` command family) — the biggest reduction.** Old exposed 23 debug targets (`enum __debug`), reachable as `K<hex-index>`. New's `DIAG_HEALTH` has only 6 real categories (`HEALTH, NETWORK, LED, MOTION, TV, TASK`). Mapping old→new: **9 of 23 are fully gone** with no trace anywhere (`_debug_led_selected/_order/_color/_tempcolor`, `_debug_app`, `_debug_bme280` — no climate diag category exists at all, `_debug_ambientmode`, `_debug_arduino`, `_debug_heartbeat`, `_debug_testmode`), and **~10 more are reduced** to one or two fields folded into a coarser category (e.g. old's full ambilight state dump → new's bare on/off flag in `diagLed()`; old's full lux/motion dump → new's bare lux number in `diagMotion()`). Only `_debug_task` is genuinely 1:1. The old `K` command itself has no wire equivalent at all — unrecognized opcodes fall to `UNSUPPORTED`.

**Profiler/monitor macros — confirmed fully gone, no successor** (until this session's `Profile.h`/`.cpp`, see Part 4): `ENABLE_EXECUTIONTIME` (per-loop-phase `micros()` timing) and `ENABLE_LOG_RAM_MONITOR` (continuous free-RAM leak watch — added specifically to catch a real Dual-Color-command leak) both have zero hits anywhere in the new source. `ENABLE_LOG_ANIME_INFO` (dedicated per-effect-frame animation trace, ~30 old call sites) has no equivalent module or tier in the new 15-module debug-flag system.

**`Eeprom.cpp::DumpBackup()` — confirmed still dead code.** Fully implemented (flash-level dump of settings/LED/ambient/UDPRAW/motion/MQTT-cred), declared in `Eeprom.h`, but no call site anywhere — unreachable from any opcode, Telnet command, or Serial path. Corresponds to old's `_debug_eeprom_backup` (reachable via `K22`).

**TV/Motion/Diffuser event ring-logs — confirmed collected, never exposed.** All three ring buffers (`TV::State.LOG[30]`, `MOTION::State.LOG[5]`, `DIF::State.LOG[15]`) are ported and actively populated on every relevant event, in both firmwares. Old could dump them via `_debug_tv`/`_debug_motion`/`_debug_dif`. In new, nothing reads them back out — real historical data is collected in RAM on every TV/motion/diffuser-trigger event and then permanently discarded.

**`DIFFUSER_TURN_ON` payload/handler mismatch — confirmed, more specific than previously known.** The wire payload advertises `mode+dual_flag+r1,g1,b1[,r2,g2,b2]+brightness+effect+speed_ms`, but the handler (`AppLink.cpp:956-966`) only ever reads `payload[0]` (mode) and `payload[1]` (effect) — the dual-flag, both RGB triples, brightness, and speed fields are silently discarded; `DIF::TurnOn()` derives colour/brightness itself from live LED-strip state instead. Any app UI letting a user pick a custom diffuser colour/brightness/speed independent of the TV strip has no way to make that reach the board.

**`DIAG_PARFUM_TRACE` (0x05, Link A)** — declared in the protocol table but no trace found anywhere in the SmartTV source; may be fully Diffuser-side (out of this audit's scope) — flagged as unverified, not asserted missing.

**Settings table — verified NOT reduced.** All 45 named settings ids (0-44, 45-49 reserved) are byte-for-byte identical between old and new, confirmed by direct comparison.

### 3.2 New in the rewrite, did not exist in old

- **Runtime per-module debug-flag system** (`DebugConfig.h`, `SET_DEBUG_FLAGS`/`DEBUG_FLAGS_QUERY`/`TELEM_DEBUG_FLAGS`) — old's `ENABLE_LOG_*` flags were compile-time-only, needing a reflash to change anything. New makes 15 modules' normal/verbose tiers independently toggleable at runtime with zero reflash.
- **CRC8 frame integrity** — old had none, on any envelope.
- **EEPROM schema version + CRC16 gate** — old had no checksum on any persisted structure at all.
- **MQTT reconnect backoff** — old used one fixed retry interval regardless of failure count; new scales the interval up after `MQTT_BACKOFF_STREAK` consecutive failures.
- **`DIFFUSER_HISTORY_REMOVE`** — genuinely new per-entry refill-history deletion capability, no old equivalent found anywhere.
- **SmartTV Telnet console** — confirmed net-new; old's entire `.ino` has exactly one hit for "Telnet," an unrelated comment.
- **Serial/Telnet liveness ping-pong** (this session) — replaces a bare `(bool)Serial`/`connected()` check (both live-tested false-positive-prone this session) with a real round-trip.
- **`DIAG_HEALTH`'s 6 real categories vs. old's cosmetic 22-item grid** — simultaneously a capability reduction (§3.1) and a design improvement: each of the 6 prints genuinely distinct fields, whereas old's 22-button grid all collapsed to the same block.
- **Debug-flags auto-off watchdog** (this session) — a hard 10-minute ceiling plus a "no live consumer" check; nothing like this exists in old since its flags were compile-time and couldn't be "left on."
- **Loop-phase execution-time profiler** (this session, see Part 4) — the runtime, on-demand equivalent of old's dormant `ENABLE_EXECUTIONTIME`.
- **ACK result codes actually emitted** — `CLAMPED`/`LOCKED` are defined in both, but old never actually sets them (silent `constrain()`); new's protocol doc explicitly rules these live in v1.
- **`VERSION_MISMATCH` handshake** — old's protocol version field had no live wire carrier at all; new's `HELLO` actually negotiates and fails safely on mismatch.

### 3.3 Present in both, meaningfully different

**Scheduler**: `TaskJockeyMod` (linked-list, 64-bit microsecond timers, `pauseTask`/`resumeTask`, finite iteration counts) → `SCHED` (fixed 32-slot array, 32-bit millis() with wraparound-safe comparison, no pause/resume, no finite-iteration primitive). Materiality check: a repo-wide grep of old found **zero real call sites** using pause/resume or a non-default iteration count — the *library* supported them, the *firmware* never exercised them. The 32-task ceiling (vs. old's effectively-unbounded linked list) is the one difference with real headroom risk, though old's own baseline concurrent-task count was already ~10 and new runs comfortably under 32 in practice.

**MQTT topic/credential scheme**: old uses a single self-tagged duplex topic with self-echo filtering; new uses two one-way topics (`c2d`/`d2c`), removing the self-echo problem structurally instead of by convention. Credentials are stored as raw bytes in EEPROM identically in both; wire encoding changed from base64 (old) to raw bytes (new, since v1 frames aren't ASCII-constrained) — a deliberate, documented redesign requiring broker ACL reconfiguration.

**WiFi/NTP reconnect** — essentially unchanged: both use the same bounded-blocking `WaitWithYield()` pattern, the same timeout constants, the same `ConnectTime[_YY]==0` sentinel. This was a known "make it non-blocking" recommendation that was explicitly *not* taken in the rewrite.

**Debug output channel** — old writes to Serial only (plus explicit per-command ACK lines). New writes to Serial (liveness-gated) **and** Telnet **and** a structured UDP/MQTT `LOG` opcode frame, simultaneously, replacing what could be a per-line-blocking raw UDP dump for a multi-line debug output.

### 3.4 Confidence-rated summary

| Area | Status | Confidence |
|---|---|---|
| Net (WiFi/NTP) | Fully equivalent | High — directly compared |
| LED | Fully equivalent | Medium-High — pixel/effect math verified, not every effect line-diffed |
| TV | Fully equivalent + ring-log gap | Medium-High |
| Motion | Fully equivalent + ring-log gap | Medium-High |
| HB | Presumed equivalent | Low-Medium — not independently re-derived |
| EEPROM | Improved (CRC16) + 1 dead-code gap | High |
| UDPRAW | Presumed equivalent | Low — see Part 4 for a real *runtime* throughput finding, unrelated to code parity |
| BME | Reduced (diag only) | Medium |
| Lisens/lux | Reduced (diag only) | Medium |
| Diffuser link | Changed (payload mismatch) + ring-log gap | High |
| MQTT | Improved (backoff) + redesigned (topics) | High |
| MQTT creds | Same storage, redesigned wire encoding | High |
| Telnet | New-only | High |
| Debug/logging | Reduced (categories) + Improved (runtime control, channels) | High |
| Scheduler | Changed (capacity/API), semantics preserved | High |

*Diffuser-side implementation of relayed opcodes (e.g. whether `DIAG_PARFUM_TRACE` or the ignored `DIFFUSER_TURN_ON` fields are consumed on that node) was not checked — out of this audit's SmartTV-only scope.*

---

## Part 4 — Live-measured finding: the real UDPRAW throughput bottleneck

Earlier this session, real ~30fps UDPRAW streams sent directly at the board were measured processing at only **9-12 fps** on the new firmware — and, live-tested for comparison, the **same collapse on the untouched old firmware** (self-reported `FPS [2.1]` under an identical synthetic stream). This ruled out the rewrite itself as the cause.

Gating `DIF::Loop()`/`MQTT::Loop()` behind `!UDPRAW::State.Status` (matching `TELNET::Loop()`'s existing gate) was tried and measured to give **no improvement** — reverted.

A new loop-phase execution-time profiler (`Profile.h`/`.cpp`, added this session) then measured a full 60-second window during real UDPRAW streaming and found the actual cause:

| Phase | Calls | Avg | Max (single call) | Total over 60s |
|---|---|---|---|---|
| `MQTT::Loop` | 3726 | 10.1ms | 30.7ms | **37.6s (62.7% of the window)** |
| `APP::Loop` | 3726 | 4.2ms | **10.3 seconds** | 15.7s (26%) |
| `UDPRAW::Loop` | **5** | 125.6ms | 202ms | 0.6s |
| everything else | 3722-3727 | 4-134µs | 7-78ms | well under 1s each |

`MQTT::Loop()` and `APP::Loop()` together consumed **~89% of the entire 60-second window**, leaving `UDPRAW::Loop()` — the function that actually drains the ambilight UDP socket — scheduled only 5 times in 60 seconds. WiFi RSSI was `-78dBm` (weak) during this test, a plausible contributor: PubSubClient's own `MQTT_Cli.loop()` does blocking TLS socket reads under `MQTT_Cli.setSocketTimeout(4)` (4s), and a marginal signal would make those reads (and any in-flight reconnect attempts) take disproportionately long.

**This is a strong, measured lead on the real root cause** — not a code-parity issue between old and new (both firmwares show the same ceiling), and not fixable by the loop-gating approach already tried. Next step, not yet acted on: investigate whether MQTT's blocking connect/read calls can be bounded more tightly, whether the reconnect backoff needs to be more aggressive under weak signal, or whether physical WiFi placement/signal strength is the dominant factor.
