#!/usr/bin/env python3
"""ledstools_console.py - Persistent, fast UDP console for the SmartTV R4 (rmk).

Why this exists: the throwaway one-off test scripts used during development
(see this repo's chat history) each paid the same costs on every run - a
~10s serial liveness handshake, one recv() per send racing separate ACK vs
LOG datagrams, and a seq counter that reset to 1 and collided with the
firmware's 3s duplicate-seq window on quick re-runs. This tool pays those
costs once (if ever) instead of per invocation:

  - UDP only, no serial. The firmware's liveness ping/pong (0x05/0x06,
    Debug.cpp/Telnet.cpp) only gates Serial and Telnet - UDP has no
    handshake at all, so this connects and can send immediately.
  - One connection, kept open for the life of the process. A background
    thread continuously drains the socket (not one recv() per send) and
    prints every frame - ACK, LOG, or other telemetry - the instant it
    arrives, decoupled from whatever was sent.
  - One monotonic sequence counter for the whole session (seeded from the
    clock once), so rapid-fire commands never collide with the firmware's
    per-peer duplicate-seq dedup window.
  - Commands are read from _rmk_Shared/protocol_table.json - the same
    single source of truth the C++/Java/JS protocol code is generated
    from - so this never drifts from the wire format.

Usage:
    python ledstools_console.py                      # interactive REPL
    python ledstools_console.py --ip 192.168.1.202
    python ledstools_console.py -c "color 255 120 0" -c "brightness 40"
    python ledstools_console.py --script commands.txt # run a file, then REPL
    python ledstools_console.py --script commands.txt --exit-after

commands.txt / -c / REPL lines are all the same syntax:
    <opcode_name> [field1] [field2] ...
    select all | select tv | select none      (LED_SET_SELECTION presets)
    help                                      (list opcodes)
    help <opcode_name>                        (show that opcode's fields)
    raw <hex>                                 (send an already-built frame)
    quit / exit

Connecting sends HELLO, which makes the firmware's ActiveProtocol=UDP -
telemetry/LOG output that was going to Serial/Telnet/the app redirects
here until something else sends its own HELLO. That's normal protocol
behaviour (AppLink.cpp only ever streams telemetry to one active
transport), not a bug in this tool.
"""

import argparse
import codecs
import json
import os
import re
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import serial.tools.list_ports

from compiler import ArduinoCompiler
from network import SerialConnection

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
# This script lives in LEDsTools.hta's .res folder (net.js launches it from
# there - see tryLaunchRelay()), so _rmk_Shared is two levels up, not one.
PROTOCOL_JSON_PATH = os.path.join(SCRIPT_DIR, "..", "..", "_rmk_Shared", "protocol_table.json")

# CompileJob's status dump (see CompileJob._write_status_file()) - polled
# from ui.js via FileSystemObject, not HTTP. Confirmed live, repeatedly: an
# XMLHTTP request made from inside a window.setInterval/setTimeout callback
# never completes in this specific mshta/JScript hosting (the exact same
# request made directly from a button's click handler works every time),
# while FileSystemObject calls from inside setInterval already had a proven
# track record in this codebase (the old pre-relay udp_send.ps1/
# tcp_send.ps1 path polled a result file from a timer this same way, for as
# long as this tool existed, with no reported issue).
#
# Deliberately NOT under SCRIPT_DIR (the project's own .res folder) even
# though that would be simpler to reason about - this machine runs Resilio
# Sync/Syncthing/Google Drive, all watching folders under this project tree
# (confirmed live earlier this session: one of them silently restored files
# after they'd been deleted). Rewriting a file every ~300ms while a sync
# client is actively watching/hashing/locking it is a very plausible way to
# get real, whole-app blocking - not a timer quirk, an actual file lock
# contention. This is transient, session-local runtime state with no
# reason to be inside a synced project tree in the first place, so it just
# lives in %TEMP% instead, matching net.js's own opStatusFromFile().
COMPILER_STATUS_PATH = os.path.join(tempfile.gettempdir(), "ledstools_compiler_status.txt")

# MonitorManager's own status dump (live Serial/Telnet console monitor
# connect state + buffered lines) - same %TEMP%/FileSystemObject-polling
# reasoning as COMPILER_STATUS_PATH just above, see that constant's comment.
MONITOR_STATUS_PATH = os.path.join(tempfile.gettempdir(), "ledstools_monitor_status.txt")

# Reconnect budgets/delays for MonitorManager.resume_after_flash() - copied
# from _rmk_Compiler/FuZzAPP_FlashConsole.pyw's own
# _reconnect_serial_with_retry()/_reconnect_telnet_with_retry() constants:
# serial only needs to wait out Windows releasing the COM port handle
# esptool/arduino-cli just closed (fast, local), while telnet needs to wait
# out the Diffuser's full WiFi-rejoin-after-reboot (slow, observed anywhere
# from ~5s to 90s+ on the same device/network in that tool's own testing) -
# hence the very different budgets, and telnet's extra up-front cooldown
# before the first attempt (a reconnect that lands right as the device acks
# the OTA write, before it's actually finished rebooting, can succeed for a
# few ms and then get reset).
_SERIAL_RECONNECT_BUDGET_S = 5
_SERIAL_RECONNECT_DELAY_S = 0.25
_TELNET_RECONNECT_BUDGET_S = 120
_TELNET_RECONNECT_DELAY_S = 3.0
_TELNET_RECONNECT_INITIAL_DELAY_S = 5.0

# Server-side half of a debug trail - net.js writes the client side to its
# own %TEMP%\ledstools_client_debug.log (see its debugLog()'s comment), so
# between the two, what the HTA did and what the relay did can both be read
# back after the fact from plain text, without needing screen access to
# reproduce a bug live. Append-only, wrapped in its own try/except - must
# never itself become a new way for something to hang or throw.
DEBUG_LOG_PATH = os.path.join(tempfile.gettempdir(), "ledstools_debug.log")


def _debug_log(msg):
    try:
        with open(DEBUG_LOG_PATH, "a", encoding="utf-8") as f:
            f.write(f"{time.strftime('%H:%M:%S')} {msg}\n")
    except OSError:
        pass

# Compile/flash targets for the relay's /op/* endpoints (see CompileJob and
# RelayHandler._handle_op_start below) - the same two sketches/FQBNs
# _rmk_Compiler/FuZzAPP_FlashConsole.pyw's own hardcoded Device list uses,
# and the same values ui.js's COMPILER_INFO shows in the hero's right
# column, kept here instead of passed from the HTA since compiling needs
# real filesystem paths and arduino-cli invocation, not just display text.
BUILD_TARGETS = {
    "smarttv": {
        "sketch": os.path.join(SCRIPT_DIR, "..", "..", "_rmk_SmartTV_R4", "_rmk_SmartTV_R4.ino"),
        "fqbn": "arduino:renesas_uno:unor4wifi",
        "mode": "serial",
    },
    "diffuser": {
        "sketch": os.path.join(SCRIPT_DIR, "..", "..", "_rmk_Diffuser", "_rmk_Diffuser.ino"),
        "fqbn": "esp8266:esp8266:d1_mini",
        "mode": "ota",
        "ip": "192.168.1.203",
        # 8266 is ArduinoOTA's default listen port - same note as
        # FuZzAPP_FlashConsole.pyw's own Device entry for this: NOT the
        # diffuser's 8439 UDP command port (see Globals.h DIF_UDP_PORT).
        "ota_port": 8266,
    },
}


def _default_arduino_cli_path():
    """Same path _rmk_Compiler/FuZzAPP_FlashConsole.pyw hardcodes as its own
    default (the arduino-cli.exe bundled with the Arduino IDE install, not
    a standalone install on PATH - confirmed absent from PATH but present
    at this exact location, and what the desktop tool's own successful
    compiles have always used). Falls back to the bare "arduino-cli" (PATH
    lookup, ArduinoCompiler's own default) if that exact install path isn't
    there, e.g. a different Arduino IDE install location on another machine."""
    ide_path = r"C:\Program Files\Arduino IDE\resources\app\lib\backend\resources\arduino-cli.exe"
    return ide_path if os.path.isfile(ide_path) else "arduino-cli"


def _load_ota_password():
    """Read OTA_PASSWORD_VALUE out of the shared, gitignored
    _rmk_Shared/WiFiCredentials.h - same file the _rmk_Diffuser sketch itself
    reads its OTA password from, and the same regex
    _rmk_Compiler/FuZzAPP_FlashConsole.pyw's own _load_ota_password() uses,
    so the password lives in exactly one place. Returns None if that file
    hasn't been created yet (fresh clone before copying the .example)."""
    creds_path = os.path.join(SCRIPT_DIR, "..", "..", "_rmk_Shared", "WiFiCredentials.h")
    try:
        with open(creds_path, "r", encoding="utf-8") as f:
            text = f.read()
    except OSError:
        return None
    m = re.search(r'OTA_PASSWORD_VALUE\s+"([^"]*)"', text)
    return m.group(1) if m else None


def _first_serial_port():
    """Auto-detect the SmartTV's serial port the same way
    FuZzAPP_FlashConsole.pyw defaults its own flash_port_var (first entry
    from serial.tools.list_ports.comports()) - there's no per-device
    configured port to fall back to on this side."""
    ports = serial.tools.list_ports.comports()
    return ports[0].device if ports else None


# Compile-then-flash, matching _rmk_Compiler/FuZzAPP_FlashConsole.pyw's own
# _compile_then_flash_body() exactly: compile first, bail out without
# flashing if that fails, otherwise flash with the SAME callback (so both
# phases land in the one CompileJob buffer/console, not two separate runs).
# ArduinoCompiler.current_operation naturally tells the difference to
# callers (see CompileJob.snapshot()'s "phase" field) - it's "compile" (or
# "core_install") during the first call below, then "flash"/"flash_ota"
# once the second one starts, with no extra bookkeeping needed here.
def _compile_then_flash_serial(compiler, sketch_path, fqbn, port, monitor, cb):
    ok, msg = compiler.compile(sketch_path, fqbn, cb)
    if not ok:
        return ok, msg
    # A live serial monitor holds the exact COM port arduino-cli needs
    # exclusive access to upload over - matches
    # FuZzAPP_FlashConsole.pyw's own _suspend_console_connection()/
    # _resume_console_connection() around a flash, see MonitorManager's
    # docstring. finally: so a flash that throws still gets the monitor
    # back rather than leaving it silently disconnected.
    resume = monitor.suspend_for_flash("smarttv", cb)
    try:
        return compiler.flash(sketch_path, port, fqbn, cb)
    finally:
        monitor.resume_after_flash(resume, cb)


def _compile_then_flash_ota(compiler, sketch_path, fqbn, ip, ota_port, password, monitor, cb):
    ok, msg = compiler.compile(sketch_path, fqbn, cb)
    if not ok:
        return ok, msg
    resume = monitor.suspend_for_flash("diffuser", cb)
    try:
        return compiler.flash_ota(sketch_path, ip, ota_port, fqbn, cb, password)
    finally:
        monitor.resume_after_flash(resume, cb)


class CompileJob:
    """Runs one compiler.py operation (compile / flash / WiFi OTA flash) on
    a background thread and buffers its callback(status, message) stream so
    RelayHandler's GET /op/output can hand new lines to the HTA a few
    hundred ms at a time via polling - see net.js's own header comment on
    why polling, not push, is what actually works reliably from mshta's
    JScript. Only one job at a time: ArduinoCompiler itself only tracks one
    self.running flag on the single shared instance passed in (compiler.py
    never supported overlapping operations either, see its own stop()).
    """

    def __init__(self, compiler):
        self.compiler = compiler
        self._lock = threading.Lock()
        self._lines = []     # [{"seq": int, "kind": "info"|"ok"|"err", "message": str}]
        self._seq = 0
        self.running = False
        self.op_kind = None  # "compile" | "flash"
        self.device = None   # "smarttv" | "diffuser"
        self.progress = -1   # -1 = no percentage known right now (only WiFi OTA reports one)
        self.final = None    # (ok: bool, message: str) once the job finishes

    def start(self, op_kind, device, fn):
        """fn(callback) -> (ok, message), run on a background thread.
        Returns False (and starts nothing) if a job is already running."""
        with self._lock:
            if self.running:
                return False
            self.running = True
            self.op_kind = op_kind
            self.device = device
            self.progress = -1
            self.final = None
            self._lines = []
            self._seq = 0
        self._write_status_file()

        def callback(status, message):
            # _write_status_file() is called AFTER every branch below has
            # released self._lock (never nested inside the `with` block) -
            # it acquires the SAME lock itself, and threading.Lock isn't
            # reentrant. An earlier version called it from inside the
            # progress_only/progress branches while still holding the
            # lock, which deadlocked the background thread solid the
            # moment the first heartbeat fired (~1s into any compile with
            # no output yet) - confirmed live: the relay would freeze
            # every single time, near-instantly, and never recover, because
            # the thread was blocked forever waiting to re-acquire a lock
            # it already held. Every branch now just sets local state
            # inside `with`, and the single _write_status_file() call
            # happens once, after, unconditionally.
            with self._lock:
                if status == "progress_only":
                    # Routed to the progress bar only, same split
                    # compiler.py's own _capturing_callback/quiet-mode logic
                    # already makes - never shown as a console line. NOTE:
                    # quiet-mode fires this for ANY line containing a bare
                    # '%', not just real upload progress - confirmed live,
                    # the "Sketch uses N bytes (33%)" memory-usage summary
                    # line triggers it too during a plain compile, and that
                    # 33% is flash *usage*, not job completion. Harmless
                    # here only because the "progress" heartbeat below keeps
                    # overwriting self.progress every ~1s afterward anyway -
                    # same reasoning _rmk_Compiler/FuZzAPP_FlashConsole.pyw's
                    # own callback() relies on (its progress_var takes both
                    # signals the same way).
                    match = re.search(r'(\d+)\s*%', message)
                    if match:
                        self.progress = int(match.group(1))
                elif status == "progress":
                    # Elapsed-time ESTIMATE, not a real percentage - compile
                    # and serial flash never report one the way WiFi OTA
                    # occasionally does (see progress_only above), so
                    # without this the bar would otherwise just sit frozen
                    # for the whole operation. Same reference_seconds
                    # calibration FuZzAPP_FlashConsole.pyw's own callback()
                    # uses (its own comment: using the full 300s operation
                    # timeout as the denominator made the bar crawl to ~5%
                    # over a typical 15s flash and look "stuck at 0" the
                    # whole time). Capped at 95 until a real "success".
                    match = re.search(r'(\d+)s elapsed', message)
                    if match:
                        elapsed = int(match.group(1))
                        if message.startswith(("Flash:", "WiFi OTA:")):
                            reference_seconds = 30
                        elif message.startswith("Compilation:"):
                            reference_seconds = 60
                        else:
                            reference_seconds = 300  # core/platform install: can be slow
                        self.progress = min(95, int(elapsed / reference_seconds * 100))
                else:
                    self._seq += 1
                    kind = "ok" if status == "success" else "err" if status == "error" else "info"
                    if status == "success":
                        self.progress = 100
                    elif status == "error":
                        self.progress = 0
                    self._lines.append({"seq": self._seq, "kind": kind, "message": message})
            self._write_status_file()

        def runner():
            try:
                ok, message = fn(callback)
            except Exception as e:
                ok, message = False, f"Error: {e}"
                callback("error", message)
            with self._lock:
                self.running = False
                self.final = (ok, message)
            self._write_status_file()
            _debug_log(f"CompileJob.runner: op_kind={op_kind} device={device} ok={ok} message={message!r}")

        threading.Thread(target=runner, daemon=True).start()
        return True

    def _write_status_file(self):
        """Dumps the FULL current state (every line, with its seq number,
        not just what changed) to COMPILER_STATUS_PATH - polled from
        ui.js's FileSystemObject-based timer instead of HTTP, see that
        constant's own comment on why. Every line carries its own seq so
        the reader can do its own "only what's new since last time I
        looked" filtering locally, the same job GET /op/output's `since`
        query param does server-side - a plain file has nowhere to put a
        request parameter. Atomic write (temp file + rename, same pattern
        already used for other on-disk state in this project) so a read
        that lands mid-write never sees a half-written file - os.replace()
        is atomic on Windows when both paths are on the same volume, which
        they always are here (same folder)."""
        with self._lock:
            lines = [
                "RUNNING" if self.running else "IDLE",
                self.op_kind or "-",
                self.compiler.current_operation or "-",
                self.device or "-",
                str(self.progress),
            ]
            if self.final:
                ok, msg = self.final
                lines.append("OK" if ok else "ERR")
                lines.append(msg.encode("utf-8").hex())
            else:
                lines.append("-")
                lines.append("")
            lines.append(str(len(self._lines)))
            for l in self._lines:
                lines.append(str(l["seq"]))
                lines.append(l["kind"])
                lines.append(l["message"].encode("utf-8").hex())
            text = "\r\n".join(lines) + "\r\n"
        try:
            part_path = COMPILER_STATUS_PATH + ".part"
            # newline="" disables Python's own universal-newline translation -
            # without it, "w" mode on Windows doubles every \r in the \r\n we
            # already join lines with (each \n gets translated to \r\n too,
            # producing \r\r\n), which left a stray trailing \r on every
            # top-level field after net.js splits the file on \n - "RUNNING"
            # read back as "RUNNING\r", never equal to the literal compared
            # against, so the client always saw running=false regardless of
            # the job's real state. Confirmed live via cscript against the
            # actual file on disk.
            with open(part_path, "w", encoding="ascii", newline="") as f:
                f.write(text)
            os.replace(part_path, COMPILER_STATUS_PATH)
        except OSError:
            pass  # best-effort - a missed update just means the next one (moments later) catches up

    def stop(self):
        """Best-effort kill of whatever's actually running right now.
        ArduinoCompiler.stop() only knows how to terminate a subprocess
        that has already spawned - confirmed live: self.running (this
        job) flips True the instant start() accepts the request, but
        compile()'s _ensure_core_installed() can still be mid-flight for a
        moment before arduino-cli itself is actually Popen'd (longer still
        if the core needs installing). A stop() call landing in that gap
        correctly finds nothing to terminate yet and returns False - but
        the compile then keeps going regardless of the stop request,
        completely unstoppable from here on, which is NOT "nothing was
        running", just "not stoppable yet". Retries briefly in the
        background rather than reporting that gap as if the job were over.
        Returns True only if something was already stoppable on this exact
        call - False either means a retry got scheduled (job still
        running) or genuinely nothing was running at all; the caller
        distinguishes those via self.running right after calling this."""
        if self.compiler.stop():
            return True
        if not self.running:
            return False
        threading.Thread(target=self._retry_stop, daemon=True).start()
        return False

    def _retry_stop(self):
        deadline = time.monotonic() + 5.0
        while self.running and time.monotonic() < deadline:
            time.sleep(0.15)
            if self.compiler.stop():
                return

    def snapshot(self, since):
        with self._lock:
            new_lines = [l for l in self._lines if l["seq"] > since]
            last_seq = new_lines[-1]["seq"] if new_lines else since
            return {
                "running": self.running, "op_kind": self.op_kind, "device": self.device,
                # Live from ArduinoCompiler itself, not buffered - the ONE
                # thing that actually distinguishes "flash" as compiling
                # right now (current_operation == "compile"/"core_install",
                # same value a bare Compile job reports) from "flash" as
                # actually uploading (current_operation == "flash"/
                # "flash_ota"). Matches FuZzAPP_FlashConsole.pyw's own
                # compiler.current_operation check in _on_compile_button() -
                # that's what the HTA uses to decide whether Stop applies
                # right now (see ui.js's buildHeroCompilerColumn()).
                "phase": self.compiler.current_operation,
                "progress": self.progress, "final": self.final,
                "lines": new_lines, "last_seq": last_seq,
            }

DEFAULT_IP = "192.168.1.202"
DEFAULT_PORT = 8472
DEFAULT_TELNET_PORT = 23
DEFAULT_RELAY_PORT = 8765
LIVENESS_PING_BYTE = 0x05
LIVENESS_PONG_BYTE = 0x06

MAGIC = 0xF2
FLAG_ACK_REQ = 1 << 0
FLAG_IS_ACK = 1 << 1
FLAG_IS_TELEMETRY = 1 << 2

LEVEL_NAMES = ["ERR", "WRN", "INF", "DBG", "SEC", "GAP"]
SOURCE_NAMES = ["SYS", "NET", "RTC", "EE", "APP", "LED", "TV", "MOTION",
                "LUX", "DIF", "UDPRAW", "AMBIENT", "BME", "TASK", "HB", "TEST"]

LED_SELECTION_PRESETS = {
    # 8-byte bitmask, LSB-first byte order matching Globals.h's LED_START_I_*
    # layout (0-29 TV, 30-39 COM, 40-41 UCOM, 42-49 BED, 50-59 LAMP, 60 HB).
    "all":  bytes([0xFF] * 8),
    "none": bytes([0x00] * 8),
    "tv":   bytes([0xFF, 0xFF, 0xFF, 0x3F, 0x00, 0x00, 0x00, 0x00]),
    "hb":   bytes([0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x10]),
}


def crc8(data):
    """Dallas/Maxim CRC8, poly 0x31 (bit-reversed form) - matches
    Proto::Crc8() in protocol_opcodes.cpp exactly."""
    crc = 0
    for b in data:
        crc ^= b
        for _ in range(8):
            crc = (crc >> 1) ^ 0x8C if (crc & 1) else (crc >> 1)
    return crc


class Protocol:
    """Loads protocol_table.json once and exposes opcode lookups by name
    and by numeric code, plus ACK result names."""

    def __init__(self, path):
        with open(path, "r", encoding="utf-8") as f:
            table = json.load(f)
        self.by_name = {}
        self.by_code = {}
        for op in table["opcodes"]:
            code = int(op["code"], 16)
            entry = {"code": code, "name": op["name"], "dir": op["dir"],
                      "ack": op["ack"], "fields": op["fields"]}
            self.by_name[op["name"]] = entry
            self.by_code[code] = entry
        self.ack_results = {r["code"]: r["name"] for r in table["ack_results"]}
        self.version = table.get("version", "?")

    def cmd_names(self):
        return sorted(n for n, e in self.by_name.items() if e["dir"] == "cmd")


def pack_field(ftype, len_, token):
    """Encodes one command-line token into wire bytes for a single field."""
    if ftype == "u8":
        return bytes([int(token) & 0xFF])
    if ftype == "i8":
        v = int(token)
        return bytes([v & 0xFF])
    if ftype == "u16":
        v = int(token) & 0xFFFF
        return bytes([(v >> 8) & 0xFF, v & 0xFF])
    if ftype == "bytes":
        raw = bytes.fromhex(token) if all(c in "0123456789abcdefABCDEF" for c in token) else token.encode()
        if len_ and len(raw) != len_:
            raise ValueError(f"expected {len_} bytes, got {len(raw)}")
        return raw
    if ftype in ("str",):
        return token.encode()
    if ftype == "raw":
        return bytes.fromhex(token)
    raise ValueError(f"unsupported field type {ftype!r}")


def build_command(proto, seq, name, args):
    """Builds one full frame (magic..crc8) for a named opcode + positional
    args matching that opcode's field list, per protocol_table.json."""
    entry = proto.by_name.get(name)
    if entry is None:
        raise ValueError(f"unknown command {name!r} - try 'help'")
    if entry["dir"] != "cmd":
        raise ValueError(f"{name} is a {entry['dir']} opcode, not something this console sends")

    payload = b""
    fields = entry["fields"]
    if len(args) < len(fields):
        want = ", ".join(f"{f['name']}:{f['type']}" for f in fields)
        raise ValueError(f"{name} needs {len(fields)} field(s): {want}")
    for f, tok in zip(fields, args):
        payload += pack_field(f["type"], f.get("len"), tok)

    flags = FLAG_ACK_REQ if entry["ack"] != "NONE" else 0
    opcode = entry["code"]
    body = bytes([MAGIC, flags, seq & 0xFF, opcode]) + payload
    return body + bytes([crc8(body)]), entry


class Console:
    def __init__(self, proto, ip, port):
        self.proto = proto
        self.ip = ip
        self.port = port
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.bind(("0.0.0.0", port))
        self.sock.connect((ip, port))
        self._seq = (int(time.time()) % 200) + 1   # monotonic for the whole session, never resets
        self._seq_lock = threading.Lock()
        self._outstanding = {}   # seq -> (opcode_name, sent_monotonic_time)
        self._start = time.monotonic()
        self._running = True
        self._reader = threading.Thread(target=self._read_loop, daemon=True)
        # (monotonic_ts, raw_bytes) for every datagram received, oldest first,
        # capped in length - lets the HTTP relay's /udp handler correlate
        # "what arrived while THIS request was waiting" without needing a
        # dedicated recv() per request (see Console.capture_window()).
        self._raw_log = []
        self._raw_log_lock = threading.Lock()
        self._raw_log_max = 2000
        self.quiet = False   # relay mode sets this - skip per-frame printing

    def start(self):
        self._reader.start()

    def stop(self):
        self._running = False
        try:
            self.sock.close()
        except OSError:
            pass

    def _next_seq(self):
        with self._seq_lock:
            self._seq = (self._seq % 255) + 1   # 0 reserved (telemetry uses seq=0)
            return self._seq

    def _ts(self):
        return f"{time.monotonic() - self._start:8.3f}"

    def send(self, name, args):
        seq = self._next_seq()
        frame, entry = build_command(self.proto, seq, name, args)
        self._outstanding[seq] = (entry["name"], time.monotonic())
        self.sock.send(frame)
        print(f"[{self._ts()}] -> seq={seq:<3d} {entry['name']} {' '.join(args)}")

    def send_raw(self, hex_str):
        frame = bytes.fromhex(hex_str)
        self.sock.send(frame)
        print(f"[{self._ts()}] -> raw {frame.hex()}")

    def _read_loop(self):
        self.sock.settimeout(0.5)
        while self._running:
            try:
                data = self.sock.recv(2048)
            except socket.timeout:
                continue
            except OSError:
                break
            with self._raw_log_lock:
                self._raw_log.append((time.monotonic(), data))
                if len(self._raw_log) > self._raw_log_max:
                    del self._raw_log[:len(self._raw_log) - self._raw_log_max]
            if not self.quiet:
                self._handle_frame(data)

    def capture_window(self, payload_bytes, timeout_ms, idle_ms=80):
        """Sends payload_bytes as-is (already a full built frame, e.g. from
        the HTA's own JS frame builder) and collects datagrams received
        afterward - but unlike udp_send.ps1's flat "always wait the full
        timeout_ms" contract, this exits as soon as things go quiet for
        idle_ms after the last reply (an ACK/telemetry burst normally
        arrives within a few ms of the round trip completing), falling
        back to the full timeout_ms only when nothing arrives at all -
        same idle-based early-exit send_line() already uses for Telnet.
        Sleeping out the whole window on every call regardless of how fast
        the real reply came back was adding real, felt latency (commonly
        300-1500ms, whatever timeout_ms the caller asked for) to every
        single command sent through the relay."""
        start = time.monotonic()
        self.sock.send(payload_bytes)
        deadline = start + (timeout_ms / 1000.0)
        idle_s = idle_ms / 1000.0
        last_activity = None
        while True:
            now = time.monotonic()
            if now >= deadline:
                break
            with self._raw_log_lock:
                newest = self._raw_log[-1][0] if self._raw_log else None
            if newest is not None and newest >= start and (last_activity is None or newest > last_activity):
                last_activity = newest
            if last_activity is not None and (now - last_activity) >= idle_s:
                break
            time.sleep(0.005)
        end = time.monotonic()
        with self._raw_log_lock:
            return [d for (ts, d) in self._raw_log if start <= ts <= end]

    def _handle_frame(self, data):
        if len(data) < 5 or data[0] != MAGIC:
            print(f"[{self._ts()}] <- ??? {data.hex()} (bad magic/short frame)")
            return
        if crc8(data[:-1]) != data[-1]:
            print(f"[{self._ts()}] <- ??? {data.hex()} (CRC mismatch)")
            return

        flags, seq, opcode = data[1], data[2], data[3]
        payload = data[4:-1]
        entry = self.proto.by_code.get(opcode)
        opname = entry["name"] if entry else f"0x{opcode:02X}"

        if opcode == 0x00:  # ACK
            result = payload[0] if payload else 0xFF
            result_name = self.proto.ack_results.get(result, f"?{result}")
            src = self._outstanding.pop(seq, None)
            if src:
                rtt_ms = (time.monotonic() - src[1]) * 1000
                print(f"[{self._ts()}] <- ACK  seq={seq:<3d} {src[0]:<24s} {result_name}  ({rtt_ms:.0f}ms)")
            else:
                print(f"[{self._ts()}] <- ACK  seq={seq:<3d} (unmatched)               {result_name}")
            return

        if opcode == 0x03:  # LOG
            level = payload[0] if len(payload) > 0 else 0
            source = payload[1] if len(payload) > 1 else 0
            text = payload[2:].decode(errors="replace")
            lvl = LEVEL_NAMES[level] if level < len(LEVEL_NAMES) else f"L{level}"
            src = SOURCE_NAMES[source] if source < len(SOURCE_NAMES) else f"S{source}"
            print(f"[{self._ts()}] <- [{lvl}] [{src}] {text}")
            return

        # Generic telemetry: decode known field types, hex-dump the rest.
        if entry:
            decoded = self._decode_fields(entry["fields"], payload)
            print(f"[{self._ts()}] <- {opname}  {decoded}")
        else:
            print(f"[{self._ts()}] <- {opname}  {payload.hex()}")

    @staticmethod
    def _decode_fields(fields, payload):
        out = []
        i = 0
        for f in fields:
            t = f["type"]
            if t == "u8" and i < len(payload):
                out.append(f"{f['name']}={payload[i]}"); i += 1
            elif t == "i8" and i < len(payload):
                v = payload[i] - 256 if payload[i] >= 128 else payload[i]
                out.append(f"{f['name']}={v}"); i += 1
            elif t == "u16" and i + 1 < len(payload):
                v = (payload[i] << 8) | payload[i + 1]
                out.append(f"{f['name']}={v}"); i += 2
            elif t == "bytes":
                n = f.get("len") or (len(payload) - i)
                out.append(f"{f['name']}={payload[i:i+n].hex()}"); i += n
            else:  # str / raw / anything left - take the remainder
                out.append(f"{f['name']}={payload[i:].hex()}"); i = len(payload)
        if i < len(payload):
            out.append(f"+{payload[i:].hex()}")
        return " ".join(out)


class ConsolePool:
    """One persistent Console per (ip, port) UDP target, created lazily on
    first use. Needed because the SmartTV (port 8472) and the Diffuser
    (port 8439) are two different devices that each reply to the port
    THEY listen on, not to whatever ephemeral port a request came from -
    same reasoning udp_send.ps1's own `New-Object UdpClient($Port)` relies
    on (local bind port == target port). A single fixed-target Console
    (this relay's original design) could only ever receive replies from
    whichever one device it happened to be bound for - any command aimed
    at the other device would silently go out over the wrong socket and
    never see a reply, which is exactly what broke the Diffuser's status
    query once the relay became the default fast path for everything."""

    def __init__(self, proto):
        self.proto = proto
        self._targets = {}
        self._lock = threading.Lock()

    def get(self, ip, port):
        key = (ip, port)
        with self._lock:
            console = self._targets.get(key)
            if console is not None:
                return console
            console = Console(self.proto, ip, port)
            console.quiet = True
            console.start()
            self._targets[key] = console
            return console


class TelnetLink:
    """Persistent Telnet console connection, lazily connected on first use
    and kept open afterward - mirrors tcp_send.ps1's line-in/idle-timeout
    contract exactly, but pays the TCP handshake and the firmware's
    liveness ping/pong warm-up (Telnet.cpp's IsClientResponsive() - Mirror()
    silently drops all console output until the first pong lands) once per
    connection instead of once per command. Telnet must already be enabled
    on the device (SET_TELNET_ENABLE over UDP) before connecting here - same
    precondition tcp_send.ps1 always had, just not this class's job to send.

    Telnet.cpp's own header comment documents that WiFiS3's
    WiFiServer::available() on this board only recognizes a pending client
    "sometimes" - the TCP handshake itself always succeeds regardless, so a
    connection can look fine at the socket level while the firmware never
    actually attaches it as TELNET_Cli, and Mirror() then silently never
    reaches it. That's a pre-existing library issue, not fixable from here
    - but a connection that has NEVER received a single byte (not even a
    liveness ping, which the firmware only ever sends to whatever it
    considers the attached client) is a reasonable signal that THIS
    particular accept attempt was one of the ones that didn't take. In that
    case, close it so the next call gets a fresh accept attempt instead of
    being stuck retrying a socket the firmware was never listening on -
    turns "silently loses about half the sessions" into "retries in the
    background until one takes"."""

    def __init__(self, ip, port):
        self.ip = ip
        self.port = port
        self.sock = None
        self._lock = threading.Lock()
        self._raw_log = []
        self._raw_log_lock = threading.Lock()
        self._raw_log_max = 4000
        self._reader = None
        self._running = False
        self._ever_received = False

    def _ensure_connected(self):
        with self._lock:
            if self.sock is not None:
                return
            s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            s.settimeout(3.0)
            s.connect((self.ip, self.port))
            s.settimeout(0.3)
            self.sock = s
            self._ever_received = False
            self._running = True
            self._reader = threading.Thread(target=self._read_loop, daemon=True)
            self._reader.start()

    def _reconnect(self):
        """Drops the current connection so the next call re-does the TCP
        handshake and gets a fresh WiFiServer::available() accept attempt -
        see this class's docstring for why that matters on this board."""
        with self._lock:
            self._running = False
            try:
                if self.sock:
                    self.sock.close()
            except OSError:
                pass
            self.sock = None

    def _read_loop(self):
        while self._running:
            try:
                data = self.sock.recv(4096)
            except socket.timeout:
                continue
            except OSError:
                break
            if not data:
                break
            # Any byte at all - even a bare liveness ping - proves the
            # firmware actually attached this socket as TELNET_Cli (see
            # this class's docstring on WiFiS3's flaky accept).
            self._ever_received = True
            if LIVENESS_PING_BYTE in data:
                try:
                    self.sock.send(bytes([LIVENESS_PONG_BYTE]))
                except OSError:
                    pass
                # Strip the ping byte itself out of what callers see - a
                # short-lived one-shot connection (the old tcp_send.ps1)
                # rarely lived past LIVENESS_PING_MS (10s) so this never
                # showed up in practice; a persistent connection sees one
                # roughly every 10s and it would otherwise land in the
                # middle of some command's captured reply text.
                data = data.replace(bytes([LIVENESS_PING_BYTE]), b"")
                if not data:
                    continue
            with self._raw_log_lock:
                self._raw_log.append((time.monotonic(), data))
                if len(self._raw_log) > self._raw_log_max:
                    del self._raw_log[:len(self._raw_log) - self._raw_log_max]
        with self._lock:
            try:
                if self.sock:
                    self.sock.close()
            except OSError:
                pass
            self.sock = None

    def send_line(self, payload_bytes, idle_timeout_ms, max_timeout_ms=None):
        """Writes payload_bytes + CRLF, then collects output the same way
        tcp_send.ps1 does: keep waiting as long as new data keeps arriving
        (idle_timeout_ms since the last chunk), bounded by max_timeout_ms
        total - a long console dump can arrive as several TCP writes with
        small gaps, so a flat deadline from the start could cut it off
        mid-transfer."""
        self._ensure_connected()
        if max_timeout_ms is None:
            max_timeout_ms = max(idle_timeout_ms * 4, 6000)

        start = time.monotonic()
        with self._lock:
            self.sock.send(payload_bytes + b"\r\n")

        last_activity = start
        hard_deadline = start + max_timeout_ms / 1000.0
        idle_s = idle_timeout_ms / 1000.0
        while True:
            now = time.monotonic()
            if now >= hard_deadline:
                break
            with self._raw_log_lock:
                newest = self._raw_log[-1][0] if self._raw_log else start
            if newest > last_activity:
                last_activity = newest
            if now - last_activity >= idle_s:
                break
            time.sleep(0.03)

        with self._raw_log_lock:
            chunks = [d for (ts, d) in self._raw_log if start <= ts]
        combined = b"".join(chunks).strip(b"\r\n \t")

        if not combined and not self._ever_received:
            # This connection never produced a single byte, ping included -
            # almost certainly one of WiFiS3's "accept didn't take" rounds
            # (see docstring). Drop it so the next call gets a fresh TCP
            # handshake and another shot at being properly attached.
            self._reconnect()
        return combined

    # ---- public wrappers for MonitorManager's manual Connect/Disconnect
    # button and live-monitor poll loop - everything above this point only
    # ever connected lazily, on the first /tcp send. is_connected()/connect()/
    # disconnect()/read_new() don't change any of that behaviour, they just
    # expose it under names that make sense from outside this class.
    def is_connected(self):
        return self.sock is not None

    def ever_received(self):
        """True once at least one byte (a real line, or even a bare
        liveness ping) has arrived on the CURRENT connection - see
        send_line()'s own use of self._ever_received for what this
        distinguishes: a TCP handshake that succeeded but the firmware
        never actually attached as a real client (WiFiS3's flaky accept,
        see this class's docstring) from a connection that was genuinely
        live and later, separately, dropped."""
        return self._ever_received

    def connect(self):
        try:
            self._ensure_connected()
            return True, "Connected"
        except (OSError, socket.timeout) as e:
            return False, str(e)

    def disconnect(self):
        self._reconnect()   # "drop it, next use reconnects" is exactly disconnect() here

    def read_new(self, cursor):
        """Returns (raw bytes appended to _raw_log since `cursor`, new
        cursor) - cursor is a monotonic timestamp, 0.0 to read everything
        currently buffered. Read-only: unlike send_line()'s own _raw_log
        read, this never prunes/reconnects, so it can't race a command
        send's own reply capture."""
        with self._raw_log_lock:
            new = [(t, d) for t, d in self._raw_log if t > cursor]
        if not new:
            return b"", cursor
        return b"".join(d for _, d in new), new[-1][0]


class MonitorManager:
    """Manual live Serial (SmartTV) / Telnet (Diffuser) console monitors -
    the "Connect"/"Disconnect" buttons in ui.js's console-head row, matching
    _rmk_Compiler/FuZzAPP_FlashConsole.pyw's own Serial/Telnet controls and
    its exact disconnect-before-flash/reconnect-after-flash behaviour (see
    suspend_for_flash()/resume_after_flash(), called from CompileJob's flash
    path via _compile_then_flash_serial/_ota() - never from a bare compile,
    which never touches a port at all).

    Telnet reuses the relay's existing persistent TelnetLink (the same
    connection /tcp already sends framed commands over) instead of opening a
    second one - the Diffuser's WiFiServer only ever accepts one client at a
    time (see TelnetLink's own docstring), so a second connection would just
    fight the first for the slot. Serial is new: nothing else in this relay
    holds the SmartTV's COM port open, so this owns its own SerialConnection
    (network.py, copied from _rmk_Compiler/.res/network.py).

    Both sides write ONE shared status file (MONITOR_STATUS_PATH), polled
    from ui.js the same FileSystemObject way as CompileJob's own status file
    - see that class's docstring for why polling a file beats XHR-in-a-timer
    here (confirmed live: the latter never completes in this mshta hosting).

    _serial_want/_telnet_want (checked by the poll loops and by a delayed
    connect() before it commits state) are what let an explicit Disconnect
    - or a fresh Connect - correctly cut off a still-in-flight connect()
    call or a stale poll loop, without a full token/generation scheme:
    disconnect_*() clears the flag first, so anything that only checks it
    after the fact (the poll loop's next iteration, a delayed connect()
    result) notices and stops itself.
    """

    def __init__(self, telnet_link):
        self._telnet_link = telnet_link
        self._lock = threading.Lock()

        self._serial_conn = None
        self._serial_port = None
        self._serial_want = False
        self._serial_seq = 0
        self._serial_lines = []       # [{"seq": int, "message": str}]

        self._telnet_want = False
        self._telnet_seq = 0
        self._telnet_lines = []
        self._telnet_cursor = 0.0
        self._telnet_decoder = codecs.getincrementaldecoder("utf-8")(errors="replace")
        self._telnet_buffer = ""

    # ------------------------------------------------------------ serial
    def is_serial_connected(self):
        with self._lock:
            return self._serial_conn is not None

    def connect_serial(self, port=None):
        port = port or _first_serial_port()
        if not port:
            return False, "No serial port detected - plug the board in and try again."
        with self._lock:
            if self._serial_conn is not None:
                return False, "already connected"
            self._serial_want = True
        conn = SerialConnection(port, 115200)
        ok, msg = conn.connect()
        if not ok:
            with self._lock:
                self._serial_want = False
            return False, msg
        with self._lock:
            if not self._serial_want:
                # Disconnected while connect() was blocked opening the port.
                conn.disconnect()
                return False, "superseded"
            self._serial_conn = conn
            self._serial_port = port
            self._serial_lines = []
            self._serial_seq = 0
        threading.Thread(target=self._serial_poll_loop, args=(conn,), daemon=True).start()
        self._write_status_file()
        return True, f"Connected to {port} @ 115200"

    def disconnect_serial(self):
        with self._lock:
            self._serial_want = False
            conn = self._serial_conn
            self._serial_conn = None
            self._serial_port = None
        if conn:
            conn.disconnect()
        self._write_status_file()
        return True, "Disconnected"

    def _serial_poll_loop(self, conn):
        while True:
            with self._lock:
                if self._serial_conn is not conn:
                    return
            for line in conn.get_data():
                with self._lock:
                    if self._serial_conn is not conn:
                        return
                    self._serial_seq += 1
                    self._serial_lines.append({"seq": self._serial_seq, "message": line})
                self._write_status_file()
            time.sleep(0.1)

    # ------------------------------------------------------------ telnet
    def is_telnet_connected(self):
        return self._telnet_link.is_connected()

    def connect_telnet(self):
        with self._lock:
            if self._telnet_link.is_connected():
                return False, "already connected"
            self._telnet_want = True
        # Captured BEFORE connect() (not after, and not left at 0.0) -
        # TelnetLink._raw_log is a rolling buffer that outlives any single
        # connect/disconnect cycle (nothing here ever clears it, only the
        # 4000-entry cap eventually does), so every past session's welcome
        # banner is still sitting in there. Starting the cursor at 0.0 on
        # every fresh connect replayed the ENTIRE history as if it had just
        # arrived - confirmed live: disconnect/reconnect a few times and
        # the same banner shows up once per PAST session, not just the new
        # one. Timestamping from right before the TCP handshake even starts
        # (rather than after connect() returns) leaves no window for this
        # connection's own first real bytes to land before the cursor does.
        connect_started_at = time.monotonic()
        ok, msg = self._telnet_link.connect()
        if not ok:
            with self._lock:
                self._telnet_want = False
            return False, msg
        with self._lock:
            if not self._telnet_want:
                self._telnet_link.disconnect()
                return False, "superseded"
            self._telnet_lines = []
            self._telnet_seq = 0
            self._telnet_cursor = connect_started_at
            self._telnet_buffer = ""
        threading.Thread(target=self._telnet_poll_loop, daemon=True).start()
        self._write_status_file()
        return True, msg

    def disconnect_telnet(self):
        with self._lock:
            self._telnet_want = False
        self._telnet_link.disconnect()
        self._write_status_file()
        return True, "Disconnected"

    # How many silent "never really attached" reconnects to swallow before
    # actually reporting disconnected - see TelnetLink's own docstring on
    # WiFiS3's flaky WiFiServer::available(): the TCP handshake itself can
    # succeed while the firmware never attaches it as a real client, so it
    # goes quiet forever with nothing to actually notice from here except
    # the eventual reset when the firmware's own loop cleans up the
    # orphaned socket. send_line() already tolerates this per-command (its
    # own _reconnect()-on-silence check); a passive monitor has no "next
    # command" to trigger that, so it needs its own retry here instead -
    # confirmed live: without this, "Connect Telnet" would land on one of
    # these flaky rounds and immediately bounce back to disconnected,
    # repeatedly, on a normal, reachable device.
    _TELNET_FLAKY_ACCEPT_RETRIES = 8

    def _telnet_poll_loop(self):
        retries_left = self._TELNET_FLAKY_ACCEPT_RETRIES
        while True:
            with self._lock:
                if not self._telnet_want:
                    return
                cursor = self._telnet_cursor
            raw, new_cursor = self._telnet_link.read_new(cursor)
            if raw:
                retries_left = self._TELNET_FLAKY_ACCEPT_RETRIES   # genuinely alive - reset the budget
                text = self._telnet_decoder.decode(raw)
                text = text.replace("\r\n", "\n").replace("\r", "\n")
                cleaned = "".join(c for c in text if c.isprintable() or c in "\n\t")
                with self._lock:
                    if not self._telnet_want:
                        return
                    self._telnet_cursor = new_cursor
                    self._telnet_buffer += cleaned
                    while "\n" in self._telnet_buffer:
                        line, self._telnet_buffer = self._telnet_buffer.split("\n", 1)
                        if line.strip():
                            self._telnet_seq += 1
                            self._telnet_lines.append({"seq": self._telnet_seq, "message": line})
                self._write_status_file()
            if not self._telnet_link.is_connected():
                _debug_log(f"_telnet_poll_loop: link died, ever_received={self._telnet_link.ever_received()} retries_left={retries_left}")
                if not self._telnet_link.ever_received() and retries_left > 0:
                    retries_left -= 1
                    ok, _ = self._telnet_link.connect()
                    _debug_log(f"_telnet_poll_loop: retry connect() -> ok={ok}")
                    if ok:
                        time.sleep(0.1)
                        continue
                with self._lock:
                    if self._telnet_want:
                        self._telnet_want = False
                _debug_log("_telnet_poll_loop: giving up, reporting disconnected")
                self._write_status_file()
                return
            time.sleep(0.1)

    # ------------------------------------------------------- flash suspend
    def suspend_for_flash(self, device, cb):
        """Drops the monitor connection matching `device`, if one is open -
        only that one: flashing the SmartTV over USB must never touch an
        unrelated Diffuser telnet session, same reasoning
        FuZzAPP_FlashConsole.pyw's own _suspend_console_connection()
        documents. Returns what resume_after_flash() needs to bring it
        back, or None if nothing was open (resume then no-ops)."""
        if device == "smarttv" and self.is_serial_connected():
            cb("info", "Closing serial connection before flash...")
            port = self._serial_port
            self.disconnect_serial()
            return ("serial", port)
        if device == "diffuser" and self.is_telnet_connected():
            cb("info", "Closing telnet connection before flash...")
            self.disconnect_telnet()
            return ("telnet", None)
        return None

    def resume_after_flash(self, resume_info, cb):
        if not resume_info:
            return
        kind, arg = resume_info
        threading.Thread(target=self._resume_retry, args=(kind, arg, cb), daemon=True).start()

    def _resume_retry(self, kind, arg, cb):
        # Budgets/delays match FuZzAPP_FlashConsole.pyw's own
        # _reconnect_serial_with_retry()/_reconnect_telnet_with_retry()
        # exactly - see those constants' own comment above for why each
        # value is what it is.
        if kind == "serial":
            budget, delay, initial_delay = _SERIAL_RECONNECT_BUDGET_S, _SERIAL_RECONNECT_DELAY_S, 0
        else:
            budget, delay, initial_delay = _TELNET_RECONNECT_BUDGET_S, _TELNET_RECONNECT_DELAY_S, _TELNET_RECONNECT_INITIAL_DELAY_S
        if initial_delay:
            cb("info", f"Waiting for device to come back online after reboot (retrying for up to {budget:.0f}s)...")
            time.sleep(initial_delay)
        deadline = time.monotonic() + budget
        attempt = 0
        msg = "timed out"
        while time.monotonic() < deadline:
            attempt += 1
            already = self.is_serial_connected() if kind == "serial" else self.is_telnet_connected()
            if already:
                return  # the user (or an earlier iteration of this same loop) already reconnected it
            ok, msg = self.connect_serial(arg) if kind == "serial" else self.connect_telnet()
            if ok:
                cb("info", f"Reconnected {kind} (after {attempt} attempt{'s' if attempt != 1 else ''})")
                return
            time.sleep(delay)
        cb("info", f"Could not reconnect {kind} after flash: {msg}")

    # ---------------------------------------------------------- status file
    def _write_status_file(self):
        with self._lock:
            lines = [
                "S1" if self._serial_conn is not None else "S0",
                str(len(self._serial_lines)),
            ]
            for l in self._serial_lines:
                lines.append(str(l["seq"]))
                lines.append(l["message"].encode("utf-8").hex())
            lines.append("T1" if self._telnet_link.is_connected() else "T0")
            lines.append(str(len(self._telnet_lines)))
            for l in self._telnet_lines:
                lines.append(str(l["seq"]))
                lines.append(l["message"].encode("utf-8").hex())
            text = "\r\n".join(lines) + "\r\n"
        try:
            part_path = MONITOR_STATUS_PATH + ".part"
            with open(part_path, "w", encoding="ascii", newline="") as f:
                f.write(text)
            os.replace(part_path, MONITOR_STATUS_PATH)
        except OSError:
            pass


class RelayHandler(BaseHTTPRequestHandler):
    """HTTP bridge for the HTA (net.js), which has no socket API at all
    (mshta/JScript inside Trident) - see net.js's own header comment. This
    swaps its per-command "spawn powershell.exe, poll for a result file"
    path for a plain XMLHttpRequest against an already-open, persistent
    UDP socket / Telnet connection, without needing WshShell.Exec()'s
    console-window flash (net.js avoided that on purpose by using Run()
    instead of Exec() - see net.js's header for why).

    Wire format is plain text, NOT JSON: the classic JScript engine behind
    cscript.exe/mshta.exe (jscript.dll, not the modern V8/Chakra-class
    engines) has no native JSON object at all - `JSON.parse`/`JSON.stringify`
    throw "'JSON' is undefined". net.js's legacy path already sidesteps
    this the same way (see its header comment on udp_send.ps1's hex-encoded
    OK/TIMEOUT/ERROR envelope), so this reuses that EXACT response format -
    net.js's existing parseEnvelope() parses it unmodified, no new parsing
    code needed on the JS side. Requests take timeout_ms as a query param
    and the payload hex as the raw POST body - nothing to parse structurally
    on either side.

    The /op/* endpoints (compile/flash job control, see CompileJob above)
    are a second, separate plain-text envelope - not this same OK/replies
    shape, since a job's status doesn't fit "N hex-encoded reply payloads".
    See _job_envelope() and _handle_op_output()'s own comments.
    """

    protocol_version = "HTTP/1.1"

    def _envelope(self, code, status, replies=None, message=None):
        if status == "OK":
            lines = ["OK", str(len(replies or []))] + [r.hex() for r in (replies or [])]
        else:
            lines = [status, message or ""]
        body = ("\r\n".join(lines) + "\r\n").encode("ascii")
        self.send_response(code)
        self.send_header("Content-Type", "text/plain; charset=us-ascii")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(body)

    def _query_param(self, name, default=None):
        query = urllib.parse.urlsplit(self.path).query
        params = urllib.parse.parse_qs(query)
        values = params.get(name)
        return values[0] if values else default

    def _read_body_hex(self):
        length = int(self.headers.get("Content-Length", 0) or 0)
        raw = self.rfile.read(length) if length else b""
        text = raw.decode("ascii").strip()
        return bytes.fromhex(text) if text else b""

    # status is a short word (OK/ERR/...), message is arbitrary text (a
    # job's final result, an error) hex-encoded the same way UDP/TCP replies
    # already are above - see this class's own docstring on why not JSON.
    def _job_envelope(self, code, status, message):
        text = status + "\r\n" + (message or "").encode("utf-8").hex() + "\r\n"
        body = text.encode("ascii")
        self.send_response(code)
        self.send_header("Content-Type", "text/plain; charset=us-ascii")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        path = urllib.parse.urlsplit(self.path).path
        if path == "/health":
            body = b"OK"
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; charset=us-ascii")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()
            self.wfile.write(body)
            return
        if path == "/op/output":
            self._handle_op_output()
            return
        self._envelope(404, "ERROR", message="not found")

    def do_POST(self):
        path = urllib.parse.urlsplit(self.path).path
        try:
            if path == "/udp":
                self._handle_udp()
            elif path == "/tcp":
                self._handle_tcp()
            elif path == "/shutdown":
                self._handle_shutdown()
            elif path == "/op/compile":
                self._handle_op_start("compile")
            elif path == "/op/flash":
                self._handle_op_start("flash")
            elif path == "/op/stop":
                self._handle_op_stop()
            elif path == "/monitor/serial/connect":
                self._handle_monitor("serial", "connect")
            elif path == "/monitor/serial/disconnect":
                self._handle_monitor("serial", "disconnect")
            elif path == "/monitor/telnet/connect":
                self._handle_monitor("telnet", "connect")
            elif path == "/monitor/telnet/disconnect":
                self._handle_monitor("telnet", "disconnect")
            else:
                self._envelope(404, "ERROR", message="not found")
        except Exception as e:
            _debug_log(f"do_POST {path}: unhandled exception {e!r}")
            self._envelope(500, "ERROR", message=str(e))

    def _handle_udp(self):
        payload = self._read_body_hex()
        timeout_ms = int(self._query_param("timeout_ms", 300))
        # ip/port identify WHICH device this command targets (SmartTV vs
        # Diffuser - see ConsolePool's docstring for why that matters) -
        # default to the relay's own startup target for callers that don't
        # care (the CLI/REPL path never goes through here, but a bare
        # /udp?timeout_ms=... call without ip/port still does something
        # sensible instead of erroring).
        ip = self._query_param("ip") or self.server.default_ip
        port = int(self._query_param("port") or self.server.default_port)
        console = self.server.pool.get(ip, port)
        replies = console.capture_window(payload, timeout_ms)
        self._envelope(200, "OK", replies=replies)

    def _handle_tcp(self):
        payload = self._read_body_hex()
        idle_timeout_ms = int(self._query_param("timeout_ms", 1500))
        try:
            reply = self.server.telnet.send_line(payload, idle_timeout_ms)
        except (OSError, socket.timeout) as e:
            self._envelope(200, "ERROR", message=str(e))
            return
        if not reply:
            self._envelope(200, "TIMEOUT", message=f"no reply within {idle_timeout_ms}ms")
            return
        self._envelope(200, "OK", replies=[reply])

    def _handle_shutdown(self):
        # Called from LEDsTools.hta's onbeforeunload (see net.js) so the relay
        # doesn't outlive the HTA window - previously this process would keep
        # running invisibly forever once auto-launched, still holding its UDP
        # socket and the 8765 port, until someone found and killed it by hand.
        # server.shutdown() must run on a thread OTHER than the one running
        # serve_forever() (this handler's own thread qualifies - it's a
        # ThreadingHTTPServer) or it deadlocks waiting for itself; respond
        # first so the HTA's blocking XHR doesn't wait on the server actually
        # stopping.
        self._envelope(200, "OK", replies=[])
        threading.Thread(target=self.server.shutdown, daemon=True).start()

    def _handle_op_start(self, kind):
        # kind is "compile" or "flash" - which transport "flash" actually
        # uses (serial vs WiFi OTA) comes from BUILD_TARGETS[device]["mode"],
        # not a separate endpoint, so the HTA never needs to know or care
        # which one a given device uses (see ui.js's own Compile/Flash
        # buttons, which are per-action, not per-transport).
        #
        # "flash" always compiles first, THEN flashes - matches
        # _rmk_Compiler/FuZzAPP_FlashConsole.pyw's own _compile_then_flash()
        # exactly, not just for parity: WiFi OTA's flash_ota() *requires* a
        # fresh --export-binaries compile to already exist (it reads the
        # .bin compile() just produced - see compiler.py's own
        # _compute_binary_path()/flash_ota() docstring), so a bare "flash
        # whatever was last compiled, whenever that was" would silently
        # ship stale firmware, or fail outright the first time nothing's
        # been compiled yet this session at all.
        device = self._query_param("device")
        _debug_log(f"_handle_op_start: kind={kind} device={device}")
        target = BUILD_TARGETS.get(device)
        if not target:
            self._job_envelope(400, "ERR", f"unknown device: {device}")
            return

        sketch_path = os.path.normpath(target["sketch"])
        fqbn = target["fqbn"]
        compiler = self.server.compiler

        if kind == "compile":
            fn = lambda cb: compiler.compile(sketch_path, fqbn, cb)
        elif target["mode"] == "serial":
            port = _first_serial_port()
            if not port:
                self._job_envelope(200, "ERR", "No serial port detected - plug the board in and try again.")
                return
            fn = lambda cb: _compile_then_flash_serial(compiler, sketch_path, fqbn, port, self.server.monitor, cb)
        else:
            password = _load_ota_password()
            fn = lambda cb: _compile_then_flash_ota(compiler, sketch_path, fqbn, target["ip"], target["ota_port"], password, self.server.monitor, cb)

        started = self.server.compile_job.start(kind, device, fn)
        _debug_log(f"_handle_op_start: started={started}")
        if not started:
            self._job_envelope(200, "ERR", "A compile/flash job is already running.")
            return
        self._job_envelope(200, "OK", "")

    def _handle_op_stop(self):
        job = self.server.compile_job
        was_running = job.running
        stopped = job.stop()
        if stopped:
            msg = "stopped"
        elif was_running:
            msg = "stop requested"   # hit the race window - CompileJob.stop() is retrying in the background
        else:
            msg = "nothing was running"
        _debug_log(f"_handle_op_stop: was_running={was_running} stopped={stopped} -> {msg}")
        self._job_envelope(200, "OK", msg)

    def _handle_monitor(self, kind, action):
        monitor = self.server.monitor
        if kind == "serial":
            ok, msg = monitor.connect_serial() if action == "connect" else monitor.disconnect_serial()
        else:
            ok, msg = monitor.connect_telnet() if action == "connect" else monitor.disconnect_telnet()
        _debug_log(f"_handle_monitor: kind={kind} action={action} ok={ok} msg={msg!r}")
        self._job_envelope(200, "OK" if ok else "ERR", msg)

    # Polled every ~250ms from the HTA (see ui.js's compiler poll loop) -
    # since=<lastSeq> so only lines the caller hasn't already seen come
    # back, keeping each response small regardless of how long the job's
    # been running. Wire format (all hex-encoded text per this file's
    # RelayHandler docstring):
    #   RUNNING|IDLE
    #   <op_kind: compile|flash|->
    #   <phase: core_install|compile|flash|flash_ota|-  (what's ACTUALLY
    #     executing right now - "flash" runs compile first, so op_kind
    #     "flash" reports phase "compile" during that sub-phase, same as a
    #     bare compile job would; see CompileJob.snapshot()'s own comment)>
    #   <device: smarttv|diffuser|->
    #   <progress: -1 or 0-100>
    #   <final: OK|ERR|->
    #   <final message, hex>
    #   <new line count N>
    #   N times: <kind: info|ok|err>\r\n<message, hex>
    #   <last_seq - the new "since" cursor for the caller's next poll>
    def _handle_op_output(self):
        since = int(self._query_param("since", 0))
        snap = self.server.compile_job.snapshot(since)
        lines = [
            "RUNNING" if snap["running"] else "IDLE",
            snap["op_kind"] or "-",
            snap["phase"] or "-",
            snap["device"] or "-",
            str(snap["progress"]),
        ]
        if snap["final"]:
            ok, msg = snap["final"]
            lines.append("OK" if ok else "ERR")
            lines.append(msg.encode("utf-8").hex())
        else:
            lines.append("-")
            lines.append("")
        lines.append(str(len(snap["lines"])))
        for l in snap["lines"]:
            lines.append(l["kind"])
            lines.append(l["message"].encode("utf-8").hex())
        lines.append(str(snap["last_seq"]))
        body = ("\r\n".join(lines) + "\r\n").encode("ascii")
        self.send_response(200)
        self.send_header("Content-Type", "text/plain; charset=us-ascii")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, fmt, *args):
        pass   # keep the relay's own console quiet - Console._read_loop already prints traffic


_WATCHDOG_INTERVAL_S = 5


def _watchdog_loop(server):
    """Self-terminates this relay once mshta.exe (the HTA host) is no
    longer running at all - defense in depth for net.js's own
    beforeunload -> POST /shutdown, which its own comment already flags as
    best-effort: a synchronous XHR fired from beforeunload isn't guaranteed
    to complete before mshta.exe actually tears the window down in this
    engine, so a close that races that XHR leaves this process - and
    whatever Serial/Telnet MonitorManager connection it still has open -
    running invisibly forever. Confirmed live: exactly this, reported as
    "close the app, reopen it, telnet is still connected".

    Checking system-wide for ANY mshta.exe, not this relay's specific
    parent PID, is coarser than a true parent-watch, but WSH/HTA has no
    simple way to hand this process its own launcher's PID in the first
    place. For a single-user personal tool the only realistic downside is
    over-triggering if some OTHER, unrelated mshta app happens to be
    running at the same time - an acceptable trade for a relay that
    reliably cleans itself up instead of surviving every ungraceful close."""
    while True:
        time.sleep(_WATCHDOG_INTERVAL_S)
        try:
            result = subprocess.run(
                ["tasklist", "/FI", "IMAGENAME eq mshta.exe", "/NH"],
                capture_output=True, text=True, timeout=5,
                creationflags=subprocess.CREATE_NO_WINDOW,
            )
            if "mshta.exe" not in result.stdout.lower():
                _debug_log("_watchdog_loop: no mshta.exe running - shutting down")
                server.shutdown()
                return
        except Exception as e:
            _debug_log(f"_watchdog_loop: check failed: {e!r}")


def run_relay(pool, telnet, host, port, default_ip, default_port):
    # A status file left over from a PREVIOUS relay process (net.js's
    # beforeunload -> POST /shutdown didn't fire or didn't land, the process
    # was force-killed, the machine slept mid-close, ...) would otherwise
    # keep reporting that old process's entire job/connection history to a
    # client that hasn't sent this fresh process a single request yet -
    # confirmed live: reopening the HTA against a relay that outlived the
    # last session dumped that whole old buffer into the console as if it
    # had just happened. Every CompileJob/MonitorManager created below
    # starts with nothing running/connected, so the file should say exactly
    # that from byte one - deleting any stale one here (best-effort; each
    # class writes its own fresh file on its first real state change either
    # way) makes a fresh process self-correcting regardless of how the
    # previous one went away.
    for _path in (COMPILER_STATUS_PATH, MONITOR_STATUS_PATH):
        try:
            os.remove(_path)
        except OSError:
            pass
    server = ThreadingHTTPServer((host, port), RelayHandler)
    server.pool = pool
    server.telnet = telnet
    server.default_ip = default_ip
    server.default_port = default_port
    # One shared ArduinoCompiler/CompileJob for the process's whole
    # lifetime, not per-request - a compile/flash job spans many HTTP polls
    # (see CompileJob's own docstring), and there's only ever one job at a
    # time regardless of which device it's for. Cheap to create even if
    # compile/flash is never used this session (no subprocess spawned yet).
    server.compiler = ArduinoCompiler(_default_arduino_cli_path())
    server.compile_job = CompileJob(server.compiler)
    # `telnet` (server.telnet, above) is the SmartTV's own persistent link -
    # already spoken for by /tcp's raw-send transport. The monitor's
    # "Connect Telnet" button is for watching the DIFFUSER's console
    # instead (matches "Serial = SmartTV, Telnet = Diffuser" - the same
    # split _rmk_Compiler/FuZzAPP_FlashConsole.pyw's own Device list uses),
    # so it needs its own, separate TelnetLink rather than sharing the
    # SmartTV's - confirmed live: reusing server.telnet here was streaming
    # the SmartTV's own profiling/debug dump under a "[TELNET]" tag that
    # read as if it came from the Diffuser. Unlike the SmartTV, the
    # Diffuser's telnet server needs no SET_TELNET_ENABLE-style precondition
    # - Wifi.cpp's finishWifiConnect() starts it unconditionally as soon as
    # WiFi comes up, so a plain connect() is all this needs.
    diffuser_telnet = TelnetLink(BUILD_TARGETS["diffuser"]["ip"], DEFAULT_TELNET_PORT)
    server.monitor = MonitorManager(diffuser_telnet)
    threading.Thread(target=_watchdog_loop, args=(server,), daemon=True).start()
    print(f"Relay listening on http://{host}:{port}  (POST /udp?ip=..&port=.. , POST /tcp, "
          f"POST /op/compile?device=.. , POST /op/flash?device=.. , POST /op/stop, GET /op/output?since=.. , "
          f"POST /monitor/serial/connect|disconnect, POST /monitor/telnet/connect|disconnect, "
          f"POST /shutdown, GET /health)")
    _debug_log(f"--- relay started, listening on {host}:{port}, arduino-cli={server.compiler.arduino_cli_path} ---")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.shutdown()


def print_help(proto, name=None):
    if name:
        entry = proto.by_name.get(name.upper())
        if not entry:
            print(f"unknown command {name!r}")
            return
        fields = ", ".join(f"{f['name']}:{f['type']}" for f in entry["fields"]) or "(no fields)"
        print(f"{name}  [ack={entry['ack']}]  {fields}")
        return
    print("Commands (opcode name + positional fields, see 'help <name>'):")
    for n in proto.cmd_names():
        e = proto.by_name[n]
        fields = ",".join(f["name"] for f in e["fields"])
        print(f"  {n:<28s} {fields}")
    print("\nPresets: select all | select tv | select hb | select none")
    print("Other:   raw <hex>   |   help <name>   |   quit")


def dispatch_line(console, proto, line):
    line = line.strip()
    if not line or line.startswith("#"):
        return True
    parts = line.split()
    cmd, args = parts[0].lower(), parts[1:]

    if cmd in ("quit", "exit"):
        return False
    if cmd == "help":
        print_help(proto, args[0] if args else None)
        return True
    if cmd == "raw":
        console.send_raw(args[0])
        return True
    if cmd == "select" and args and args[0].lower() in LED_SELECTION_PRESETS:
        mask = LED_SELECTION_PRESETS[args[0].lower()]
        console.send("LED_SET_SELECTION", [mask.hex()])
        return True

    # Case-insensitive opcode lookup by friendly or exact name.
    entry = proto.by_name.get(cmd.upper())
    if entry is None:
        print(f"unknown command {cmd!r} - try 'help'")
        return True
    try:
        console.send(entry["name"], args)
    except ValueError as e:
        print(f"error: {e}")
    return True


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--ip", default=DEFAULT_IP, help=f"SmartTV IP (default {DEFAULT_IP})")
    ap.add_argument("--port", type=int, default=DEFAULT_PORT, help=f"UDP port (default {DEFAULT_PORT})")
    ap.add_argument("-c", "--command", action="append", default=[], help="run one command then continue (repeatable)")
    ap.add_argument("--script", help="file of commands to run, one per line, before the REPL")
    ap.add_argument("--exit-after", action="store_true", help="exit after -c/--script commands instead of entering the REPL")
    ap.add_argument("--no-hello", action="store_true", help="skip the initial HELLO (don't claim ActiveProtocol)")
    ap.add_argument("--serve", action="store_true", help="run the HTTP relay for LEDsTools.hta instead of the REPL")
    ap.add_argument("--serve-port", type=int, default=DEFAULT_RELAY_PORT, help=f"relay HTTP port (default {DEFAULT_RELAY_PORT})")
    ap.add_argument("--telnet-port", type=int, default=DEFAULT_TELNET_PORT, help=f"Telnet console port (default {DEFAULT_TELNET_PORT})")
    args = ap.parse_args()

    proto = Protocol(PROTOCOL_JSON_PATH)
    pool = ConsolePool(proto)
    console = pool.get(args.ip, args.port)   # the default/CLI target - relay mode adds more targets (e.g. the Diffuser) lazily as they're requested
    console.quiet = args.serve   # relay mode: HTA does its own frame decoding/display
    print(f"UDP console -> {args.ip}:{args.port}  (protocol_table.json v{proto.version})")

    if not args.no_hello:
        dispatch_line(console, proto, "HELLO 1")
        time.sleep(0.2)   # let the HELLO burst (settings/status/etc.) land before more output interleaves

    if args.serve:
        telnet = TelnetLink(args.ip, args.telnet_port)
        run_relay(pool, telnet, "127.0.0.1", args.serve_port, args.ip, args.port)
        console.stop()
        return

    for line in args.command:
        dispatch_line(console, proto, line)

    if args.script:
        with open(args.script, "r", encoding="utf-8") as f:
            for line in f:
                if not dispatch_line(console, proto, line):
                    break

    if args.exit_after:
        deadline = time.monotonic() + 2.0   # drain in-flight ACKs/telemetry before closing
        while console._outstanding and time.monotonic() < deadline:
            time.sleep(0.05)
        time.sleep(0.2)   # grace period for any trailing telemetry with no ACK to wait on
        console.stop()
        return

    print("Ready. Type 'help' for commands, 'quit' to exit.")
    try:
        while True:
            try:
                line = input("> ")
            except EOFError:
                break
            if not dispatch_line(console, proto, line):
                break
    except KeyboardInterrupt:
        pass
    finally:
        console.stop()


if __name__ == "__main__":
    main()
