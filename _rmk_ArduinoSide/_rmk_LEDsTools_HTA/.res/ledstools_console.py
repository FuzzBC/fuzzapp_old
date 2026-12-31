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

File: ledstools_console.py
Description: Dual-purpose tool - an interactive/scriptable UDP console
             for the SmartTV firmware (Console/Protocol/build_command/
             dispatch_line), and (via --serve) a local HTTP relay
             (RelayHandler/ConsolePool/TelnetLink/MonitorManager/
             CompileJob) that gives LEDsTools.hta a socket API and
             compile/flash job control it otherwise has no way to reach
             from mshta/JScript.
Author: FuzzBC
Date: 2026-08-27
"""

import argparse                                                         # CLI argument parsing for the REPL/script/relay modes
import codecs                                                           # incremental UTF-8 decoding for the Telnet monitor
import json                                                             # loads protocol_table.json
import os                                                                # path/env/file handling
import re                                                                # OTA password extraction, progress-percentage parsing
import socket                                                           # UDP console socket, Telnet TCP sockets
import subprocess                                                       # the watchdog's tasklist check
import sys                                                               # (imported for parity with argparse's own usage; not directly referenced)
import tempfile                                                         # locates %TEMP% for the status/debug-log files
import threading                                                        # background reader/poll/watchdog threads
import time                                                              # timestamps, sleeps, deadlines
import urllib.parse                                                     # query-string parsing for the HTTP relay
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer    # the relay's own tiny HTTP server

import serial.tools.list_ports                                          # auto-detects the SmartTV's serial port for flashing/monitoring

from compiler import ArduinoCompiler                                    # local copy of the compile/flash backend
from network import SerialConnection                                    # local copy of the serial-monitor transport

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))                # this script's own directory
# This script lives in LEDsTools.hta's .res folder (net.js launches it from
# there - see tryLaunchRelay()), so _rmk_Shared is two levels up, not one.
PROTOCOL_JSON_PATH = os.path.join(SCRIPT_DIR, "..", "..", "_rmk_Shared", "protocol_table.json") # the single source-of-truth protocol table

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
COMPILER_STATUS_PATH = os.path.join(tempfile.gettempdir(), "ledstools_compiler_status.txt") # on-disk compile/flash job status dump

# MonitorManager's own status dump (live Serial/Telnet console monitor
# connect state + buffered lines) - same %TEMP%/FileSystemObject-polling
# reasoning as COMPILER_STATUS_PATH just above, see that constant's comment.
MONITOR_STATUS_PATH = os.path.join(tempfile.gettempdir(), "ledstools_monitor_status.txt") # on-disk live-monitor status dump

# Last supply reading (TELEM_POWER) plus the time of the last valid frame from
# the SmartTV - same %TEMP%/FileSystemObject-polling reasoning as above. The
# board sends both on its own, outside any /udp request's reply window, so
# this is how the SmartTV hero's Supply value stays live (see Console._note_power()).
POWER_STATUS_PATH = os.path.join(tempfile.gettempdir(), "ledstools_power_status.txt") # on-disk supply-reading dump
# The last samples of the supply stability test (TELEM_POWER_TEST), one per
# line: epoch ms, state, level, reason, diffuser, mV, mA, status.
POWER_TEST_PATH = os.path.join(tempfile.gettempdir(), "ledstools_power_test.txt") # read by net.js's powerTestSamples()
POWER_TEST_KEEP = 40                                                    # samples kept in the file, 20 s
OP_TELEM_POWER_TEST = 0x3E                                              # protocol_table.json's TELEM_POWER_TEST code
OP_TELEM_POWER = 0x3C                                                   # protocol_table.json's TELEM_POWER code
POWER_SILENCE_S = 31.0                                                  # board silent this long: forget the old reading (ui.js's SUPPLY_FRESH_MS)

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
_SERIAL_RECONNECT_BUDGET_S = 5                                          # total time budget for the post-flash serial reconnect
_SERIAL_RECONNECT_DELAY_S = 0.25                                        # delay between serial reconnect attempts
_TELNET_RECONNECT_BUDGET_S = 120                                        # total time budget for the post-flash telnet reconnect
_TELNET_RECONNECT_DELAY_S = 3.0                                         # delay between telnet reconnect attempts
_TELNET_RECONNECT_INITIAL_DELAY_S = 5.0                                 # cool-down before the very first telnet reconnect attempt

# Server-side half of a debug trail - net.js writes the client side to its
# own %TEMP%\ledstools_client_debug.log (see its debugLog()'s comment), so
# between the two, what the HTA did and what the relay did can both be read
# back after the fact from plain text, without needing screen access to
# reproduce a bug live. Append-only, wrapped in its own try/except - must
# never itself become a new way for something to hang or throw.
DEBUG_LOG_PATH = os.path.join(tempfile.gettempdir(), "ledstools_debug.log") # server-side debug trail file


def _debug_log(msg):
    """Appends a timestamped line to the server debug log file.

    Args:
        msg (str): the message to log.

    Returns:
        None: appends to DEBUG_LOG_PATH as a side effect; silently no-ops on failure.
    """
    try:                                                                # this must never itself be the thing that breaks
        with open(DEBUG_LOG_PATH, "a", encoding="utf-8") as f:        # open (or create) the log for appending
            f.write(f"{time.strftime('%H:%M:%S')} {msg}\n")           # write the timestamped line
    except OSError:                                                     # write failed for any reason
        pass                                                             # best-effort - logging must never crash the caller

# Compile/flash targets for the relay's /op/* endpoints (see CompileJob and
# RelayHandler._handle_op_start below) - the same two sketches/FQBNs
# _rmk_Compiler/FuZzAPP_FlashConsole.pyw's own hardcoded Device list uses,
# and the same values ui.js's COMPILER_INFO shows in the hero's right
# column, kept here instead of passed from the HTA since compiling needs
# real filesystem paths and arduino-cli invocation, not just display text.
BUILD_TARGETS = {                                                        # device key -> {sketch, fqbn, mode, ip/ota_port} for compile/flash
    "smarttv": {
        "sketch": os.path.join(SCRIPT_DIR, "..", "..", "_rmk_SmartTV_R4", "_rmk_SmartTV_R4.ino"), # SmartTV sketch path
        "fqbn": "arduino:renesas_uno:unor4wifi",                        # SmartTV board identifier
        "mode": "serial",                                                # flashed over USB serial
    },
    "diffuser": {
        "sketch": os.path.join(SCRIPT_DIR, "..", "..", "_rmk_Diffuser", "_rmk_Diffuser.ino"), # Diffuser sketch path
        "fqbn": "esp8266:esp8266:d1_mini",                              # Diffuser board identifier
        "mode": "ota",                                                   # flashed over WiFi OTA
        "ip": "192.168.1.203",                                          # Diffuser's fixed IP
        # 8266 is ArduinoOTA's default listen port - same note as
        # FuZzAPP_FlashConsole.pyw's own Device entry for this: NOT the
        # diffuser's 8439 UDP command port (see Globals.h DIF_UDP_PORT).
        "ota_port": 8266,                                                # OTA upload port, distinct from the diffuser's own UDP command port
    },
}


def _default_arduino_cli_path():
    """Same path _rmk_Compiler/FuZzAPP_FlashConsole.pyw hardcodes as its own
    default (the arduino-cli.exe bundled with the Arduino IDE install, not
    a standalone install on PATH - confirmed absent from PATH but present
    at this exact location, and what the desktop tool's own successful
    compiles have always used). Falls back to the bare "arduino-cli" (PATH
    lookup, ArduinoCompiler's own default) if that exact install path isn't
    there, e.g. a different Arduino IDE install location on another machine.

    Returns:
        str: the resolved arduino-cli path, or the bare command name as a fallback.
    """
    ide_path = r"C:\Program Files\Arduino IDE\resources\app\lib\backend\resources\arduino-cli.exe" # the Arduino IDE's own bundled install path
    return ide_path if os.path.isfile(ide_path) else "arduino-cli"     # use it if present, otherwise fall back to a bare PATH lookup


def _load_ota_password():
    """Read OTA_PASSWORD_VALUE out of the shared, gitignored
    _rmk_Shared/WiFiCredentials.h - same file the _rmk_Diffuser sketch itself
    reads its OTA password from, and the same regex
    _rmk_Compiler/FuZzAPP_FlashConsole.pyw's own _load_ota_password() uses,
    so the password lives in exactly one place. Returns None if that file
    hasn't been created yet (fresh clone before copying the .example).

    Returns:
        str|None: the OTA password string if found, None if the credentials file is missing or the value isn't present.
    """
    creds_path = os.path.join(SCRIPT_DIR, "..", "..", "_rmk_Shared", "WiFiCredentials.h") # path to the shared credentials header
    try:                                                                # the file may not exist yet on a fresh clone
        with open(creds_path, "r", encoding="utf-8") as f:             # open the credentials header for reading
            text = f.read()                                             # read its full contents
    except OSError:                                                     # file missing/unreadable
        return None                                                     # report no password available
    m = re.search(r'OTA_PASSWORD_VALUE\s+"([^"]*)"', text)             # find the #define's quoted string value
    return m.group(1) if m else None                                   # return the captured password, or None if the pattern wasn't found


def _first_serial_port():
    """Auto-detect the SmartTV's serial port the same way
    FuZzAPP_FlashConsole.pyw defaults its own flash_port_var (first entry
    from serial.tools.list_ports.comports()) - there's no per-device
    configured port to fall back to on this side.

    Returns:
        str|None: the first detected serial port's device name, or None if none are detected.
    """
    ports = serial.tools.list_ports.comports()                         # every currently-enumerated serial port
    return ports[0].device if ports else None                          # use the first one, or None if there aren't any


# Compile-then-flash, matching _rmk_Compiler/FuZzAPP_FlashConsole.pyw's own
# _compile_then_flash_body() exactly: compile first, bail out without
# flashing if that fails, otherwise flash with the SAME callback (so both
# phases land in the one CompileJob buffer/console, not two separate runs).
# ArduinoCompiler.current_operation naturally tells the difference to
# callers (see CompileJob.snapshot()'s "phase" field) - it's "compile" (or
# "core_install") during the first call below, then "flash"/"flash_ota"
# once the second one starts, with no extra bookkeeping needed here.
def _compile_then_flash_serial(compiler, sketch_path, fqbn, port, monitor, cb):
    """Compiles then flashes over serial, suspending monitor.

    Args:
        compiler (ArduinoCompiler): the shared compiler instance.
        sketch_path (str): path to the sketch to compile.
        fqbn (str): fully-qualified board name.
        port (str): serial port to upload over.
        monitor (MonitorManager): the live-monitor manager, suspended for the flash.
        cb (callable): the CompileJob callback, threaded through both phases.

    Returns:
        tuple[bool, str]: (ok, message) from the flash step (or the compile step, if it failed first).
    """
    ok, msg = compiler.compile(sketch_path, fqbn, cb)                  # compile first - flashing a stale/missing binary would be pointless
    if not ok:                                                          # compile failed
        return ok, msg                                                  # don't attempt to flash a failed build
    # A live serial monitor holds the exact COM port arduino-cli needs
    # exclusive access to upload over - matches
    # FuZzAPP_FlashConsole.pyw's own _suspend_console_connection()/
    # _resume_console_connection() around a flash, see MonitorManager's
    # docstring. finally: so a flash that throws still gets the monitor
    # back rather than leaving it silently disconnected.
    resume = monitor.suspend_for_flash("smarttv", cb)                  # free the COM port if a monitor is holding it
    try:                                                                # ensure the monitor is always resumed, even if flash() raises
        return compiler.flash(sketch_path, port, fqbn, cb)             # perform the serial upload
    finally:
        monitor.resume_after_flash(resume, cb)                         # reconnect whatever was suspended, in the background


def _compile_then_flash_ota(compiler, sketch_path, fqbn, ip, ota_port, password, monitor, cb):
    """Compiles then flashes via WiFi OTA.

    Args:
        compiler (ArduinoCompiler): the shared compiler instance.
        sketch_path (str): path to the sketch to compile.
        fqbn (str): fully-qualified board name.
        ip (str): target device's IP address.
        ota_port (int): OTA UDP port the device is listening on.
        password (str|None): OTA password, if the device requires one.
        monitor (MonitorManager): the live-monitor manager, suspended for the flash.
        cb (callable): the CompileJob callback, threaded through both phases.

    Returns:
        tuple[bool, str]: (ok, message) from the flash step (or the compile step, if it failed first).
    """
    ok, msg = compiler.compile(sketch_path, fqbn, cb)                  # compile first - WiFi OTA requires a fresh --export-binaries build
    if not ok:                                                          # compile failed
        return ok, msg                                                  # don't attempt to flash a failed build
    resume = monitor.suspend_for_flash("diffuser", cb)                 # free the diffuser's telnet slot if a monitor is holding it
    try:                                                                # ensure the monitor is always resumed, even if flash_ota() raises
        return compiler.flash_ota(sketch_path, ip, ota_port, fqbn, cb, password) # perform the OTA upload
    finally:
        monitor.resume_after_flash(resume, cb)                         # reconnect whatever was suspended, in the background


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
        """Initializes job buffer/state.

        Args:
            compiler (ArduinoCompiler): the shared compiler instance this job will drive.

        Returns:
            None.
        """
        self.compiler = compiler                                        # the shared ArduinoCompiler instance
        self._lock = threading.Lock()                                   # guards every field below against concurrent access
        self._lines = []     # [{"seq": int, "kind": "info"|"ok"|"err", "message": str}] # every output line produced so far
        self._seq = 0                                                    # rolling sequence number for output lines
        self.running = False                                            # true while a job is in progress
        self.op_kind = None  # "compile" | "flash"                     # which button/action started the current job
        self.device = None   # "smarttv" | "diffuser"                  # which device the current job targets
        self.progress = -1   # -1 = no percentage known right now (only WiFi OTA reports one) # 0-100 progress estimate, or -1 if unknown
        self.final = None    # (ok: bool, message: str) once the job finishes # the job's final result, once it completes

    def start(self, op_kind, device, fn):
        """Starts a background compile/flash job.
        fn(callback) -> (ok, message), run on a background thread.
        Returns False (and starts nothing) if a job is already running.

        Args:
            op_kind (str): 'compile' or 'flash'.
            device (str): 'smarttv' or 'diffuser'.
            fn (callable): fn(callback) -> (ok, message), the actual work to run.

        Returns:
            bool: True if the job was accepted and started, False if one was already running.
        """
        with self._lock:                                                # guard the running-check-and-set against a race
            if self.running:                                            # a job is already in progress
                return False                                             # refuse to start a second, overlapping one
            self.running = True                                         # mark this job as now running
            self.op_kind = op_kind                                      # record which action started it
            self.device = device                                        # record which device it targets
            self.progress = -1                                          # no percentage known yet
            self.final = None                                           # no result yet
            self._lines = []                                            # fresh job - clear any previous output
            self._seq = 0                                                # reset the output-line sequence counter
        self._write_status_file()                                       # publish the freshly-started state immediately

        def callback(status, message):
            """Nested callback records job progress/lines.

            Args:
                status (str): one of "start"/"success"/"error"/"output"/"progress"/"progress_only".
                message (str): the associated message/line text.

            Returns:
                None: updates this job's buffered state and writes the status file as a side effect.
            """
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
            with self._lock:                                            # guard every state update in this callback
                if status == "progress_only":                          # a line carrying a percentage, not meant for the log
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
                    match = re.search(r'(\d+)\s*%', message)            # find the numeric percentage
                    if match:                                            # found one
                        self.progress = int(match.group(1))            # adopt it directly
                elif status == "progress":                              # a heartbeat tick with an elapsed-time estimate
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
                    match = re.search(r'(\d+)s elapsed', message)      # extract the elapsed-seconds figure
                    if match:                                            # found one
                        elapsed = int(match.group(1))                   # elapsed seconds so far
                        if message.startswith(("Flash:", "WiFi OTA:")): # a flash/OTA operation
                            reference_seconds = 30                       # tuned reference duration for this operation type
                        elif message.startswith("Compilation:"):        # a compile operation
                            reference_seconds = 60                       # tuned reference duration for this operation type
                        else:                                            # anything else (core/platform install)
                            reference_seconds = 300  # core/platform install: can be slow # a much longer reference duration
                        self.progress = min(95, int(elapsed / reference_seconds * 100)) # cap below 100% until a real success arrives
                else:                                                    # a real output/start/success/error line
                    self._seq += 1                                       # advance the output-line sequence counter
                    kind = "ok" if status == "success" else "err" if status == "error" else "info" # classify this line's kind
                    if status == "success":                              # the job succeeded
                        self.progress = 100                              # snap progress to full
                    elif status == "error":                              # the job failed
                        self.progress = 0                                # reset progress
                    self._lines.append({"seq": self._seq, "kind": kind, "message": message}) # record the line
            self._write_status_file()                                   # publish the updated state after releasing the lock

        def runner():
            """Background thread running the job function.

            Returns:
                None: runs fn(callback), records the final result, and writes the status file as a side effect.
            """
            try:                                                        # fn() itself could raise unexpectedly
                ok, message = fn(callback)                              # run the actual compile/flash work
            except Exception as e:                                      # something unexpected blew up mid-job
                ok, message = False, f"Error: {e}"                     # treat it as a failure
                callback("error", message)                              # surface it through the normal callback path too
            with self._lock:                                            # guard the final-state update
                self.running = False                                    # the job is no longer running
                self.final = (ok, message)                              # record the final result
            self._write_status_file()                                   # publish the finished state
            _debug_log(f"CompileJob.runner: op_kind={op_kind} device={device} ok={ok} message={message!r}") # trace the completion

        threading.Thread(target=runner, daemon=True).start()            # run the job on a background thread, never blocking the caller
        return True                                                     # report that the job was accepted

    def _write_status_file(self):
        """Atomically writes job status to disk.
        Dumps the FULL current state (every line, with its seq number,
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
        they always are here (same folder).

        Returns:
            None: writes COMPILER_STATUS_PATH as a side effect; silently no-ops on failure.
        """
        with self._lock:                                                # snapshot every field consistently
            lines = [                                                   # the fixed-shape header portion of the status file
                "RUNNING" if self.running else "IDLE",                 # overall running state
                self.op_kind or "-",                                    # which action started the job, or '-'
                self.compiler.current_operation or "-",                # what's ACTUALLY executing right now, or '-'
                self.device or "-",                                     # which device this job targets, or '-'
                str(self.progress),                                     # current progress estimate
            ]
            if self.final:                                              # the job has a final result
                ok, msg = self.final                                    # unpack it
                lines.append("OK" if ok else "ERR")                    # final status keyword
                lines.append(msg.encode("utf-8").hex())                # hex-encoded final message
            else:                                                       # no final result yet
                lines.append("-")                                       # placeholder status
                lines.append("")                                        # placeholder message
            lines.append(str(len(self._lines)))                        # number of buffered output lines
            for l in self._lines:                                       # walk every buffered line
                lines.append(str(l["seq"]))                             # its sequence number
                lines.append(l["kind"])                                 # its kind tag
                lines.append(l["message"].encode("utf-8").hex())       # its hex-encoded message
            text = "\r\n".join(lines) + "\r\n"                         # assemble the full CRLF-joined file content
        try:                                                            # the write itself can fail (disk full, permissions)
            part_path = COMPILER_STATUS_PATH + ".part"                 # temp path written first, then renamed into place atomically
            # newline="" disables Python's own universal-newline translation -
            # without it, "w" mode on Windows doubles every \r in the \r\n we
            # already join lines with (each \n gets translated to \r\n too,
            # producing \r\r\n), which left a stray trailing \r on every
            # top-level field after net.js splits the file on \n - "RUNNING"
            # read back as "RUNNING\r", never equal to the literal compared
            # against, so the client always saw running=false regardless of
            # the job's real state. Confirmed live via cscript against the
            # actual file on disk.
            with open(part_path, "w", encoding="ascii", newline="") as f: # write as ASCII with no newline translation
                f.write(text)                                           # write the full status content
            os.replace(part_path, COMPILER_STATUS_PATH)                # atomic rename - the poller never sees a half-written file
        except OSError:
            pass  # best-effort - a missed update just means the next one (moments later) catches up

    def stop(self):
        """Best-effort stop of running job, retries in background.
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
        distinguishes those via self.running right after calling this.

        Returns:
            bool: True if something was terminated on this exact call, False otherwise.
        """
        if self.compiler.stop():                                        # something was actually running and got terminated
            return True                                                 # report immediate success
        if not self.running:                                            # nothing was running at all
            return False                                                 # nothing to do
        threading.Thread(target=self._retry_stop, daemon=True).start() # a job is running but not stoppable yet - retry in the background
        return False                                                     # report that this exact call didn't stop anything

    def _retry_stop(self):
        """Background retry loop for stopping a job.

        Returns:
            None: keeps attempting compiler.stop() until it succeeds or the retry budget expires.
        """
        deadline = time.monotonic() + 5.0                               # give up trying after 5 seconds
        while self.running and time.monotonic() < deadline:            # keep trying while the job is still running and time remains
            time.sleep(0.15)                                            # brief pause between attempts
            if self.compiler.stop():                                    # this attempt succeeded
                return                                                  # done

    def snapshot(self, since):
        """Returns job state + new lines since a seq cursor.

        Args:
            since (int): only lines with seq greater than this are included.

        Returns:
            dict: {running, op_kind, device, phase, progress, final, lines, last_seq}.
        """
        with self._lock:                                                # snapshot every field consistently
            new_lines = [l for l in self._lines if l["seq"] > since]   # only lines newer than the caller's cursor
            last_seq = new_lines[-1]["seq"] if new_lines else since    # new cursor for the caller's next poll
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
                "phase": self.compiler.current_operation,               # what's actually executing right now
                "progress": self.progress, "final": self.final,
                "lines": new_lines, "last_seq": last_seq,
            }

DEFAULT_IP = "192.168.1.202"                                             # SmartTV's default IP
DEFAULT_PORT = 8472                                                       # SmartTV's default UDP port
DEFAULT_TELNET_PORT = 23                                                  # standard Telnet console port
DEFAULT_RELAY_PORT = 8765                                                 # the relay's own fixed local HTTP port

LIVENESS_PING_BYTE = 0x05                                                 # byte value the firmware sends as a liveness ping
LIVENESS_PONG_BYTE = 0x06                                                 # byte value this tool echoes back as a liveness reply

MAGIC = 0xF2                                                              # first byte of every valid v1 frame
FLAG_ACK_REQ = 1 << 0                                                     # frame flag: sender requests an ACK
FLAG_IS_ACK = 1 << 1                                                      # frame flag: this frame IS an ACK reply
FLAG_IS_TELEMETRY = 1 << 2                                                # frame flag: this frame carries telemetry, not a command

LEVEL_NAMES = ["ERR", "WRN", "INF", "DBG", "SEC", "GAP"]                # LOG payload's level(u8) -> short display name
SOURCE_NAMES = ["SYS", "NET", "RTC", "EE", "APP", "LED", "TV", "MOTION", # LOG payload's source(u8) -> short display name
                "LUX", "DIF", "UDPRAW", "AMBIENT", "BME", "TASK", "HB", "TEST"]

LED_SELECTION_PRESETS = {                                                 # named LED_SET_SELECTION bitmask presets for the "select" REPL command
    # 8-byte bitmask, LSB-first byte order matching Globals.h's LED_START_I_*
    # layout (0-29 TV, 30-39 COM, 40-41 UCOM, 42-49 BED, 50-59 LAMP, 60 HB).
    "all":  bytes([0xFF] * 8),                                          # every LED selected
    "none": bytes([0x00] * 8),                                          # no LED selected
    "tv":   bytes([0xFF, 0xFF, 0xFF, 0x3F, 0x00, 0x00, 0x00, 0x00]),   # just the TV ring
    "hb":   bytes([0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x10]),   # just the HB slot
}


def crc8(data):
    """Dallas/Maxim CRC8, poly 0x31 (bit-reversed form) - matches
    Proto::Crc8() in protocol_opcodes.cpp exactly.

    Args:
        data (bytes): the bytes to checksum.

    Returns:
        int: the computed CRC8 checksum byte.
    """
    crc = 0                                                              # running checksum, starts at zero
    for b in data:                                                       # walk every input byte
        crc ^= b                                                         # fold this byte into the checksum
        for _ in range(8):                                                # process each of the 8 bits
            crc = (crc >> 1) ^ 0x8C if (crc & 1) else (crc >> 1)        # shift right, XOR the polynomial if the low bit was set
    return crc                                                           # report the final checksum


class Protocol:
    """Loads protocol_table.json once and exposes opcode lookups by name
    and by numeric code, plus ACK result names."""

    def __init__(self, path):
        """Loads protocol_table.json into lookup dicts.

        Args:
            path (str): path to protocol_table.json.

        Returns:
            None.
        """
        with open(path, "r", encoding="utf-8") as f:                   # open the source-of-truth JSON file
            table = json.load(f)                                        # parse its contents
        self.by_name = {}                                                # opcode name -> entry dict
        self.by_code = {}                                                # opcode numeric code -> entry dict
        for op in table["opcodes"]:                                      # walk every declared opcode
            code = int(op["code"], 16)                                  # parse the hex code string to an int
            entry = {"code": code, "name": op["name"], "dir": op["dir"], # build this opcode's lookup entry
                      "ack": op["ack"], "fields": op["fields"]}
            self.by_name[op["name"]] = entry                            # index by name
            self.by_code[code] = entry                                  # index by numeric code
        self.ack_results = {r["code"]: r["name"] for r in table["ack_results"]} # AckResult code -> name
        self.version = table.get("version", "?")                       # protocol table version, if present

    def cmd_names(self):
        """Returns sorted list of command opcode names.

        Returns:
            list[str]: every opcode name whose direction is 'cmd', sorted alphabetically.
        """
        return sorted(n for n, e in self.by_name.items() if e["dir"] == "cmd") # only opcodes this console can actually send


def pack_field(ftype, len_, token):
    """Encodes one command-line token into wire bytes for a single field.

    Args:
        ftype (str): the field's wire type ('u8'/'i8'/'u16'/'bytes'/'str'/'raw').
        len_ (int|None): expected byte length, for 'bytes' fields.
        token (str): the raw command-line token to encode.

    Returns:
        bytes: the encoded field bytes.

    Raises:
        ValueError: if the field type is unsupported, or a 'bytes' token doesn't match the expected length.
    """
    if ftype == "u8":                                                    # unsigned single byte
        return bytes([int(token) & 0xFF])                              # parse and mask to a byte
    if ftype == "i8":                                                    # signed single byte
        v = int(token)                                                   # parse the signed value
        return bytes([v & 0xFF])                                        # mask to a byte (two's-complement wraps correctly)
    if ftype == "u16":                                                   # unsigned two bytes
        v = int(token) & 0xFFFF                                         # parse and mask to 16 bits
        return bytes([(v >> 8) & 0xFF, v & 0xFF])                      # big-endian byte pair
    if ftype == "bytes":                                                 # fixed-length byte array
        raw = bytes.fromhex(token) if all(c in "0123456789abcdefABCDEF" for c in token) else token.encode() # hex if it looks like hex, else raw text
        if len_ and len(raw) != len_:                                   # a required length was declared and doesn't match
            raise ValueError(f"expected {len_} bytes, got {len(raw)}") # reject the mismatch
        return raw                                                       # hand back the encoded bytes
    if ftype in ("str",):                                                # variable-length text field
        return token.encode()                                           # UTF-8 encode the raw text
    if ftype == "raw":                                                   # already-hex-encoded raw bytes
        return bytes.fromhex(token)                                     # decode the hex directly
    raise ValueError(f"unsupported field type {ftype!r}")               # unrecognised field type - fail loudly


def build_command(proto, seq, name, args):
    """Builds one full frame (magic..crc8) for a named opcode + positional
    args matching that opcode's field list, per protocol_table.json.

    Args:
        proto (Protocol): the loaded protocol table.
        seq (int): sequence number for this frame.
        name (str): the opcode name to send.
        args (list[str]): positional field tokens, matching the opcode's field list.

    Returns:
        tuple[bytes, dict]: (the complete framed bytes, the opcode's table entry).

    Raises:
        ValueError: if the opcode is unknown, not a sendable 'cmd' opcode, or too few args were given.
    """
    entry = proto.by_name.get(name)                                     # look up the opcode by name
    if entry is None:                                                   # unrecognised opcode
        raise ValueError(f"unknown command {name!r} - try 'help'")     # fail with a helpful hint
    if entry["dir"] != "cmd":                                           # not something this console is allowed to send
        raise ValueError(f"{name} is a {entry['dir']} opcode, not something this console sends") # reject telemetry/reply opcodes

    payload = b""                                                        # accumulator for the encoded payload
    fields = entry["fields"]                                            # this opcode's declared field list
    if len(args) < len(fields):                                         # not enough tokens given for the required fields
        want = ", ".join(f"{f['name']}:{f['type']}" for f in fields)  # build a helpful "what's needed" summary
        raise ValueError(f"{name} needs {len(fields)} field(s): {want}") # reject with the field list
    for f, tok in zip(fields, args):                                    # walk each field alongside its corresponding token
        payload += pack_field(f["type"], f.get("len"), tok)            # encode and append this field's bytes

    flags = FLAG_ACK_REQ if entry["ack"] != "NONE" else 0               # request an ACK unless this opcode's tier is NONE
    opcode = entry["code"]                                               # this opcode's numeric code
    body = bytes([MAGIC, flags, seq & 0xFF, opcode]) + payload         # assemble the fixed header plus payload
    return body + bytes([crc8(body)]), entry                           # append the CRC8 checksum, return the frame and its table entry


class Console:
    def __init__(self, proto, ip, port):
        """Opens/binds UDP socket, initializes state.

        Args:
            proto (Protocol): the loaded protocol table.
            ip (str): target device's IP address.
            port (int): target device's UDP port.

        Returns:
            None.
        """
        self.proto = proto                                               # the loaded protocol table
        self.ip = ip                                                     # target device's IP
        self.port = port                                                 # target device's UDP port
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)   # the UDP socket used for this target
        self.sock.bind(("0.0.0.0", port))                               # bind to the same port the device replies to
        self.sock.connect((ip, port))                                   # "connect" a UDP socket - fixes the send/recv peer
        self._seq = (int(time.time()) % 200) + 1   # monotonic for the whole session, never resets # seeded sequence counter, avoids colliding with the firmware's dedup window
        self._seq_lock = threading.Lock()                               # guards _seq against concurrent increments
        self._outstanding = {}   # seq -> (opcode_name, sent_monotonic_time) # in-flight commands awaiting an ACK, for RTT/matching
        self._start = time.monotonic()                                  # reference time for this console's own timestamp column
        self._running = True                                            # true while the reader thread should keep looping
        self._reader = threading.Thread(target=self._read_loop, daemon=True) # background thread draining the socket
        # (monotonic_ts, raw_bytes) for every datagram received, oldest first,
        # capped in length - lets the HTTP relay's /udp handler correlate
        # "what arrived while THIS request was waiting" without needing a
        # dedicated recv() per request (see Console.capture_window()).
        self._raw_log = []                                               # rolling log of every received datagram
        self._raw_log_lock = threading.Lock()                           # guards _raw_log against concurrent access
        self._raw_log_max = 2000                                        # cap on how many datagrams to retain
        self._power = None                                               # last (millivolts, milliamps, status), or None if none since the link came up
        self._power_test = []                                            # lines of POWER_TEST_PATH, oldest first
        self._last_frame = 0.0                                           # monotonic time of the last valid frame, for _note_power()
        self.quiet = False   # relay mode sets this - skip per-frame printing # true when the relay owns display duties instead of this console

    def start(self):
        """Starts the receive thread.

        Returns:
            None.
        """
        self._reader.start()                                            # begin draining the socket in the background

    def stop(self):
        """Stops receiving and closes socket.

        Returns:
            None.
        """
        self._running = False                                          # signal the reader thread to stop
        try:                                                             # closing can raise if already in a bad state
            self.sock.close()                                            # release the socket
        except OSError:                                                  # ignore close errors - we're tearing down regardless
            pass

    def _next_seq(self):
        """Returns next wrapping sequence number.

        Returns:
            int: the next sequence number in [1,255], wrapping past 255 back to 1.
        """
        with self._seq_lock:                                            # guard the read-modify-write against concurrent callers
            self._seq = (self._seq % 255) + 1   # 0 reserved (telemetry uses seq=0) # advance and wrap, skipping the reserved value 0
            return self._seq                                             # hand back the new sequence number

    def _ts(self):
        """Formats elapsed time since start.

        Returns:
            str: elapsed seconds since this console started, formatted to 3 decimal places.
        """
        return f"{time.monotonic() - self._start:8.3f}"                # right-aligned, 3-decimal elapsed-seconds string

    def send(self, name, args):
        """Builds and sends a named command frame.

        Args:
            name (str): the opcode name to send.
            args (list[str]): positional field tokens for the opcode.

        Returns:
            None: sends the frame and prints a trace line as a side effect.
        """
        seq = self._next_seq()                                          # sequence number for this command
        frame, entry = build_command(self.proto, seq, name, args)      # assemble the complete frame
        self._outstanding[seq] = (entry["name"], time.monotonic())     # remember it for RTT/ACK matching
        self.sock.send(frame)                                           # send it on the wire
        print(f"[{self._ts()}] -> seq={seq:<3d} {entry['name']} {' '.join(args)}") # trace the send to stdout

    def send_raw(self, hex_str):
        """Sends an already-built hex frame.

        Args:
            hex_str (str): the hex-encoded frame bytes to send verbatim.

        Returns:
            None: sends the frame and prints a trace line as a side effect.
        """
        frame = bytes.fromhex(hex_str)                                  # decode the hex string to raw bytes
        self.sock.send(frame)                                           # send it on the wire, unmodified
        print(f"[{self._ts()}] -> raw {frame.hex()}")                  # trace the send to stdout

    def _read_loop(self):
        """Background thread receiving/logging/dispatching frames.

        Returns:
            None: pushes received datagrams onto self._raw_log and (unless quiet) prints them, until self._running goes False.
        """
        self.sock.settimeout(0.5)                                       # bounded receive so the loop can re-check self._running
        while self._running:                                            # loop until stopped
            try:                                                        # recv() can time out or fail on a closed socket
                data = self.sock.recv(2048)                             # block for the next datagram, up to the timeout
            except socket.timeout:                                       # nothing arrived within this window
                continue                                                 # loop back and check self._running again
            except ConnectionResetError:                                # Windows reports it here when the board is off its port, for example right after an upload
                continue                                                # the socket is still good - keep listening, or no answer ever arrives again
            except OSError:                                              # the socket was closed (stop() called)
                break                                                    # stop the receive loop
            with self._raw_log_lock:                                    # guard the rolling log against concurrent readers
                self._raw_log.append((time.monotonic(), data))         # record this datagram with its arrival time
                if len(self._raw_log) > self._raw_log_max:             # cap exceeded
                    del self._raw_log[:len(self._raw_log) - self._raw_log_max] # drop the oldest excess entries
            if self.quiet and self.port == DEFAULT_PORT:               # relay mode, SmartTV link only
                self._note_power(data)                                  # keep the supply status file current
            if not self.quiet:                                          # relay mode handles display itself
                self._handle_frame(data)                                # decode and print this frame

    def _note_power(self, data):
        """Publishes the supply reading and the time the board last spoke.

        Args:
            data (bytes): the raw received datagram.

        Returns:
            None: rewrites POWER_STATUS_PATH as a side effect (ignored on I/O failure).
        """
        if len(data) < 5 or data[0] != MAGIC or crc8(data[:-1]) != data[-1]: # not a valid frame
            return                                                       # proves nothing about the board
        if data[3] == OP_TELEM_POWER_TEST and len(data) >= 14:         # 4 header + 9 payload + 1 CRC bytes
            self._power_test.append("%d %d %d %d %d %d %d %d" % (int(time.time() * 1000), data[4], data[5], data[6], data[7],
                                    (data[8] << 8) | data[9], (data[10] << 8) | data[11], data[12])) # one line per sample
            del self._power_test[:-POWER_TEST_KEEP]                     # drop the oldest ones
            self._publish(POWER_TEST_PATH, "\r\n".join(self._power_test) + "\r\n") # hand them to the UI
        now = time.monotonic()                                          # arrival time of this frame
        silent = now - self._last_frame                                 # how long the board was quiet before it
        is_power = data[3] == OP_TELEM_POWER and len(data) >= 10       # 4 header + 5 payload + 1 CRC bytes
        if not is_power and silent < 1.0:                               # part of a burst, nothing new to say
            return                                                       # skip a pointless file write
        self._last_frame = now                                          # remember when the board last spoke
        if silent > POWER_SILENCE_S:                                    # the link was lost in between
            self._power = None                                          # never bring back the value from before that
        if is_power:                                                     # a fresh reading
            self._power = ((data[4] << 8) | data[5], (data[6] << 8) | data[7], data[8]) # mV, mA, status
        fields = self._power if self._power else ("-", "-", "-")       # dashes until a reading arrives
        text = "\r\n".join([str(int(time.time() * 1000))] + [str(v) for v in fields]) + "\r\n" # epoch ms, mV, mA, status
        self._publish(POWER_STATUS_PATH, text)                          # hand it to the UI

    @staticmethod
    def _publish(path, text):
        """Atomically replaces one small status file.

        Args:
            path (str): the file to replace.
            text (str): its new content, ASCII only.

        Returns:
            None: a failure is ignored, the next frame writes it again.
        """
        try:                                                             # file I/O can fail (locked file, disk full, etc.)
            part_path = path + ".part"                                 # write to a temp path first
            with open(part_path, "w", encoding="ascii", newline="") as f: # plain digits only
                f.write(text)                                            # write the whole file
            os.replace(part_path, path)                                # atomically publish it under the real name
        except OSError:                                                  # the UI may be reading it right now
            pass                                                         # best-effort - the next frame writes it again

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
        single command sent through the relay.

        Args:
            payload_bytes (bytes): the complete, already-framed bytes to send.
            timeout_ms (int): hard ceiling to wait, milliseconds.
            idle_ms (int): idle window after the last reply before exiting early.

        Returns:
            list[bytes]: every datagram received during the capture window.
        """
        start = time.monotonic()                                        # reference time for this capture window
        self.sock.send(payload_bytes)                                   # send the already-built frame
        deadline = start + (timeout_ms / 1000.0)                       # absolute hard ceiling
        idle_s = idle_ms / 1000.0                                       # idle window, in seconds
        last_activity = None                                             # timestamp of the most recent reply seen, or None
        while True:                                                      # poll until idle or the hard deadline
            now = time.monotonic()                                       # current time for this iteration
            if now >= deadline:                                          # hard ceiling reached
                break                                                     # stop waiting regardless of activity
            with self._raw_log_lock:                                    # guard the rolling log read
                newest = self._raw_log[-1][0] if self._raw_log else None # timestamp of the most recently received datagram overall
            if newest is not None and newest >= start and (last_activity is None or newest > last_activity): # a reply arrived during this window, newer than what we've seen
                last_activity = newest                                   # update the idle-window anchor
            if last_activity is not None and (now - last_activity) >= idle_s: # quiet for long enough since the last reply
                break                                                     # exit early - nothing more is coming
            time.sleep(0.005)                                            # brief poll delay
        end = time.monotonic()                                          # end of the capture window
        with self._raw_log_lock:                                        # guard the rolling log read
            return [d for (ts, d) in self._raw_log if start <= ts <= end] # every datagram that arrived within this exact window

    def _handle_frame(self, data):
        """Validates and prints one received frame.

        Args:
            data (bytes): the raw received datagram.

        Returns:
            None: prints a decoded/trace line to stdout as a side effect.
        """
        if len(data) < 5 or data[0] != MAGIC:                          # too short, or wrong magic byte
            print(f"[{self._ts()}] <- ??? {data.hex()} (bad magic/short frame)") # report the malformed frame
            return                                                       # nothing more to decode
        if crc8(data[:-1]) != data[-1]:                                # checksum mismatch
            print(f"[{self._ts()}] <- ??? {data.hex()} (CRC mismatch)") # report the corrupted frame
            return                                                       # nothing more to decode

        flags, seq, opcode = data[1], data[2], data[3]                 # decode the fixed header fields
        payload = data[4:-1]                                            # everything between the header and the trailing CRC byte
        entry = self.proto.by_code.get(opcode)                         # look up this opcode's table entry, if known
        opname = entry["name"] if entry else f"0x{opcode:02X}"        # human-readable name, or a raw hex fallback

        if opcode == 0x00:  # ACK
            result = payload[0] if payload else 0xFF                   # the AckResult byte, or a sentinel if the payload is empty
            result_name = self.proto.ack_results.get(result, f"?{result}") # human-readable result name, or a raw fallback
            src = self._outstanding.pop(seq, None)                     # find (and remove) the matching in-flight command, if any
            if src:                                                      # this ACK matches a command we sent
                rtt_ms = (time.monotonic() - src[1]) * 1000            # round-trip time in milliseconds
                print(f"[{self._ts()}] <- ACK  seq={seq:<3d} {src[0]:<24s} {result_name}  ({rtt_ms:.0f}ms)") # print with the matched command and RTT
            else:                                                        # no matching outstanding command (e.g. duplicate/late ACK)
                print(f"[{self._ts()}] <- ACK  seq={seq:<3d} (unmatched)               {result_name}") # print without a matched command
            return                                                       # ACKs are fully handled here

        if opcode == 0x03:  # LOG
            level = payload[0] if len(payload) > 0 else 0              # log level byte, defaulting to 0
            source = payload[1] if len(payload) > 1 else 0             # log source byte, defaulting to 0
            text = payload[2:].decode(errors="replace")                # the rest of the payload is the log text
            lvl = LEVEL_NAMES[level] if level < len(LEVEL_NAMES) else f"L{level}" # human-readable level name, or a raw fallback
            src = SOURCE_NAMES[source] if source < len(SOURCE_NAMES) else f"S{source}" # human-readable source name, or a raw fallback
            print(f"[{self._ts()}] <- [{lvl}] [{src}] {text}")         # print the decoded log line
            return                                                       # LOG is fully handled here

        # Generic telemetry: decode known field types, hex-dump the rest.
        if entry:                                                        # a known opcode with a fixed field layout
            decoded = self._decode_fields(entry["fields"], payload)    # decode every known field
            print(f"[{self._ts()}] <- {opname}  {decoded}")            # print the decoded fields
        else:                                                            # unrecognised opcode
            print(f"[{self._ts()}] <- {opname}  {payload.hex()}")      # fall back to a raw hex dump

    @staticmethod
    def _decode_fields(fields, payload):
        """Decodes payload fields for console printing (static).

        Args:
            fields (list[dict]): the opcode's declared field list.
            payload (bytes): the raw payload bytes to decode.

        Returns:
            str: a space-separated "name=value" summary of every decoded field, plus any leftover bytes.
        """
        out = []                                                         # accumulates "name=value" fragments
        i = 0                                                            # running read offset into payload
        for f in fields:                                                 # walk every declared field
            t = f["type"]                                                # this field's wire type
            if t == "u8" and i < len(payload):                         # unsigned single byte, with enough bytes left
                out.append(f"{f['name']}={payload[i]}"); i += 1        # decode and advance
            elif t == "i8" and i < len(payload):                       # signed single byte, with enough bytes left
                v = payload[i] - 256 if payload[i] >= 128 else payload[i] # manually sign-extend
                out.append(f"{f['name']}={v}"); i += 1                 # decode and advance
            elif t == "u16" and i + 1 < len(payload):                  # unsigned two bytes, with enough bytes left
                v = (payload[i] << 8) | payload[i + 1]                 # decode as big-endian
                out.append(f"{f['name']}={v}"); i += 2                 # decode and advance
            elif t == "bytes":                                          # fixed (or remainder-length) byte array
                n = f.get("len") or (len(payload) - i)                 # declared length, or whatever's left if unspecified
                out.append(f"{f['name']}={payload[i:i+n].hex()}"); i += n # hex-dump this field's bytes
            else:  # str / raw / anything left - take the remainder
                out.append(f"{f['name']}={payload[i:].hex()}"); i = len(payload) # hex-dump everything remaining
        if i < len(payload):                                             # bytes left over that no declared field consumed
            out.append(f"+{payload[i:].hex()}")                        # append them as an unlabeled extra
        return " ".join(out)                                            # join every fragment into one summary line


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
        """Initializes per-target console map.

        Args:
            proto (Protocol): the loaded protocol table, shared by every Console this pool creates.

        Returns:
            None.
        """
        self.proto = proto                                               # shared protocol table for every Console this pool creates
        self._targets = {}                                               # (ip, port) -> Console, created lazily
        self._lock = threading.Lock()                                   # guards _targets against concurrent creation

    def get(self, ip, port):
        """Gets/creates the persistent Console for a target.

        Args:
            ip (str): target device's IP address.
            port (int): target device's UDP port.

        Returns:
            Console: the persistent Console for this (ip, port) target, creating and starting it on first use.
        """
        key = (ip, port)                                                 # this target's lookup key
        with self._lock:                                                 # guard against two threads creating the same target twice
            console = self._targets.get(key)                            # already exists?
            if console is not None:                                      # yes - reuse it
                return console
            console = Console(self.proto, ip, port)                    # create a fresh console for this target
            console.quiet = True                                        # relay mode - the HTA does its own frame decoding/display
            console.start()                                              # begin draining its socket in the background
            self._targets[key] = console                                # remember it for next time
            return console                                               # hand back the freshly-created console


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
        """Initializes telnet link state.

        Args:
            ip (str): target device's IP address.
            port (int): target Telnet port.

        Returns:
            None.
        """
        self.ip = ip                                                     # target device's IP
        self.port = port                                                 # target Telnet port
        self.sock = None                                                 # the open TCP socket, once connected (None otherwise)
        self._lock = threading.Lock()                                   # guards connection state against concurrent access
        self._raw_log = []                                               # rolling log of every received chunk
        self._raw_log_lock = threading.Lock()                           # guards _raw_log against concurrent access
        self._raw_log_max = 4000                                        # cap on how many chunks to retain
        self._reader = None                                              # background thread reading incoming bytes
        self._running = False                                            # true while the reader thread should keep looping
        self._ever_received = False                                     # true once any byte has arrived on the current connection

    def _ensure_connected(self):
        """Lazily opens the TCP connection and reader thread.

        Returns:
            None: connects if not already connected; raises on failure.
        """
        with self._lock:                                                # guard the connect-if-not-already-connected check
            if self.sock is not None:                                   # already connected
                return                                                   # nothing to do
            s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)      # create a fresh TCP socket
            s.settimeout(3.0)                                           # bound how long the connect attempt may block
            s.connect((self.ip, self.port))                             # perform the TCP handshake
            s.settimeout(0.3)                                           # short recv timeout for the reader loop
            self.sock = s                                                # adopt the connected socket
            self._ever_received = False                                 # reset liveness tracking for this fresh connection
            self._running = True                                        # allow the reader loop to run
            self._reader = threading.Thread(target=self._read_loop, daemon=True) # background thread reading incoming bytes
            self._reader.start()                                        # start it immediately

    def _reconnect(self):
        """Drops the current connection so the next call re-does the TCP
        handshake and gets a fresh WiFiServer::available() accept attempt -
        see this class's docstring for why that matters on this board.

        Returns:
            None.
        """
        with self._lock:                                                # guard the teardown against concurrent access
            self._running = False                                       # signal the reader loop to stop
            try:                                                         # closing can raise if already in a bad state
                if self.sock:                                            # a socket exists
                    self.sock.close()                                    # release it
            except OSError:                                              # ignore close errors - we're tearing down regardless
                pass
            self.sock = None                                             # clear the reference so is_connected() reports False

    def _read_loop(self):
        """Background thread reading/buffering telnet data, ping/pong.

        Returns:
            None: pushes received chunks onto self._raw_log as a side effect until the connection drops or self._running goes False.
        """
        while self._running:                                            # loop while still supposed to be running
            try:                                                        # recv() can time out or fail on a closed socket
                data = self.sock.recv(4096)                             # block for the next chunk, up to the timeout
            except socket.timeout:                                       # nothing arrived within this window
                continue                                                 # loop back and check self._running again
            except OSError:                                              # the socket was closed/reset
                break                                                     # stop the reader loop
            if not data:                                                 # empty recv() - the peer closed the connection
                break                                                     # stop the reader loop
            # Any byte at all - even a bare liveness ping - proves the
            # firmware actually attached this socket as TELNET_Cli (see
            # this class's docstring on WiFiS3's flaky accept).
            self._ever_received = True                                  # record that this connection has produced real data
            if LIVENESS_PING_BYTE in data:                              # the firmware's liveness ping arrived in this chunk
                try:                                                     # replying can fail if the socket just dropped
                    self.sock.send(bytes([LIVENESS_PONG_BYTE]))        # echo the pong byte back immediately
                except OSError:                                          # ignore - liveness is best-effort, not critical
                    pass
                # Strip the ping byte itself out of what callers see - a
                # short-lived one-shot connection (the old tcp_send.ps1)
                # rarely lived past LIVENESS_PING_MS (10s) so this never
                # showed up in practice; a persistent connection sees one
                # roughly every 10s and it would otherwise land in the
                # middle of some command's captured reply text.
                data = data.replace(bytes([LIVENESS_PING_BYTE]), b"") # strip the ping byte before it reaches any consumer
                if not data:                                              # the chunk was ONLY the ping byte
                    continue                                             # nothing left to buffer this iteration
            with self._raw_log_lock:                                    # guard the rolling log against concurrent readers
                self._raw_log.append((time.monotonic(), data))         # record this chunk with its arrival time
                if len(self._raw_log) > self._raw_log_max:             # cap exceeded
                    del self._raw_log[:len(self._raw_log) - self._raw_log_max] # drop the oldest excess entries
        with self._lock:                                                 # the loop is exiting - clean up the connection
            try:                                                         # closing can raise if already in a bad state
                if self.sock:                                            # a socket still exists
                    self.sock.close()                                    # release it
            except OSError:                                              # ignore close errors - we're tearing down regardless
                pass
            self.sock = None                                             # clear the reference so is_connected() reports False

    def send_line(self, payload_bytes, idle_timeout_ms, max_timeout_ms=None):
        """Sends a line, collects reply with idle timeout.
        Writes payload_bytes + CRLF, then collects output the same way
        tcp_send.ps1 does: keep waiting as long as new data keeps arriving
        (idle_timeout_ms since the last chunk), bounded by max_timeout_ms
        total - a long console dump can arrive as several TCP writes with
        small gaps, so a flat deadline from the start could cut it off
        mid-transfer.

        Args:
            payload_bytes (bytes): the line's raw content (CRLF appended by this method).
            idle_timeout_ms (int): idle window after the last chunk before returning.
            max_timeout_ms (int|None): hard ceiling regardless of ongoing data; auto-derived if None.

        Returns:
            bytes: the collected, trimmed reply (empty if nothing arrived).
        """
        self._ensure_connected()                                        # lazily connect on first use
        if max_timeout_ms is None:                                      # no explicit ceiling given
            max_timeout_ms = max(idle_timeout_ms * 4, 6000)            # auto-derive a sane one

        start = time.monotonic()                                        # reference time for this send/capture window
        with self._lock:                                                 # guard the socket write
            self.sock.send(payload_bytes + b"\r\n")                    # send the CRLF-terminated line

        last_activity = start                                            # idle-window anchor, starts at send time
        hard_deadline = start + max_timeout_ms / 1000.0                # absolute ceiling, never extended
        idle_s = idle_timeout_ms / 1000.0                               # idle window, in seconds
        while True:                                                      # poll until idle or the hard deadline
            now = time.monotonic()                                       # current time for this iteration
            if now >= hard_deadline:                                    # hard ceiling reached
                break                                                     # stop waiting regardless of activity
            with self._raw_log_lock:                                    # guard the rolling log read
                newest = self._raw_log[-1][0] if self._raw_log else start # timestamp of the most recently received chunk overall
            if newest > last_activity:                                  # a chunk arrived more recently than our anchor
                last_activity = newest                                  # update the idle-window anchor
            if now - last_activity >= idle_s:                          # quiet for long enough since the last chunk
                break                                                     # exit early - nothing more is coming
            time.sleep(0.03)                                            # brief poll delay

        with self._raw_log_lock:                                        # guard the rolling log read
            chunks = [d for (ts, d) in self._raw_log if start <= ts]   # every chunk that arrived during (or after) this window started
        combined = b"".join(chunks).strip(b"\r\n \t")                  # join and trim leading/trailing whitespace/CRLF

        if not combined and not self._ever_received:                   # this connection has never produced a single byte, ping included
            # This connection never produced a single byte, ping included -
            # almost certainly one of WiFiS3's "accept didn't take" rounds
            # (see docstring). Drop it so the next call gets a fresh TCP
            # handshake and another shot at being properly attached.
            self._reconnect()                                           # force a fresh connection attempt next time
        return combined                                                 # hand back whatever was collected (possibly empty)

    # ---- public wrappers for MonitorManager's manual Connect/Disconnect
    # button and live-monitor poll loop - everything above this point only
    # ever connected lazily, on the first /tcp send. is_connected()/connect()/
    # disconnect()/read_new() don't change any of that behaviour, they just
    # expose it under names that make sense from outside this class.
    def is_connected(self):
        """Checks if socket is open.

        Returns:
            bool: True if a socket is currently connected.
        """
        return self.sock is not None                                    # a non-None socket means we're connected

    def ever_received(self):
        """Checks if any byte has arrived on current connection.
        True once at least one byte (a real line, or even a bare
        liveness ping) has arrived on the CURRENT connection - see
        send_line()'s own use of self._ever_received for what this
        distinguishes: a TCP handshake that succeeded but the firmware
        never actually attached as a real client (WiFiS3's flaky accept,
        see this class's docstring) from a connection that was genuinely
        live and later, separately, dropped.

        Returns:
            bool: True if any byte has arrived on the current connection.
        """
        return self._ever_received                                      # reflects whether this connection has ever produced real data

    def connect(self):
        """Public wrapper to connect.

        Returns:
            tuple[bool, str]: (True, "Connected") on success, (False, error_text) on failure.
        """
        try:                                                             # the connection attempt can fail
            self._ensure_connected()                                     # lazily connect
            return True, "Connected"                                     # report success
        except (OSError, socket.timeout) as e:                          # connection failed for any reason
            return False, str(e)                                        # report the failure with the exception text

    def disconnect(self):
        """Public wrapper to disconnect.

        Returns:
            None.
        """
        self._reconnect()   # "drop it, next use reconnects" is exactly disconnect() here

    def read_new(self, cursor):
        """Returns new buffered bytes since a cursor.
        Returns (raw bytes appended to _raw_log since `cursor`, new
        cursor) - cursor is a monotonic timestamp, 0.0 to read everything
        currently buffered. Read-only: unlike send_line()'s own _raw_log
        read, this never prunes/reconnects, so it can't race a command
        send's own reply capture.

        Args:
            cursor (float): monotonic timestamp; only chunks strictly newer than this are returned.

        Returns:
            tuple[bytes, float]: (the concatenated new bytes, the new cursor - unchanged if nothing new arrived).
        """
        with self._raw_log_lock:                                        # guard the rolling log read
            new = [(t, d) for t, d in self._raw_log if t > cursor]     # every chunk strictly newer than the given cursor
        if not new:                                                      # nothing new
            return b"", cursor                                          # report no new bytes, unchanged cursor
        return b"".join(d for _, d in new), new[-1][0]                 # concatenate the new bytes, advance the cursor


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
        """Initializes serial + telnet monitor state.

        Args:
            telnet_link (TelnetLink): the relay's shared persistent telnet connection to reuse for monitoring.

        Returns:
            None.
        """
        self._telnet_link = telnet_link                                 # shared persistent telnet connection to reuse for monitoring
        self._lock = threading.Lock()                                   # guards all mutable state below

        self._serial_conn = None                                        # open SerialConnection, or None when disconnected
        self._serial_port = None                                        # the COM port currently connected, for status/reconnect
        self._serial_want = False                                       # true while a serial connection is desired (guards races)
        self._serial_seq = 0                                            # monotonically increasing sequence number for serial lines
        self._serial_lines = []       # [{"seq": int, "message": str}]  # buffered serial lines awaiting the status-file poll

        self._telnet_want = False                                       # true while a telnet connection is desired (guards races)
        self._telnet_seq = 0                                            # monotonically increasing sequence number for telnet lines
        self._telnet_lines = []                                         # buffered telnet lines awaiting the status-file poll
        self._telnet_cursor = 0.0                                       # TelnetLink.read_new() cursor for this monitor session
        self._telnet_decoder = codecs.getincrementaldecoder("utf-8")(errors="replace") # incremental UTF-8 decoder spanning chunk boundaries
        self._telnet_buffer = ""                                        # partial (not-yet-newline-terminated) decoded telnet text

    # ------------------------------------------------------------ serial
    def is_serial_connected(self):
        """Checks if the serial monitor is currently connected.

        Returns:
            bool: True if a SerialConnection is currently open.
        """
        with self._lock:                                                 # guard the read of _serial_conn
            return self._serial_conn is not None                        # non-None means connected

    def connect_serial(self, port=None):
        """Opens the serial monitor connection.

        Args:
            port (str|None): COM port to use; auto-detected via _first_serial_port() if None.

        Returns:
            tuple[bool, str]: (True, confirmation_text) on success, (False, error_text) on failure.
        """
        port = port or _first_serial_port()                             # use the given port, or auto-detect the first available one
        if not port:                                                     # no port given and none could be auto-detected
            return False, "No serial port detected - plug the board in and try again." # report the failure
        with self._lock:                                                 # guard the connect-if-not-already-connected check
            if self._serial_conn is not None:                           # already connected
                return False, "already connected"                       # report the conflict
            self._serial_want = True                                    # record that a connection is now desired
        conn = SerialConnection(port, 115200)                          # create the connection object (SmartTV's fixed baud rate)
        ok, msg = conn.connect()                                        # attempt the actual port open (can block)
        if not ok:                                                       # the open failed
            with self._lock:                                            # guard the flag clear
                self._serial_want = False                               # no longer desired - the attempt failed
            return False, msg                                            # report the failure
        with self._lock:                                                 # guard the commit of the new connection
            if not self._serial_want:                                   # disconnected while connect() was blocked opening the port
                # Disconnected while connect() was blocked opening the port.
                conn.disconnect()                                        # close the now-unwanted connection
                return False, "superseded"                              # report that a disconnect raced this connect
            self._serial_conn = conn                                    # adopt the connection
            self._serial_port = port                                    # remember which port, for status/reconnect
            self._serial_lines = []                                     # reset the line buffer for this fresh session
            self._serial_seq = 0                                        # reset the sequence counter for this fresh session
        threading.Thread(target=self._serial_poll_loop, args=(conn,), daemon=True).start() # start the background poll loop for this connection
        self._write_status_file()                                       # publish the new connected state immediately
        return True, f"Connected to {port} @ 115200"                   # report success with the port/baud used

    def disconnect_serial(self):
        """Closes the serial monitor connection.

        Returns:
            tuple[bool, str]: always (True, "Disconnected").
        """
        with self._lock:                                                 # guard the state clear
            self._serial_want = False                                   # no longer desired - stops the poll loop on its next check
            conn = self._serial_conn                                    # capture the connection to close outside the lock
            self._serial_conn = None                                    # clear the reference so is_serial_connected() reports False
            self._serial_port = None                                    # clear the remembered port
        if conn:                                                          # there was actually a connection open
            conn.disconnect()                                            # release the COM port
        self._write_status_file()                                       # publish the new disconnected state immediately
        return True, "Disconnected"                                     # report success

    def _serial_poll_loop(self, conn):
        """Background thread polling serial for new lines.

        Args:
            conn (SerialConnection): the specific connection this loop was started for (used to detect supersession).

        Returns:
            None: appends to self._serial_lines and writes the status file as a side effect until this connection is replaced.
        """
        while True:                                                      # loop until this connection is superseded/disconnected
            with self._lock:                                             # guard the identity check
                if self._serial_conn is not conn:                       # a different (or no) connection is now current
                    return                                                # stop - this loop's connection is stale
            for line in conn.get_data():                                # drain any newly available lines
                with self._lock:                                         # guard the identity check + buffer append
                    if self._serial_conn is not conn:                   # superseded mid-drain
                        return                                            # stop immediately
                    self._serial_seq += 1                                # advance the sequence counter
                    self._serial_lines.append({"seq": self._serial_seq, "message": line}) # buffer the new line
                self._write_status_file()                                # publish the update immediately (outside the lock)
            time.sleep(0.1)                                              # brief poll delay before checking for more data

    # ------------------------------------------------------------ telnet
    def is_telnet_connected(self):
        """Checks if the telnet monitor is currently connected.

        Returns:
            bool: True if the shared TelnetLink reports itself connected.
        """
        return self._telnet_link.is_connected()                        # delegate to the shared TelnetLink's own state

    def connect_telnet(self):
        """Opens the telnet monitor connection.

        Returns:
            tuple[bool, str]: (True, confirmation_text) on success, (False, error_text) on failure.
        """
        with self._lock:                                                 # guard the connect-if-not-already-connected check
            if self._telnet_link.is_connected():                       # already connected
                return False, "already connected"                       # report the conflict
            self._telnet_want = True                                    # record that a connection is now desired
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
        connect_started_at = time.monotonic()                          # cursor anchor from just before the handshake begins
        ok, msg = self._telnet_link.connect()                          # attempt the actual TCP connect (can block)
        if not ok:                                                       # the connect failed
            with self._lock:                                            # guard the flag clear
                self._telnet_want = False                               # no longer desired - the attempt failed
            return False, msg                                            # report the failure
        with self._lock:                                                 # guard the commit of the new session
            if not self._telnet_want:                                   # disconnected while connect() was blocked
                self._telnet_link.disconnect()                          # close the now-unwanted connection
                return False, "superseded"                              # report that a disconnect raced this connect
            self._telnet_lines = []                                     # reset the line buffer for this fresh session
            self._telnet_seq = 0                                        # reset the sequence counter for this fresh session
            self._telnet_cursor = connect_started_at                   # start reading from just before the handshake, not from 0.0
            self._telnet_buffer = ""                                    # reset the partial-decode buffer for this fresh session
        threading.Thread(target=self._telnet_poll_loop, daemon=True).start() # start the background poll loop for this session
        self._write_status_file()                                       # publish the new connected state immediately
        return True, msg                                                 # report success with TelnetLink's own confirmation text

    def disconnect_telnet(self):
        """Closes the telnet monitor connection.

        Returns:
            tuple[bool, str]: always (True, "Disconnected").
        """
        with self._lock:                                                 # guard the flag clear
            self._telnet_want = False                                   # no longer desired - stops the poll loop on its next check
        self._telnet_link.disconnect()                                 # release the shared telnet connection
        self._write_status_file()                                       # publish the new disconnected state immediately
        return True, "Disconnected"                                     # report success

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
    _TELNET_FLAKY_ACCEPT_RETRIES = 8                                    # retry budget for a session that never received any byte

    def _telnet_poll_loop(self):
        """Background thread polling telnet for new lines, retry-on-flaky-accept.

        Returns:
            None: appends to self._telnet_lines and writes the status file as a side effect until this session ends or gives up.
        """
        retries_left = self._TELNET_FLAKY_ACCEPT_RETRIES                # remaining silent-reconnect attempts for this session
        while True:                                                      # loop until disconnected or retries are exhausted
            with self._lock:                                             # guard the want-flag + cursor read
                if not self._telnet_want:                               # no longer desired
                    return                                                # stop - a disconnect happened
                cursor = self._telnet_cursor                            # snapshot the current read cursor
            raw, new_cursor = self._telnet_link.read_new(cursor)       # fetch any bytes newer than the cursor
            if raw:                                                      # new bytes arrived
                retries_left = self._TELNET_FLAKY_ACCEPT_RETRIES   # genuinely alive - reset the budget
                text = self._telnet_decoder.decode(raw)                # incrementally decode as UTF-8 (may buffer a partial char)
                text = text.replace("\r\n", "\n").replace("\r", "\n")  # normalize all line endings to bare \n
                cleaned = "".join(c for c in text if c.isprintable() or c in "\n\t") # drop non-printable control bytes except newline/tab
                with self._lock:                                         # guard the buffer/line-list mutation
                    if not self._telnet_want:                           # disconnected while decoding
                        return                                            # stop immediately
                    self._telnet_cursor = new_cursor                    # advance the cursor past what was just consumed
                    self._telnet_buffer += cleaned                      # append the newly decoded text to the partial buffer
                    while "\n" in self._telnet_buffer:                 # a full line (or more) is now available
                        line, self._telnet_buffer = self._telnet_buffer.split("\n", 1) # split off exactly one line
                        if line.strip():                                 # ignore blank lines
                            self._telnet_seq += 1                        # advance the sequence counter
                            self._telnet_lines.append({"seq": self._telnet_seq, "message": line}) # buffer the new line
                self._write_status_file()                                # publish the update immediately (outside the lock)
            if not self._telnet_link.is_connected():                   # the underlying link has dropped
                _debug_log(f"_telnet_poll_loop: link died, ever_received={self._telnet_link.ever_received()} retries_left={retries_left}") # trace the drop for diagnostics
                if not self._telnet_link.ever_received() and retries_left > 0: # this session never got any byte, and retries remain
                    retries_left -= 1                                    # consume one retry attempt
                    ok, _ = self._telnet_link.connect()                 # try a fresh accept attempt
                    _debug_log(f"_telnet_poll_loop: retry connect() -> ok={ok}") # trace the retry outcome
                    if ok:                                                # the retry succeeded
                        time.sleep(0.1)                                  # brief settle delay before resuming the poll
                        continue                                          # go back to polling on the new connection
                with self._lock:                                         # guard the final want-flag clear
                    if self._telnet_want:                                # still marked wanted (i.e. this is a real, not user-initiated, drop)
                        self._telnet_want = False                       # mark disconnected so the UI reflects reality
                _debug_log("_telnet_poll_loop: giving up, reporting disconnected") # trace the final give-up
                self._write_status_file()                                # publish the disconnected state
                return                                                    # stop the loop
            time.sleep(0.1)                                              # brief poll delay before checking again

    # ------------------------------------------------------- flash suspend
    def suspend_for_flash(self, device, cb):
        """Drops the monitor connection matching `device`, if one is open -
        only that one: flashing the SmartTV over USB must never touch an
        unrelated Diffuser telnet session, same reasoning
        FuZzAPP_FlashConsole.pyw's own _suspend_console_connection()
        documents. Returns what resume_after_flash() needs to bring it
        back, or None if nothing was open (resume then no-ops).

        Args:
            device (str): "smarttv" or "diffuser" - which device is about to be flashed.
            cb (Callable[[str, str], None]): status callback, called with ("info", message) when a connection is closed.

        Returns:
            tuple|None: (kind, arg) for resume_after_flash(), or None if nothing was open.
        """
        if device == "smarttv" and self.is_serial_connected():         # the device being flashed owns the open serial monitor
            cb("info", "Closing serial connection before flash...")    # notify the UI before releasing the port
            port = self._serial_port                                    # remember the port for the eventual reconnect attempt
            self.disconnect_serial()                                    # release the COM port so the flash tool can use it
            return ("serial", port)                                     # tell the caller how to resume this later
        if device == "diffuser" and self.is_telnet_connected():        # the device being flashed owns the open telnet monitor
            cb("info", "Closing telnet connection before flash...")    # notify the UI before releasing the connection
            self.disconnect_telnet()                                    # release the telnet session so OTA can proceed cleanly
            return ("telnet", None)                                     # tell the caller how to resume this later
        return None                                                      # nothing needed to be suspended

    def resume_after_flash(self, resume_info, cb):
        """Kicks off a background retry to restore a suspended connection.

        Args:
            resume_info: the (kind, arg) tuple returned by suspend_for_flash(), or None.
            cb (Callable[[str, str], None]): status callback for progress/outcome messages.

        Returns:
            None: starts a background thread as a side effect; no-ops if resume_info is None.
        """
        if not resume_info:                                              # nothing was suspended
            return                                                        # nothing to resume
        kind, arg = resume_info                                         # unpack which kind of connection, and its remembered argument
        threading.Thread(target=self._resume_retry, args=(kind, arg, cb), daemon=True).start() # retry in the background so the caller isn't blocked

    def _resume_retry(self, kind, arg, cb):
        """Background thread retrying reconnect after a flash, with budget/delay.

        Args:
            kind (str): "serial" or "telnet" - which connection to retry.
            arg: for "serial", the COM port to reconnect to; unused for "telnet".
            cb (Callable[[str, str], None]): status callback for progress/outcome messages.

        Returns:
            None: reconnects as a side effect, or reports the final failure via cb.
        """
        # Budgets/delays match FuZzAPP_FlashConsole.pyw's own
        # _reconnect_serial_with_retry()/_reconnect_telnet_with_retry()
        # exactly - see those constants' own comment above for why each
        # value is what it is.
        if kind == "serial":                                             # reconnecting the SmartTV's serial port
            budget, delay, initial_delay = _SERIAL_RECONNECT_BUDGET_S, _SERIAL_RECONNECT_DELAY_S, 0 # fast local budget, no warm-up delay needed
        else:                                                             # reconnecting the Diffuser's telnet session
            budget, delay, initial_delay = _TELNET_RECONNECT_BUDGET_S, _TELNET_RECONNECT_DELAY_S, _TELNET_RECONNECT_INITIAL_DELAY_S # slow WiFi-rejoin budget with warm-up delay
        if initial_delay:                                                 # this kind wants an upfront cooldown before the first attempt
            cb("info", f"Waiting for device to come back online after reboot (retrying for up to {budget:.0f}s)...") # let the user know a wait is coming
            time.sleep(initial_delay)                                    # give the device time to reboot/rejoin before the first attempt
        deadline = time.monotonic() + budget                            # absolute time by which to give up
        attempt = 0                                                      # attempt counter, for the success message
        msg = "timed out"                                                # default failure message if the loop exits via the deadline
        while time.monotonic() < deadline:                              # keep trying until the budget is exhausted
            attempt += 1                                                 # count this attempt
            already = self.is_serial_connected() if kind == "serial" else self.is_telnet_connected() # check if something else already reconnected it
            if already:                                                  # yes - no work left to do
                return  # the user (or an earlier iteration of this same loop) already reconnected it
            ok, msg = self.connect_serial(arg) if kind == "serial" else self.connect_telnet() # attempt this kind's reconnect
            if ok:                                                       # the attempt succeeded
                cb("info", f"Reconnected {kind} (after {attempt} attempt{'s' if attempt != 1 else ''})") # report success with the attempt count
                return                                                    # done
            time.sleep(delay)                                           # wait the per-kind delay before the next attempt
        cb("info", f"Could not reconnect {kind} after flash: {msg}")   # exhausted the budget - report the final failure

    # ---------------------------------------------------------- status file
    def _write_status_file(self):
        """Serializes and atomically writes the combined serial+telnet status file.

        Returns:
            None: writes MONITOR_STATUS_PATH as a side effect (silently ignored on I/O failure).
        """
        with self._lock:                                                 # guard the read of all monitor state while building the payload
            lines = [                                                    # the plain-text envelope's lines, built up in order
                "S1" if self._serial_conn is not None else "S0",       # serial connected flag
                str(len(self._serial_lines)),                          # count of buffered serial lines
            ]
            for l in self._serial_lines:                                # emit each buffered serial line
                lines.append(str(l["seq"]))                             # its sequence number
                lines.append(l["message"].encode("utf-8").hex())       # its text, hex-encoded (no native JSON in JScript)
            lines.append("T1" if self._telnet_link.is_connected() else "T0") # telnet connected flag
            lines.append(str(len(self._telnet_lines)))                 # count of buffered telnet lines
            for l in self._telnet_lines:                                # emit each buffered telnet line
                lines.append(str(l["seq"]))                             # its sequence number
                lines.append(l["message"].encode("utf-8").hex())       # its text, hex-encoded
            text = "\r\n".join(lines) + "\r\n"                         # join into the final CRLF-terminated envelope text
        try:                                                              # file I/O can fail (locked file, disk full, etc.)
            part_path = MONITOR_STATUS_PATH + ".part"                  # write to a temp path first
            with open(part_path, "w", encoding="ascii", newline="") as f: # ascii is safe since payload text is hex-encoded
                f.write(text)                                            # write the full envelope
            os.replace(part_path, MONITOR_STATUS_PATH)                 # atomically publish it under the real name
        except OSError:                                                  # any I/O failure while writing the status file
            pass                                                         # best-effort only - a missed update is retried next poll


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

    protocol_version = "HTTP/1.1"                                       # keep-alive connections, matching net.js's XHR reuse

    def _envelope(self, code, status, replies=None, message=None):
        """Writes the plain-text OK/replies or ERROR/TIMEOUT response envelope.

        Args:
            code (int): HTTP status code to send.
            status (str): "OK", "ERROR", or "TIMEOUT".
            replies (list[bytes]|None): raw reply payloads to hex-encode, when status is "OK".
            message (str|None): human-readable text, when status is not "OK".

        Returns:
            None: writes the full HTTP response as a side effect.
        """
        if status == "OK":                                               # success case - list every captured reply
            lines = ["OK", str(len(replies or []))] + [r.hex() for r in (replies or [])] # count + one hex line per reply
        else:                                                             # ERROR/TIMEOUT case - a single message line
            lines = [status, message or ""]                             # status word + message text
        body = ("\r\n".join(lines) + "\r\n").encode("ascii")           # join into the CRLF-terminated ascii envelope
        self.send_response(code)                                        # write the HTTP status line
        self.send_header("Content-Type", "text/plain; charset=us-ascii") # declare the plain-text ascii body
        self.send_header("Content-Length", str(len(body)))             # required for HTTP/1.1 keep-alive framing
        self.send_header("Access-Control-Allow-Origin", "*")           # allow the HTA's local-origin XHR to read the response
        self.end_headers()                                               # finish the header block
        self.wfile.write(body)                                          # write the envelope body

    def _query_param(self, name, default=None):
        """Reads one query-string parameter from the request path.

        Args:
            name (str): the parameter's name.
            default: value to return if the parameter is absent.

        Returns:
            str: the parameter's first value, or `default` if not present.
        """
        query = urllib.parse.urlsplit(self.path).query               # the raw query string portion of the request path
        params = urllib.parse.parse_qs(query)                          # parse it into a name -> [values] dict
        values = params.get(name)                                      # look up this parameter's values
        return values[0] if values else default                       # first value, or the given default

    def _read_body_hex(self):
        """Reads and hex-decodes the POST body.

        Returns:
            bytes: the decoded payload, or b"" if the body was empty.
        """
        length = int(self.headers.get("Content-Length", 0) or 0)      # declared body length (0 if header missing/blank)
        raw = self.rfile.read(length) if length else b""              # read exactly that many bytes
        text = raw.decode("ascii").strip()                             # decode as ascii hex text, trim whitespace
        return bytes.fromhex(text) if text else b""                   # hex-decode, or empty bytes if nothing was sent

    # status is a short word (OK/ERR/...), message is arbitrary text (a
    # job's final result, an error) hex-encoded the same way UDP/TCP replies
    # already are above - see this class's own docstring on why not JSON.
    def _job_envelope(self, code, status, message):
        """Writes the plain-text job-control response envelope.

        Args:
            code (int): HTTP status code to send.
            status (str): a short status word (e.g. "OK", "ERR").
            message (str): human-readable text, hex-encoded in the response.

        Returns:
            None: writes the full HTTP response as a side effect.
        """
        text = status + "\r\n" + (message or "").encode("utf-8").hex() + "\r\n" # status word line + hex-encoded message line
        body = text.encode("ascii")                                    # the envelope is itself pure ascii (hex digits only)
        self.send_response(code)                                        # write the HTTP status line
        self.send_header("Content-Type", "text/plain; charset=us-ascii") # declare the plain-text ascii body
        self.send_header("Content-Length", str(len(body)))             # required for HTTP/1.1 keep-alive framing
        self.send_header("Access-Control-Allow-Origin", "*")           # allow the HTA's local-origin XHR to read the response
        self.end_headers()                                               # finish the header block
        self.wfile.write(body)                                          # write the envelope body

    def do_GET(self):
        """Routes GET requests to /health or /op/output.

        Returns:
            None: writes an HTTP response as a side effect.
        """
        path = urllib.parse.urlsplit(self.path).path                  # the request path, without any query string
        if path == "/health":                                           # liveness probe used by net.js's probeRelay()
            body = b"OK"                                                 # trivial fixed body
            self.send_response(200)                                     # always succeeds if the relay is alive to answer
            self.send_header("Content-Type", "text/plain; charset=us-ascii") # declare the plain-text ascii body
            self.send_header("Content-Length", str(len(body)))         # required for HTTP/1.1 keep-alive framing
            self.send_header("Access-Control-Allow-Origin", "*")       # allow the HTA's local-origin XHR to read the response
            self.end_headers()                                           # finish the header block
            self.wfile.write(body)                                      # write the fixed "OK" body
            return                                                       # request handled
        if path == "/op/output":                                        # polled job-status endpoint
            self._handle_op_output()                                    # delegate to its own handler
            return                                                       # request handled
        self._envelope(404, "ERROR", message="not found")              # unknown GET path

    def do_POST(self):
        """Routes POST requests to the matching handler, catching unhandled exceptions.

        Returns:
            None: writes an HTTP response as a side effect.
        """
        path = urllib.parse.urlsplit(self.path).path                  # the request path, without any query string
        try:                                                              # any handler below can raise unexpectedly
            if path == "/udp":                                          # send a UDP command frame
                self._handle_udp()                                      # delegate to its own handler
            elif path == "/tcp":                                        # send a Telnet console line
                self._handle_tcp()                                      # delegate to its own handler
            elif path == "/shutdown":                                   # HTA window closing - stop this relay
                self._handle_shutdown()                                 # delegate to its own handler
            elif path == "/op/compile":                                 # start a compile job
                self._handle_op_start("compile")                       # delegate to the shared job-start handler
            elif path == "/op/flash":                                   # start a compile-then-flash job
                self._handle_op_start("flash")                         # delegate to the shared job-start handler
            elif path == "/op/stop":                                    # cancel the running job, if any
                self._handle_op_stop()                                  # delegate to its own handler
            elif path == "/monitor/serial/connect":                    # open the serial live monitor
                self._handle_monitor("serial", "connect")              # delegate to the shared monitor handler
            elif path == "/monitor/serial/disconnect":                 # close the serial live monitor
                self._handle_monitor("serial", "disconnect")           # delegate to the shared monitor handler
            elif path == "/monitor/telnet/connect":                    # open the telnet live monitor
                self._handle_monitor("telnet", "connect")              # delegate to the shared monitor handler
            elif path == "/monitor/telnet/disconnect":                 # close the telnet live monitor
                self._handle_monitor("telnet", "disconnect")           # delegate to the shared monitor handler
            else:                                                        # unknown POST path
                self._envelope(404, "ERROR", message="not found")      # report not-found
        except Exception as e:                                          # catch-all so one bad request can't kill the server thread
            _debug_log(f"do_POST {path}: unhandled exception {e!r}")   # trace the failure for diagnostics
            self._envelope(500, "ERROR", message=str(e))               # report the failure to the caller

    def _handle_udp(self):
        """Handles POST /udp: sends a framed command, captures replies.

        Returns:
            None: writes the OK/replies envelope as a side effect.
        """
        payload = self._read_body_hex()                                # the pre-built frame bytes from the POST body
        timeout_ms = int(self._query_param("timeout_ms", 300))        # how long to wait for replies
        # ip/port identify WHICH device this command targets (SmartTV vs
        # Diffuser - see ConsolePool's docstring for why that matters) -
        # default to the relay's own startup target for callers that don't
        # care (the CLI/REPL path never goes through here, but a bare
        # /udp?timeout_ms=... call without ip/port still does something
        # sensible instead of erroring).
        ip = self._query_param("ip") or self.server.default_ip        # target IP, defaulting to the relay's startup target
        port = int(self._query_param("port") or self.server.default_port) # target port, defaulting to the relay's startup target
        console = self.server.pool.get(ip, port)                       # the persistent Console for this specific target
        replies = console.capture_window(payload, timeout_ms)         # send and collect whatever replies arrive
        self._envelope(200, "OK", replies=replies)                     # report success with the captured replies

    def _handle_tcp(self):
        """Handles POST /tcp: sends a telnet line, waits for reply.

        Returns:
            None: writes the OK/TIMEOUT/ERROR envelope as a side effect.
        """
        payload = self._read_body_hex()                                # the raw line bytes from the POST body
        idle_timeout_ms = int(self._query_param("timeout_ms", 1500)) # idle window for send_line()'s reply capture
        # ip identifies WHICH device this command targets (SmartTV vs
        # Diffuser - same reasoning as _handle_udp()'s own ip/port handling)
        # - default to the SmartTV's link for callers that don't care, same
        # as this endpoint's behaviour before per-device routing existed.
        # Without this, every /tcp call was silently sent to the SmartTV's
        # telnet link regardless of which device net.js's sendTcp() actually
        # meant to reach - a Diffuser-bound command got no reply from a
        # device that never received it, and timed out.
        ip = self._query_param("ip") or self.server.default_ip        # target IP, defaulting to the relay's startup (SmartTV) target
        link = self.server.telnet_by_ip.get(ip, self.server.telnet)  # this target's persistent TelnetLink, falling back to the SmartTV's
        _debug_log(f"_handle_tcp: ip={ip} link_target={link.ip}:{link.port} idle_timeout_ms={idle_timeout_ms} payload={payload!r}") # trace which link this request resolved to
        try:                                                              # the underlying socket call can raise
            reply = link.send_line(payload, idle_timeout_ms)          # send and collect the reply text
        except (OSError, socket.timeout) as e:                         # the socket failed outright
            _debug_log(f"_handle_tcp: send_line raised {e!r}")         # trace the failure
            self._envelope(200, "ERROR", message=str(e))               # report the failure
            return                                                       # nothing more to do
        if not reply:                                                    # nothing came back within the idle window
            _debug_log(f"_handle_tcp: TIMEOUT (no reply within {idle_timeout_ms}ms), link.ever_received={link.ever_received()}") # trace the timeout, including whether the connection ever saw any byte at all
            self._envelope(200, "TIMEOUT", message=f"no reply within {idle_timeout_ms}ms") # report the timeout
            return                                                       # nothing more to do
        _debug_log(f"_handle_tcp: OK, {len(reply)} bytes")             # trace the successful reply
        self._envelope(200, "OK", replies=[reply])                     # report success with the single captured reply

    def _handle_shutdown(self):
        """Handles POST /shutdown: stops the relay from a background thread.

        Returns:
            None: responds immediately, then shuts the server down asynchronously.
        """
        # Called from LEDsTools.hta's onbeforeunload (see net.js) so the relay
        # doesn't outlive the HTA window - previously this process would keep
        # running invisibly forever once auto-launched, still holding its UDP
        # socket and the 8765 port, until someone found and killed it by hand.
        # server.shutdown() must run on a thread OTHER than the one running
        # serve_forever() (this handler's own thread qualifies - it's a
        # ThreadingHTTPServer) or it deadlocks waiting for itself; respond
        # first so the HTA's blocking XHR doesn't wait on the server actually
        # stopping.
        self._envelope(200, "OK", replies=[])                          # respond immediately - don't make the caller wait on shutdown
        threading.Thread(target=self.server.shutdown, daemon=True).start() # stop serve_forever() from a different thread

    def _handle_op_start(self, kind):
        """Handles POST /op/compile or /op/flash: starts a CompileJob.

        Args:
            kind (str): "compile" or "flash".

        Returns:
            None: writes the job-control envelope as a side effect.
        """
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
        device = self._query_param("device")                          # which device (smarttv/diffuser) this job targets
        _debug_log(f"_handle_op_start: kind={kind} device={device}")  # trace the incoming request
        target = BUILD_TARGETS.get(device)                             # this device's sketch/fqbn/mode/connection config
        if not target:                                                   # unknown device name
            self._job_envelope(400, "ERR", f"unknown device: {device}") # report the bad request
            return                                                       # nothing more to do

        sketch_path = os.path.normpath(target["sketch"])              # normalize the sketch folder path for this platform
        fqbn = target["fqbn"]                                          # this device's fully-qualified board name
        compiler = self.server.compiler                                # the process-lifetime ArduinoCompiler instance

        if kind == "compile":                                           # a bare compile, no flashing afterward
            fn = lambda cb: compiler.compile(sketch_path, fqbn, cb)    # closure capturing this job's compile call
        elif target["mode"] == "serial":                                # flash over USB serial (SmartTV)
            port = _first_serial_port()                                 # auto-detect the board's COM port
            if not port:                                                 # no port could be found
                self._job_envelope(200, "ERR", "No serial port detected - plug the board in and try again.") # report the failure
                return                                                   # nothing more to do
            fn = lambda cb: _compile_then_flash_serial(compiler, sketch_path, fqbn, port, self.server.monitor, cb) # closure for the serial compile+flash path
        else:                                                             # flash over WiFi OTA (Diffuser)
            password = _load_ota_password()                            # OTA password read from EEPROM/HTTP, or None
            fn = lambda cb: _compile_then_flash_ota(compiler, sketch_path, fqbn, target["ip"], target["ota_port"], password, self.server.monitor, cb) # closure for the OTA compile+flash path

        started = self.server.compile_job.start(kind, device, fn)     # attempt to start the job (fails if one's already running)
        _debug_log(f"_handle_op_start: started={started}")            # trace whether the start succeeded
        if not started:                                                  # a job was already running
            self._job_envelope(200, "ERR", "A compile/flash job is already running.") # report the conflict
            return                                                       # nothing more to do
        self._job_envelope(200, "OK", "")                               # report that the job was started

    def _handle_op_stop(self):
        """Handles POST /op/stop: cancels the running job, if any.

        Returns:
            None: writes the job-control envelope as a side effect.
        """
        job = self.server.compile_job                                  # the process-lifetime CompileJob instance
        was_running = job.running                                      # snapshot whether anything was running before stopping
        stopped = job.stop()                                            # attempt to stop it (may only request, not confirm)
        if stopped:                                                      # the stop was confirmed synchronously
            msg = "stopped"                                              # report the confirmed outcome
        elif was_running:                                                 # something was running, but stop() didn't confirm it
            msg = "stop requested"   # hit the race window - CompileJob.stop() is retrying in the background
        else:                                                             # nothing was running to begin with
            msg = "nothing was running"                                 # report that there was no job to stop
        _debug_log(f"_handle_op_stop: was_running={was_running} stopped={stopped} -> {msg}") # trace the outcome
        self._job_envelope(200, "OK", msg)                              # report the outcome (always "OK" status - the request itself succeeded)

    def _handle_monitor(self, kind, action):
        """Handles POST /monitor/{serial,telnet}/{connect,disconnect}.

        Args:
            kind (str): "serial" or "telnet".
            action (str): "connect" or "disconnect".

        Returns:
            None: writes the job-control envelope as a side effect.
        """
        monitor = self.server.monitor                                  # the process-lifetime MonitorManager instance
        if kind == "serial":                                            # serial (SmartTV) monitor
            ok, msg = monitor.connect_serial() if action == "connect" else monitor.disconnect_serial() # dispatch to the matching method
        else:                                                             # telnet (Diffuser) monitor
            ok, msg = monitor.connect_telnet() if action == "connect" else monitor.disconnect_telnet() # dispatch to the matching method
        _debug_log(f"_handle_monitor: kind={kind} action={action} ok={ok} msg={msg!r}") # trace the outcome
        self._job_envelope(200, "OK" if ok else "ERR", msg)             # report success/failure with the method's own message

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
        """Handles GET /op/output: reports the job's incremental status.

        Returns:
            None: writes the status envelope described above as a side effect.
        """
        since = int(self._query_param("since", 0))                    # caller's last-seen sequence number
        snap = self.server.compile_job.snapshot(since)                # thread-safe snapshot of everything new since then
        lines = [                                                        # build the envelope's fixed leading lines
            "RUNNING" if snap["running"] else "IDLE",                  # whether a job is currently active
            snap["op_kind"] or "-",                                    # "compile"/"flash", or "-" if idle
            snap["phase"] or "-",                                      # current sub-phase, or "-" if idle
            snap["device"] or "-",                                     # "smarttv"/"diffuser", or "-" if idle
            str(snap["progress"]),                                     # -1 (indeterminate) or 0-100
        ]
        if snap["final"]:                                                # the job has finished since the caller's last poll
            ok, msg = snap["final"]                                     # unpack the (success, message) result
            lines.append("OK" if ok else "ERR")                        # final status word
            lines.append(msg.encode("utf-8").hex())                   # final message, hex-encoded
        else:                                                             # still running, or no job has finished yet
            lines.append("-")                                           # no final status yet
            lines.append("")                                            # no final message yet
        lines.append(str(len(snap["lines"])))                         # count of new log lines in this snapshot
        for l in snap["lines"]:                                         # emit each new log line
            lines.append(l["kind"])                                     # its kind (info/ok/err)
            lines.append(l["message"].encode("utf-8").hex())          # its text, hex-encoded
        lines.append(str(snap["last_seq"]))                           # the new cursor for the caller's next poll
        body = ("\r\n".join(lines) + "\r\n").encode("ascii")         # join into the final CRLF-terminated ascii envelope
        self.send_response(200)                                        # this endpoint always reports HTTP 200 (job failure is in-band)
        self.send_header("Content-Type", "text/plain; charset=us-ascii") # declare the plain-text ascii body
        self.send_header("Content-Length", str(len(body)))            # required for HTTP/1.1 keep-alive framing
        self.send_header("Access-Control-Allow-Origin", "*")          # allow the HTA's local-origin XHR to read the response
        self.end_headers()                                              # finish the header block
        self.wfile.write(body)                                         # write the envelope body

    def log_message(self, fmt, *args):
        """Suppresses BaseHTTPRequestHandler's default per-request console logging.

        Args:
            fmt (str): unused - printf-style log format from the base class.
            *args: unused - format arguments from the base class.

        Returns:
            None.
        """
        pass   # keep the relay's own console quiet - Console._read_loop already prints traffic


_WATCHDOG_INTERVAL_S = 5                                                # how often _watchdog_loop checks for a live mshta.exe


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
    reliably cleans itself up instead of surviving every ungraceful close.

    Args:
        server (ThreadingHTTPServer): the relay server to shut down once mshta.exe disappears.

    Returns:
        None: runs forever (daemon thread) until it calls server.shutdown() and returns.
    """
    while True:                                                          # loop for the lifetime of the relay process
        time.sleep(_WATCHDOG_INTERVAL_S)                               # poll interval between liveness checks
        try:                                                              # tasklist can fail in unusual environments
            result = subprocess.run(
                ["tasklist", "/FI", "IMAGENAME eq mshta.exe", "/NH"],  # list processes named mshta.exe, no header row
                capture_output=True, text=True, timeout=5,             # capture output, decode as text, bound the wait
                creationflags=subprocess.CREATE_NO_WINDOW,              # avoid a console-window flash for this child process
            )
            if "mshta.exe" not in result.stdout.lower():               # no mshta.exe process found anywhere on the system
                _debug_log("_watchdog_loop: no mshta.exe running - shutting down") # trace the decision to shut down
                server.shutdown()                                        # stop serve_forever()
                return                                                    # end this loop - the relay is stopping
        except Exception as e:                                          # tasklist itself failed for some reason
            _debug_log(f"_watchdog_loop: check failed: {e!r}")         # trace the failure and keep polling regardless


def run_relay(pool, telnet, host, port, default_ip, default_port):
    """Builds and runs the ThreadingHTTPServer for the LEDsTools.hta relay.

    Args:
        pool (ConsolePool): shared per-target UDP console pool.
        telnet (TelnetLink): the SmartTV's persistent telnet link, used by /tcp (default target when no ip is given).
        host (str): address to bind the HTTP server to (always "127.0.0.1" from main()).
        port (int): TCP port for the HTTP server to listen on.
        default_ip (str): fallback UDP target IP for /udp requests that omit ip/port.
        default_port (int): fallback UDP target port for /udp requests that omit ip/port.

    Returns:
        None: blocks in serve_forever() until shutdown, then returns.
    """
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
    for _path in (COMPILER_STATUS_PATH, MONITOR_STATUS_PATH, POWER_STATUS_PATH, POWER_TEST_PATH): # all of this relay's persisted status files
        try:                                                              # the file may not exist, or may be locked
            os.remove(_path)                                            # delete any stale file from a previous process
        except OSError:                                                  # missing or locked - either way, nothing more to do
            pass                                                         # best-effort only
    server = ThreadingHTTPServer((host, port), RelayHandler)          # one thread per request, so a slow op never blocks polling
    server.pool = pool                                                  # attach the shared console pool for handlers to use
    server.telnet = telnet                                              # attach the SmartTV's persistent telnet link
    server.default_ip = default_ip                                     # attach the fallback UDP target IP
    server.default_port = default_port                                # attach the fallback UDP target port
    # One shared ArduinoCompiler/CompileJob for the process's whole
    # lifetime, not per-request - a compile/flash job spans many HTTP polls
    # (see CompileJob's own docstring), and there's only ever one job at a
    # time regardless of which device it's for. Cheap to create even if
    # compile/flash is never used this session (no subprocess spawned yet).
    server.compiler = ArduinoCompiler(_default_arduino_cli_path())    # process-lifetime compiler wrapper
    server.compile_job = CompileJob(server.compiler)                  # process-lifetime job controller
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
    diffuser_telnet = TelnetLink(BUILD_TARGETS["diffuser"]["ip"], DEFAULT_TELNET_PORT) # the Diffuser's own separate telnet link
    server.monitor = MonitorManager(diffuser_telnet)                  # process-lifetime monitor controller, telnet side bound to the Diffuser
    # Lets _handle_tcp() route a /tcp request to the right device's telnet
    # link by IP, the same way _handle_udp() already does via server.pool -
    # without this, every /tcp call (raw-transport sends, any 'console'-
    # transport command) silently went to server.telnet (the SmartTV) no
    # matter which device it was actually meant for, since /tcp previously
    # had no per-device routing at all. Reuses these exact two TelnetLink
    # instances (not new ones) so this never opens a second, competing
    # connection to either device's single-client Telnet server.
    server.telnet_by_ip = {default_ip: telnet, BUILD_TARGETS["diffuser"]["ip"]: diffuser_telnet} # ip -> TelnetLink, for /tcp routing
    threading.Thread(target=_watchdog_loop, args=(server,), daemon=True).start() # background self-termination watchdog
    print(f"Relay listening on http://{host}:{port}  (POST /udp?ip=..&port=.. , POST /tcp, "
          f"POST /op/compile?device=.. , POST /op/flash?device=.. , POST /op/stop, GET /op/output?since=.. , "
          f"POST /monitor/serial/connect|disconnect, POST /monitor/telnet/connect|disconnect, "
          f"POST /shutdown, GET /health)")                             # human-readable startup banner for the console
    _debug_log(f"--- relay started, listening on {host}:{port}, arduino-cli={server.compiler.arduino_cli_path} ---") # persisted startup trace
    try:                                                                 # serve_forever() blocks until shutdown() is called
        server.serve_forever()                                         # handle requests until stopped
    except KeyboardInterrupt:                                           # Ctrl+C in a console-mode run
        pass                                                             # fall through to the shutdown cleanup below
    finally:                                                             # always release the socket, however the loop ended
        server.shutdown()                                               # ensure the server is fully stopped


def print_help(proto, name=None):
    """Prints the REPL's help text for one command, or the full command list.

    Args:
        proto (Protocol): the loaded protocol table.
        name (str|None): a specific command name to describe, or None for the full list.

    Returns:
        None: prints to stdout as a side effect.
    """
    if name:                                                             # a specific command's help was requested
        entry = proto.by_name.get(name.upper())                        # case-insensitive lookup by opcode name
        if not entry:                                                    # the name doesn't match any known opcode
            print(f"unknown command {name!r}")                         # report the unknown name
            return                                                       # nothing more to print
        fields = ", ".join(f"{f['name']}:{f['type']}" for f in entry["fields"]) or "(no fields)" # describe each field's name:type
        print(f"{name}  [ack={entry['ack']}]  {fields}")               # print the command's ack tier and field list
        return                                                           # done
    print("Commands (opcode name + positional fields, see 'help <name>'):") # header for the full command list
    for n in proto.cmd_names():                                         # every known command name, in table order
        e = proto.by_name[n]                                            # this command's table entry
        fields = ",".join(f["name"] for f in e["fields"])              # comma-joined field names (no types, for brevity)
        print(f"  {n:<28s} {fields}")                                  # print the name (padded) and its fields
    print("\nPresets: select all | select tv | select hb | select none") # remind the user of the LED-selection presets
    print("Other:   raw <hex>   |   help <name>   |   quit")           # remind the user of the remaining REPL commands


def dispatch_line(console, proto, line):
    """Parses and executes one REPL/script command line.

    Args:
        console (Console): the console to send commands through.
        proto (Protocol): the loaded protocol table.
        line (str): the raw input line to parse and execute.

    Returns:
        bool: False if the line requests quitting the REPL/script loop, True otherwise.
    """
    line = line.strip()                                                # trim surrounding whitespace/newline
    if not line or line.startswith("#"):                              # blank line or a comment line
        return True                                                     # nothing to do, keep looping
    parts = line.split()                                               # split into whitespace-separated tokens
    cmd, args = parts[0].lower(), parts[1:]                           # first token is the command, case-insensitive; rest are args

    if cmd in ("quit", "exit"):                                        # either spelling ends the loop
        return False                                                    # signal the caller to stop
    if cmd == "help":                                                   # the built-in help command
        print_help(proto, args[0] if args else None)                  # show either one command's help or the full list
        return True                                                     # keep looping
    if cmd == "raw":                                                    # send a raw hex-encoded frame verbatim
        console.send_raw(args[0])                                      # bypass field encoding entirely
        return True                                                     # keep looping
    if cmd == "select" and args and args[0].lower() in LED_SELECTION_PRESETS: # one of the named LED-selection presets
        mask = LED_SELECTION_PRESETS[args[0].lower()]                 # this preset's fixed selection bitmask
        console.send("LED_SET_SELECTION", [mask.hex()])               # send it as a normal LED_SET_SELECTION command
        return True                                                     # keep looping

    # Case-insensitive opcode lookup by friendly or exact name.
    entry = proto.by_name.get(cmd.upper())                             # look up this command by its uppercased name
    if entry is None:                                                    # not a recognized opcode name
        print(f"unknown command {cmd!r} - try 'help'")                # report the unrecognized command
        return True                                                     # keep looping
    try:                                                                 # field parsing/encoding can raise on bad input
        console.send(entry["name"], args)                              # build and send the frame for this command
    except ValueError as e:                                             # a field failed to parse (bad hex, wrong count, etc.)
        print(f"error: {e}")                                           # report the parse error
    return True                                                          # keep looping regardless of send success


def main():
    """Parses CLI arguments and runs either the REPL, a script, or the HTTP relay.

    Returns:
        None.
    """
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter) # use the module docstring as the help description
    ap.add_argument("--ip", default=DEFAULT_IP, help=f"SmartTV IP (default {DEFAULT_IP})") # UDP target IP for the default console
    ap.add_argument("--port", type=int, default=DEFAULT_PORT, help=f"UDP port (default {DEFAULT_PORT})") # UDP target port for the default console
    ap.add_argument("-c", "--command", action="append", default=[], help="run one command then continue (repeatable)") # one-shot commands to run before the REPL
    ap.add_argument("--script", help="file of commands to run, one per line, before the REPL") # a file of commands to run before the REPL
    ap.add_argument("--exit-after", action="store_true", help="exit after -c/--script commands instead of entering the REPL") # skip the interactive REPL after the above
    ap.add_argument("--no-hello", action="store_true", help="skip the initial HELLO (don't claim ActiveProtocol)") # skip the startup HELLO handshake
    ap.add_argument("--serve", action="store_true", help="run the HTTP relay for LEDsTools.hta instead of the REPL") # run as the HTA's HTTP relay instead of a REPL
    ap.add_argument("--serve-port", type=int, default=DEFAULT_RELAY_PORT, help=f"relay HTTP port (default {DEFAULT_RELAY_PORT})") # TCP port for the HTTP relay
    ap.add_argument("--telnet-port", type=int, default=DEFAULT_TELNET_PORT, help=f"Telnet console port (default {DEFAULT_TELNET_PORT})") # TCP port for the SmartTV's telnet console
    args = ap.parse_args()                                              # parse sys.argv into the namespace above

    proto = Protocol(PROTOCOL_JSON_PATH)                               # load the shared protocol table once
    pool = ConsolePool(proto)                                          # per-target UDP console pool, sharing this one protocol table
    console = pool.get(args.ip, args.port)   # the default/CLI target - relay mode adds more targets (e.g. the Diffuser) lazily as they're requested
    console.quiet = args.serve   # relay mode: HTA does its own frame decoding/display
    print(f"UDP console -> {args.ip}:{args.port}  (protocol_table.json v{proto.version})") # startup banner naming the default target

    if not args.no_hello:                                               # HELLO wasn't explicitly skipped
        dispatch_line(console, proto, "HELLO 1")                       # claim ActiveProtocol and trigger the device's settings/status burst
        time.sleep(0.2)   # let the HELLO burst (settings/status/etc.) land before more output interleaves

    if args.serve:                                                       # relay mode - run the HTTP server instead of a REPL
        telnet = TelnetLink(args.ip, args.telnet_port)                # the SmartTV's persistent telnet link, for /tcp
        run_relay(pool, telnet, "127.0.0.1", args.serve_port, args.ip, args.port) # blocks until the relay shuts down
        console.stop()                                                  # release the default console's background thread
        return                                                           # relay mode never falls through to the REPL below

    for line in args.command:                                          # every -c/--command one-shot line, in order given
        dispatch_line(console, proto, line)                            # execute it immediately

    if args.script:                                                      # a script file was given
        with open(args.script, "r", encoding="utf-8") as f:           # open it for reading
            for line in f:                                              # each line of the script, in order
                if not dispatch_line(console, proto, line):            # execute it; False means "quit" was seen
                    break                                                # stop processing the rest of the script

    if args.exit_after:                                                  # skip the interactive REPL after the above
        deadline = time.monotonic() + 2.0   # drain in-flight ACKs/telemetry before closing
        while console._outstanding and time.monotonic() < deadline:   # wait for pending ACK-tracked commands to resolve
            time.sleep(0.05)                                            # brief poll delay while draining
        time.sleep(0.2)   # grace period for any trailing telemetry with no ACK to wait on
        console.stop()                                                  # release the console's background thread
        return                                                           # exit without entering the REPL

    print("Ready. Type 'help' for commands, 'quit' to exit.")          # interactive-mode banner
    try:                                                                 # the REPL loop runs until quit or Ctrl+C
        while True:                                                      # read-dispatch loop
            try:                                                         # input() can raise EOFError on stdin close
                line = input("> ")                                      # read one line from the user
            except EOFError:                                             # stdin closed (e.g. piped input ran out)
                break                                                     # end the REPL loop
            if not dispatch_line(console, proto, line):                # execute it; False means "quit" was seen
                break                                                     # end the REPL loop
    except KeyboardInterrupt:                                           # Ctrl+C while waiting on input() or a send
        pass                                                             # fall through to the cleanup below
    finally:                                                             # always release the console, however the loop ended
        console.stop()                                                  # release the console's background thread


if __name__ == "__main__":                                              # only run main() when executed directly, not when imported
    main()                                                                # entry point
