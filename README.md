# FuZzAPP

An Android app + Arduino firmware ecosystem for a WiFi-connected LED
lighting rig (TV backlight, com/uCom, bed/lamp strips, and a 178-LED
"heartbeat" strip) with a companion scent diffuser — driven automatically
by the TV turning on/off, motion, ambient light level, or manually from
the phone. The app and the boards talk over a local binary UDP protocol
on the home network, with an MQTT (HiveMQ Cloud) link as an automatic
fallback when the phone is off the LAN.

This repository is the full source: the Android app, both Arduino
firmwares, the shared wire protocol (and its code generator), and the
desktop tooling used to build/flash/debug/test all of it.

## Download

Prebuilt APKs are published on this repo's
**[Releases](https://github.com/FuzzBC/fuzzapp/releases)** page (tagged
`V<version>`, e.g. `V8.007`). Installing requires enabling "install from
unknown sources" for your browser/file manager, since this isn't
distributed through the Play Store — the app has its own in-app update
checker (`UpdateChecker`), so once installed it'll notify you here again
for future releases. Google Play Protect may flag the APK as unverified
(the release build isn't Play-Store-signed — see `CHANGELOG.md`).

## Features

- **TV-linked lighting** — 12 selectable TV-on effects and 8 TV-off
  effects across every zone (TV ring, com, uCom, bed, lamp), each paired
  with one of 4 dedicated heartbeat-strip helpers (plain fade, center-out
  bloom, linear sweep, quad-anchor expansion) that run alongside the main
  effect.
- **Motion detection** — PIR-debounced COM/BED sensors drive 6 selectable
  motion-on lighting sequences, a shared off-fade, live colour-renewal
  while a zone stays lit (random-colour mode re-picks on an interval),
  and a lux-adaptation nudge that re-targets brightness mid-cycle if
  ambient light changes.
- **178-LED heartbeat strip** — 14 selectable idle animations (chase,
  pulse, sparkle, comet, aurora, …), single or dual-colour (physically
  asymmetric split — the strip's real center isn't the midpoint), and
  live colour reporting back to the app over two synthetic wire slots
  (its real left/right end pixels).
- **Ambient light adaptation** — brightness and animation speed both
  scale with the current lux level, so effects run brighter/faster in a
  lit room and dimmer/slower in the dark, board-wide.
- **Diffuser integration** — auto-on from any of the above sources
  (TV/motion/manual), refill/usage history tracking, a timed "parfum"
  dispense mode, and live status (mode, water level, remaining time)
  relayed through the SmartTV board.
- **Runtime diagnostics, no reflash needed** — a per-module debug
  flags panel (15 modules, off/normal/verbose), a live Telnet console for
  both boards (shown side-by-side in-app), a 6-category health/diagnostic
  dump, and simulated test modes (force TV on/off, motion, lux level,
  diffuser state, fault flags) for bench-testing without physical
  triggers.
- **Dual transport with automatic fallback** — local UDP is preferred
  whenever reachable; the app and SmartTV board transparently fall back
  to MQTT (HiveMQ Cloud) when off the home LAN, with a full state resync
  on every transport switch.
- **Home-screen widgets** — live temperature/humidity/diffuser status,
  background-refreshed independently of the main app.

See `CHANGELOG.md` for the detailed, version-by-version history.

## Repository layout

### Android app (`app/`)

The controller app (package `com.fuzz.colors`). Talks to the SmartTV board
over UDP (falling back to MQTT), drives LED color/effects, shows live
temperature/humidity/diffuser status, exposes home-screen widgets, and has
an in-app updater that checks GitHub Releases.

Key classes (`app/src/main/java/com/fuzz/colors/`):

| Class | Responsibility |
|---|---|
| `MainActivity` | Orchestrates every other subsystem; owns the Android lifecycle, global UI helpers, and the Debug dialog. |
| `DataSend` / `DataReceive` | Outgoing/incoming binary protocol frames — the wire protocol to the SmartTV board (see [Communication protocol](#communication-protocol)). |
| `MqttTransport` | Cloud fallback transport over HiveMQ Cloud (TLS) — mirrors the UDP link when the phone isn't on the same network as the board. |
| `LEDManager` | LED state and the color/effect UI, including the dual-colour context. |
| `HBEffectSimulator` / `HeartbeatPatternView` | Locally re-plays the firmware's 178-pixel heartbeat effects on an 18-segment preview view, since the wire protocol can't stream that much live animation to the phone. |
| `SettingsManager` | All persisted settings (EEPROM-backed on the board side) and their UI. |
| `StatusManager` | System status: TV/motion/climate sensors, connection health. |
| `FuzzWidgetProvider` / `FuzzWidgetStackProvider` / `WidgetUpdateWorker` / `WidgetStatusFetcher` / `WidgetScheduling` | Home-screen widgets and their background refresh. |
| `TelnetConsole` / `ConsoleAdapter` | The in-app Term console (telnet client to both boards, chip-based log rendering). |
| `UpdateChecker` / `UpdateInstaller` / `UpdatePopup` | Checks this repo's [GitHub Releases](https://github.com/FuzzBC/fuzzapp/releases) for a newer build and installs it. |
| `ColorWheelPopup`, `RgbChannelPopup`, `ThemePopup`, `TestModePopup`, `DiffuserUsagePopup`, `BackgroundPopup`, `ButtonGuidePopup` | Feature-specific popups. |

Two vendored/forked libraries live alongside it as their own Gradle modules
(`settings.gradle`): `library/` (a color-picker widget, based on
[QuadFlask/ColorPicker](https://github.com/QuadFlask/ColorPicker)) and
`avloadingindicator/` (loading-spinner widgets, based on
[czy1121/AVLoadingIndicatorView](https://github.com/czy1121/AVLoadingIndicatorView)).

### Arduino firmware (`_rmk_ArduinoSide/`)

**`_rmk_SmartTV_R4/`** — the main controller, an **Arduino UNO R4 WiFi**.
A module-split rebuild (`src/*.cpp`/`.h`, one module per subsystem — `Tv`,
`Motion`, `Hb`, `Led`, `Lisens` (light sensor), `AppLink`, `DifLink`, `Net`,
`Mqtt`, `MqttCred`, `Telnet`, `Debug`/`DebugConfig`, `Eeprom`, `Udpraw`,
`Bme`, `TvNotify` (text banners on the TV), `Scheduler`, `Profile`); `_rmk_SmartTV_R4.ino` just wires each
module's `Setup()`/`Loop()` together. Owns every LED zone (TV backlight,
com/uCom, bed, lamp, 178-LED heartbeat), reads the TV-on sensor / motion
sensors / light sensor / BME280 climate sensor, drives the diffuser over a
local UDP link, keeps NTP time, and speaks the binary UDP+MQTT protocol to
the phone app.

**`_rmk_Diffuser/`** — the diffuser bridge, a **WeMos D1 Mini (ESP8266)**.
Also a module-split rebuild (`src/Strip`, `ModeButton`, `Buzzer`, `Usage`,
`Parfum`, `Diag`, `Wifi`, `ProtoLink`, `Telnet`, `Test`, `Log`). The
diffuser itself is an unmodified standalone appliance with no electrical
interface; this board reads its buzzer confirmation tones on an analog pin
and drives its MODE button by simulating a physical button press, turning
it into a WiFi-controllable device. Also drives a WS2812 LED ring around
the diffuser. `_rmk_Diffuser_DEF.h` holds compile-time constants/macros.

**`_rmk_Shared/`** — code shared by both boards (and generated for the app
and desktop tooling too):
- **`01_PROTOCOL.md`** — the full wire protocol spec (see
  [Communication protocol](#communication-protocol) below for a summary).
- **`protocol_table.json`** — the single source of truth for every opcode
  and payload layout.
- **`tools/gen_protocol.py`** — generates `protocol_opcodes.h`/`.cpp` (this
  folder), `app/src/main/java/com/fuzz/colors/protocol/ProtocolOpcodes.java`,
  and `_rmk_LEDsTools_HTA/.res/protocol_opcodes.js` from that one table —
  never hand-edit any of the three generated files.
- **`Frame.cpp`/`.h`** — the shared binary frame builder/parser (MAGIC/
  FLAGS/SEQ/OPCODE/payload/CRC8) both firmwares link against.
- **`WiFiCredentials.h`** *(gitignored — you create this)* — the WiFi
  SSID/password and the diffuser's OTA password, shared by both sketches
  and by the FlashConsole tool below. See [Credentials setup](#credentials-setup).

### Desktop tooling (`_rmk_ArduinoSide/_rmk_Compiler/`, `_rmk_ArduinoSide/_rmk_LEDsTools_HTA/`)

**`FuZzAPP_FlashConsole.pyw`** (in `_rmk_Compiler/`) — a Tkinter GUI that
wraps `arduino-cli` to compile and flash both boards without touching a
command line: pick a device (SmartTV over serial, Diffuser over WiFi/OTA),
Compile, Flash, watch a live docked Serial/Telnet console with
auto-reconnect, and toggle per-module debug flags from the same window.
Helper modules live in `.res/`: `compiler.py` (arduino-cli process wrapper
— compile, serial upload, OTA upload via `espota.py`), `network.py`
(serial + telnet connection handling).

**`_rmk_LEDsTools_HTA/`** (renamed from the earlier `TestMode_HTA`) — a
Windows HTA console (`LEDsTools.hta`, JScript/Trident UI) plus a
standalone Python companion (`.res/ledstools_console.py`) for poking
either board directly over the real binary protocol without the phone
app — send any opcode by name, watch live telemetry/log frames, script a
sequence of commands, or run an interactive REPL:

```bash
python ledstools_console.py --ip 192.168.1.202
python ledstools_console.py --ip 192.168.1.202 -c "LED_SET_COLOR 255 120 0" -c "LED_SET_BRIGHTNESS 40"
```

The HTA decodes/encodes through the *generated* `protocol_opcodes.js`
codec (never a hand-rolled parallel one); the Python console reads
`protocol_table.json` directly at runtime instead of going through a
generated file, so both stay in lockstep with the same one source of
truth without ever drifting from it. `.res/` also has
`udp_send.ps1`/`tcp_send.ps1` (raw single-packet PowerShell senders the
HTA's JScript shells out to, since mshta has no socket API of its own)
and an HTTP relay `ledstools_console.py` can run (`--serve`) for the
HTA's own UI to talk to.

### Release tooling (repo root)

- **`publish_release.ps1`** — after a release APK is built, publishes it as
  a [GitHub Release](https://github.com/FuzzBC/fuzzapp/releases) on this
  repo (tag `V<versionMajor>.<versionCode>`), pulling the release notes
  straight out of `CHANGELOG.md`. Needs `github_release.properties` (see
  `github_release.properties.example`) with a GitHub token scoped to this
  repo.
- **`version.properties`** — the single source of truth for `versionMajor`
  / `versionCode`; `app/build.gradle` reads it, and `bumpVersionForNextBuild`
  increments `versionCode` after a successful release build.
- **`CHANGELOG.md`** — the app's user-facing "What's new" text (see
  `AGENTS.md` for the convention); bundled into the APK at build time and
  shown in-app when the version label is tapped.
- **`DeleteBuild.bat`** — recursively deletes stray `build/` folders and
  `desktop.ini` files (a recurring artifact of this project living in a
  cloud-synced folder on Windows) from the whole tree.
- **`AGENTS.md`** — conventions for AI assistants (and humans) working on
  this repo: changelog discipline, versioning rules, and — most importantly
  for a public repo — the credentials rule described below.
- **`PROJECT_CHECKLIST.md`** — tracks the codebase-wide documentation pass
  (file headers, Doxygen/Javadoc/JSDoc/docstring function headers, and
  trailing line comments) across every sub-project.

## Credentials setup

**No WiFi password or OTA password is committed to this repository.** Both
Arduino sketches and the FlashConsole tool read them from one local,
gitignored file:

```bash
cp _rmk_ArduinoSide/_rmk_Shared/WiFiCredentials.h.example _rmk_ArduinoSide/_rmk_Shared/WiFiCredentials.h
```

Then edit `_rmk_ArduinoSide/_rmk_Shared/WiFiCredentials.h` and fill in your
real network name/password, a password for the diffuser's OTA updates,
and the MQTT device id both ends use for the cloud fallback:

```c
#define WIFI_SSID_VALUE       "YourNetworkName"
#define WIFI_PASS_VALUE       "YourNetworkPassword"
#define OTA_PASSWORD_VALUE    "YourOtaPassword"
#define MQTT_DEVICE_ID_VALUE  "YourDeviceId"
```

`MQTT_DEVICE_ID_VALUE` must match `MqttTransport.DEFAULT_DEVICE_ID` on the
app side exactly (any short alnum string, ≤16 chars) — it's the fixed MQTT
topic id (`fuzz/<this>/...`) both ends use for the cloud fallback.

`WiFiCredentials.h` is listed in `.gitignore` and will never be picked up by
`git add`/`git status` as a change to commit. The same pattern is used for
`_rmk_ArduinoSide/_rmk_Compiler/flashconsole_config.json` (per-machine
device config — COM port, board IP, etc.; see
`flashconsole_config.json.example`) and for `github_release.properties`
(the GitHub publish token; see `github_release.properties.example`).

## Building

### Android app

Open the repo root in Android Studio (Gradle modules: `app`, `library`,
`avloadingindicator` — see `settings.gradle`) and run/build the `app`
module normally. `minSdk 21`, `targetSdk`/`compileSdk 34`.

### Arduino firmware

1. Install [Arduino CLI](https://arduino.github.io/arduino-cli/) and the
   board cores: `arduino:renesas_uno` (UNO R4 WiFi) and `esp8266` (D1 Mini).
2. Set up `_rmk_ArduinoSide/_rmk_Shared/WiFiCredentials.h` as above.
3. Run `_rmk_ArduinoSide/_rmk_Compiler/FuZzAPP_FlashConsole.pyw` (`pythonw
   FuZzAPP_FlashConsole.pyw`), pick a device, and use Compile/Flash. SmartTV
   flashes over USB serial; the Diffuser flashes over WiFi (OTA), so it must
   already be running firmware that has WiFi/OTA available.
4. If you change `_rmk_ArduinoSide/_rmk_Shared/protocol_table.json`, run
   `python tools/gen_protocol.py` from that folder afterwards to regenerate
   the C++/Java/JS codecs — the three generated files are never hand-edited.

Compiling/flashing from a plain `arduino-cli` invocation instead of the
FlashConsole GUI works too, but needs two things the GUI already handles
for you: pass `--export-binaries` (or an explicit `--build-path`) on every
`compile` so `upload --input-dir` actually picks up your latest build
(plain `compile` alone doesn't refresh that folder), and register
`_rmk_Shared` as an ad-hoc library search path (`--library
<path-to>/_rmk_Shared`) so `#include <protocol_opcodes.h>` resolves.

## Communication protocol

Full spec: `_rmk_ArduinoSide/_rmk_Shared/01_PROTOCOL.md`. Short version:

- **One binary frame format on every link** — App ⇄ SmartTV (Link B, UDP
  `APP_UDP_PORT` primary / MQTT fallback) and SmartTV ⇄ Diffuser (Link A,
  UDP `:8439`) both speak the same 5-byte-overhead frame:
  `MAGIC(0xF2) FLAGS SEQ OPCODE PAYLOAD(0-247B) CRC8`. A bad CRC or garbage
  magic byte is silently dropped — no NACK.
- **One flat opcode table** (currently 55 opcodes, `protocol_table.json`)
  covering system/handshake, LED colour, settings, status telemetry,
  ambient/test-mode, MQTT credential provisioning, and diffuser control —
  replacing the earlier ASCII one-letter-command scheme with its `#SS`
  ACK envelope entirely (no dual old/new support; this is a hard cut).
- **Three-tier ACK/retry** (FAST 300ms×2 / RELAY 3000ms×1 / SLOW 9000ms×0,
  per-opcode via the table's `ack` column) plus an 8-entry duplicate-seq
  ring so a retried command is never re-executed, only re-acknowledged.
- **Telemetry is dirty-gated and unsolicited** — each `TELEM_*` group only
  resends when its underlying state actually changed, except on a fresh
  `HELLO` (full resync). `TELEM_COLOR_SYNC` keeps the same run-length
  FILL/SETN record scheme used for LED colour pushes, capped at one push
  per LED-FPS period.
- **Transparent UDP↔MQTT fallback** on Link B only: two one-way MQTT
  topics per device id, identical frame bytes on either transport (no
  base64 re-encoding), and a full settings/colour resync on every
  transport switch.
- **Generated, not hand-mirrored codecs** — `tools/gen_protocol.py` turns
  `protocol_table.json` into the C++ (`protocol_opcodes.h`/`.cpp`), Java
  (`ProtocolOpcodes.java`), and JS (`_rmk_LEDsTools_HTA/.res/protocol_opcodes.js`)
  codecs. The `_rmk_LEDsTools_HTA` test console (both its HTA UI and the
  standalone `ledstools_console.py`) exercises the real generated codec
  directly, so poking hardware with it is also a live correctness check.
- **Console access** — both boards expose a Telnet console (port 23,
  runtime-toggleable, `SET_TELNET_ENABLE`/`SET_TELNET_VERBOSITY`) and a
  USB-serial console with the same command set, used by the FlashConsole
  tool's docked console and by `_rmk_LEDsTools_HTA`.

## License

No license file is currently included — all rights reserved by default.
Add a `LICENSE` file if you want to define terms for reuse.
