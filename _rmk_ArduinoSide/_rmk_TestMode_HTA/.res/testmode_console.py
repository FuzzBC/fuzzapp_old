#!/usr/bin/env python3
"""testmode_console.py - Persistent, fast UDP console for the SmartTV R4 (rmk).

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
    python testmode_console.py                      # interactive REPL
    python testmode_console.py --ip 192.168.1.202
    python testmode_console.py -c "color 255 120 0" -c "brightness 40"
    python testmode_console.py --script commands.txt # run a file, then REPL
    python testmode_console.py --script commands.txt --exit-after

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
import json
import os
import socket
import sys
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
# This script lives in TestMode.hta's .res folder (net.js launches it from
# there - see tryLaunchRelay()), so _rmk_Shared is two levels up, not one.
PROTOCOL_JSON_PATH = os.path.join(SCRIPT_DIR, "..", "..", "_rmk_Shared", "protocol_table.json")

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

    def do_GET(self):
        if urllib.parse.urlsplit(self.path).path == "/health":
            body = b"OK"
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; charset=us-ascii")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()
            self.wfile.write(body)
            return
        self._envelope(404, "ERROR", message="not found")

    def do_POST(self):
        path = urllib.parse.urlsplit(self.path).path
        try:
            if path == "/udp":
                self._handle_udp()
            elif path == "/tcp":
                self._handle_tcp()
            else:
                self._envelope(404, "ERROR", message="not found")
        except Exception as e:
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

    def log_message(self, fmt, *args):
        pass   # keep the relay's own console quiet - Console._read_loop already prints traffic


def run_relay(pool, telnet, host, port, default_ip, default_port):
    server = ThreadingHTTPServer((host, port), RelayHandler)
    server.pool = pool
    server.telnet = telnet
    server.default_ip = default_ip
    server.default_port = default_port
    print(f"Relay listening on http://{host}:{port}  (POST /udp?ip=..&port=.. , POST /tcp, GET /health)")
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
    ap.add_argument("--serve", action="store_true", help="run the HTTP relay for TestMode.hta instead of the REPL")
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
