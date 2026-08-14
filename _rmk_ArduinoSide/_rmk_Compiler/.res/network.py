"""network.py - Serial and Telnet communication for FlashConsole

Provides unified interface for both serial port communication and
telnet connections for console monitoring.
"""

import codecs
import serial
import serial.tools.list_ports
import socket
import subprocess
import sys
import threading
import time
from queue import Queue

# Hide the console window ping.exe would otherwise flash on screen every time
# it's launched from this windowless (.pyw) app - same reasoning as
# compiler.py's CREATE_FLAGS.
if sys.platform == 'win32':
    _PING_CREATE_FLAGS = subprocess.CREATE_NO_WINDOW
    _ping_si = subprocess.STARTUPINFO()
    _ping_si.dwFlags |= subprocess.STARTF_USESHOWWINDOW
    _ping_si.wShowWindow = subprocess.SW_HIDE
else:
    _PING_CREATE_FLAGS = 0
    _ping_si = None


# Liveness ping/pong (see the SmartTV firmware's Globals.h LIVENESS_*
# constants and Debug.cpp/Telnet.cpp) - the board can no longer tell "cable
# plugged in" from "someone's actually reading" via DTR alone (both read
# true either way on this board's native USB CDC), so it pings on this
# byte periodically and stops sending after 30s without a reply. Auto-
# replying here, silently and immediately, keeps a live FlashConsole
# session from ever looking idle to the board. isprintable() in
# _receive_loop() already strips this control byte before it reaches the
# console text, so nothing needs to change there.
_LIVENESS_PING_BYTE = 0x05
_LIVENESS_PONG_BYTE = 0x06

# How long without ANY received byte (a log line or a liveness ping) before
# is_online() reports False. Board pings every LIVENESS_PING_MS=10s (see
# Globals.h) even with nothing else to say, so 2x that gives one full cycle
# of slack for a delayed/lost packet before flipping the UI to offline.
_ONLINE_TIMEOUT_S = 20.0


class SerialConnection:
    """Serial port connection for device communication"""

    def __init__(self, port, baudrate=115200, timeout=1):
        self.port = port
        self.baudrate = baudrate
        self.timeout = timeout
        self.connection = None
        self.running = False
        self.receive_thread = None
        self.data_queue = Queue()
        self.buffer = ""  # Buffer for incomplete lines
        # Incremental decoder keeps partial multi-byte UTF-8 sequences (e.g. a
        # box-drawing char split across two reads) buffered internally instead
        # of mangling each half into a "?" replacement character.
        self._decoder = codecs.getincrementaldecoder('utf-8')(errors='replace')
        # None until the first byte ever arrives - is_online() reads False
        # for that "just connected, nothing heard yet" moment too, same as
        # an actual timeout, rather than defaulting to a false "online".
        self.last_rx_time = None

    def is_online(self):
        """True if any byte (log line or liveness ping) arrived within
        _ONLINE_TIMEOUT_S - see that constant's comment."""
        return self.last_rx_time is not None and (time.time() - self.last_rx_time) < _ONLINE_TIMEOUT_S

    def connect(self):
        """Open serial connection"""
        try:
            self.connection = serial.Serial(
                port=self.port,
                baudrate=self.baudrate,
                timeout=self.timeout
            )
            self.last_rx_time = None
            self.running = True
            self.receive_thread = threading.Thread(target=self._receive_loop, daemon=True)
            self.receive_thread.start()
            return True, "Connected"
        except Exception as e:
            return False, str(e)
            
    def disconnect(self):
        """Close serial connection"""
        self.running = False
        if self.receive_thread:
            self.receive_thread.join(timeout=1)
        if self.connection:
            try:
                self.connection.close()
            except:
                pass
            self.connection = None
            
    def send(self, data):
        """Send data to serial port"""
        if self.connection and self.connection.is_open:
            try:
                self.connection.write(data.encode('utf-8'))
                return True, "Sent"
            except Exception as e:
                return False, str(e)
        return False, "Not connected"
        
    def _receive_loop(self):
        """Background thread to receive data"""
        while self.running and self.connection and self.connection.is_open:
            try:
                if self.connection.in_waiting > 0:
                    data = self.connection.read(self.connection.in_waiting)
                    self.last_rx_time = time.time()

                    if _LIVENESS_PING_BYTE in data:
                        try:
                            self.connection.write(bytes([_LIVENESS_PONG_BYTE]))
                        except Exception:
                            pass

                    text = self._decoder.decode(data)

                    # Clean up control characters and line endings
                    text = text.replace('\r\n', '\n').replace('\r', '\n')
                    # Remove problematic control characters but keep newlines and tabs
                    cleaned_text = ''.join(char for char in text if char.isprintable() or char in '\n\t')
                    
                    if cleaned_text:
                        # Add to buffer and process complete lines
                        self.buffer += cleaned_text
                        while '\n' in self.buffer:
                            line, self.buffer = self.buffer.split('\n', 1)
                            if line.strip():  # Only send non-empty lines
                                self.data_queue.put(line)
                time.sleep(0.01)
            except Exception as e:
                if self.running:
                    self.data_queue.put(f"Error: {str(e)}")
                break
                
    def get_data(self):
        """Get received data from queue"""
        data = []
        while not self.data_queue.empty():
            data.append(self.data_queue.get())
        return data
        
    def is_connected(self):
        """Check if connected"""
        return self.connection and self.connection.is_open


class TelnetConnection:
    """Telnet connection for console monitoring"""
    
    def __init__(self, host, port=23, timeout=5):
        self.host = host
        self.port = port
        self.timeout = timeout
        self.connection = None
        self.running = False
        self.receive_thread = None
        self.data_queue = Queue()
        self.buffer = ""  # Buffer for incomplete lines
        self._decoder = codecs.getincrementaldecoder('utf-8')(errors='replace')
        self.last_rx_time = None  # see SerialConnection.is_online()'s comment

    def is_online(self):
        """True if any byte (log line or liveness ping) arrived within
        _ONLINE_TIMEOUT_S - see that constant's comment."""
        return self.last_rx_time is not None and (time.time() - self.last_rx_time) < _ONLINE_TIMEOUT_S

    def connect(self):
        """Open telnet connection"""
        try:
            self.connection = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            self.connection.settimeout(self.timeout)
            self.connection.connect((self.host, self.port))
            self.last_rx_time = None
            self.running = True
            self.receive_thread = threading.Thread(target=self._receive_loop, daemon=True)
            self.receive_thread.start()
            return True, "Connected"
        except Exception as e:
            # socket.socket() above already assigned self.connection before
            # the .connect() call that actually failed - leaving it set here
            # made is_connected() (which just checked "is not None") report
            # a failed/timed-out connection as connected.
            if self.connection:
                try:
                    self.connection.close()
                except Exception:
                    pass
                self.connection = None
            return False, str(e)
            
    def disconnect(self):
        """Close telnet connection"""
        self.running = False
        if self.receive_thread:
            self.receive_thread.join(timeout=1)
        if self.connection:
            try:
                self.connection.shutdown(socket.SHUT_RDWR)
            except:
                pass
            try:
                self.connection.close()
            except:
                pass
            self.connection = None
            
    def send(self, data):
        """Send data to telnet server"""
        if self.connection:
            try:
                self.connection.sendall((data + "\r\n").encode('utf-8'))
                return True, "Sent"
            except Exception as e:
                return False, str(e)
        return False, "Not connected"
        
    def _receive_loop(self):
        """Background thread to receive data"""
        while self.running and self.connection:
            try:
                self.connection.settimeout(0.1)
                data = self.connection.recv(4096)
                if data:
                    self.last_rx_time = time.time()
                    if _LIVENESS_PING_BYTE in data:
                        try:
                            self.connection.sendall(bytes([_LIVENESS_PONG_BYTE]))
                        except Exception:
                            pass
                        data = data.replace(bytes([_LIVENESS_PING_BYTE]), b'')

                    text = self._decoder.decode(data)

                    # Normalize line endings
                    text = text.replace('\r\n', '\n').replace('\r', '\n')
                    
                    if text:
                        # Add to buffer and process complete lines
                        self.buffer += text
                        while '\n' in self.buffer:
                            line, self.buffer = self.buffer.split('\n', 1)
                            if line.strip():  # Only send non-empty lines
                                self.data_queue.put(line)
                else:
                    break
            except socket.timeout:
                continue
            except Exception as e:
                if self.running:
                    self.data_queue.put(f"Error: {str(e)}")
                break
        # The loop only exits when the connection is gone (peer closed it -
        # e.g. our own firmware dropping this client because a new one just
        # connected - or a real socket error). Without this, is_connected()
        # kept reporting "connected" for a link the server had already torn
        # down, since self.running was otherwise only ever reset by an
        # explicit disconnect() call.
        self.running = False

    def get_data(self):
        """Get received data from queue"""
        data = []
        while not self.data_queue.empty():
            data.append(self.data_queue.get())
        return data
        
    def is_connected(self):
        """Check if connected"""
        # self.running is only set True after a successful connect() and
        # False on disconnect()/receive-loop exit - checking it too (not just
        # "is self.connection an object") is what actually distinguishes a
        # live connection from a failed one, now that connect() also cleans
        # up self.connection on failure.
        return self.running and self.connection is not None


def get_serial_ports():
    """Get list of available serial ports"""
    try:
        ports = serial.tools.list_ports.comports()
        return [(port.device, port.description) for port in ports]
    except Exception as e:
        print(f"Error getting serial ports: {e}")
        return []


def test_connection(host, port, timeout=2):
    """Test if a host:port is reachable"""
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.settimeout(timeout)
        result = sock.connect_ex((host, port))
        sock.close()
        return result == 0
    except:
        return False


def _crc8(data):
    """Dallas/Maxim CRC8, poly 0x31 (bit-reversed form) - matches the
    SmartTV's Proto::Crc8() (protocol_opcodes.cpp) and every Python test
    script this project uses against it exactly."""
    crc = 0
    for b in data:
        crc ^= b
        for _ in range(8):
            crc = (crc >> 1) ^ 0x8C if (crc & 1) else (crc >> 1)
    return crc


_SET_DEBUG_FLAGS_OPCODE = 0x46
_UDP_FLAG_ACK_REQ = 1 << 0


def send_debug_flags(ip, module, normal, verbose, port=8472, timeout=0.3):
    """Sends SET_DEBUG_FLAGS (opcode 0x46) directly to the SmartTV over UDP -
    module = DebugConfig.h's DBG::Module index (0=NET..14=TASK), normal/
    verbose = 0 or 1. Wire format: magic(0xF2) + flags + seq + opcode +
    module + normal + verbose + crc8, same frame every other tool in this
    project builds (see testmode_console.py, TestMode.hta's protocol.js).

    Binds to the SmartTV's fixed UDP port first (the firmware always
    replies to that port, not the ephemeral source port a plain send()
    would use) so the ACK can be read back; if that port's already taken
    - e.g. testmode_console.py --serve is running - falls back to an
    ephemeral port and sends fire-and-forget, no ACK. Either way the
    module's actual log output still shows up on whatever Serial/Telnet
    connection is already open, so a missed ACK here is only a minor loss
    of "did it work" confirmation, not of the effect itself.

    Returns (ok, message) - ok is True on a clamped/no-reply-expected
    send too, only False on an actual socket/build error.
    """
    seq = int(time.time()) % 200 + 1
    body = bytes([0xF2, _UDP_FLAG_ACK_REQ, seq, _SET_DEBUG_FLAGS_OPCODE,
                  module & 0xFF, 1 if normal else 0, 1 if verbose else 0])
    frame = body + bytes([_crc8(body)])

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        try:
            sock.bind(('0.0.0.0', port))
        except OSError:
            pass  # port already owned by another local tool - fire-and-forget below
        sock.settimeout(timeout)
        sock.sendto(frame, (ip, port))
        try:
            reply, _ = sock.recvfrom(300)
            if len(reply) >= 5 and reply[0] == 0xF2 and reply[3] == 0x00:
                result = reply[4] if len(reply) > 4 else 0xFF
                return (result == 0, f'ACK result={result}')
            return (True, 'sent (no ACK decoded)')
        except socket.timeout:
            return (True, 'sent (no reply within timeout)')
    except OSError as e:
        return (False, str(e))
    finally:
        sock.close()


def ping_host(host, timeout_ms=1000):
    """ICMP ping via the OS 'ping' command (no raw sockets, so no admin
    rights needed on Windows). This checks basic network/WiFi reachability
    at the OS level - an ESP8266 answers ping as soon as it has an IP,
    before its own sketch has even finished setup(), so it reports "online"
    sooner than a TCP probe against an application-level port (telnet,
    OTA, ...) would, especially right after a reboot."""
    # 2 packets, not 1 - a single dropped ICMP echo (common enough on WiFi)
    # would otherwise read as "offline" when the device is actually fine.
    if sys.platform == 'win32':
        cmd = ['ping', '-n', '2', '-w', str(timeout_ms), host]
    else:
        cmd = ['ping', '-c', '2', '-W', str(max(1, timeout_ms // 1000)), host]
    try:
        result = subprocess.run(
            cmd, capture_output=True, text=True, encoding='utf-8', errors='replace',
            timeout=(timeout_ms / 1000) * 2 + 2,
            creationflags=_PING_CREATE_FLAGS, startupinfo=_ping_si
        )
        # Windows' ping.exe can return 0 even for "Destination host
        # unreachable" replies (from an intermediate router, not the target),
        # so confirm an actual reply from the host rather than trusting the
        # exit code alone. Any one of the 2 packets getting a reply counts.
        return 'ttl=' in result.stdout.lower()
    except Exception:
        return False
