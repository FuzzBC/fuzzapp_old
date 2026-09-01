"""network.py - Serial and Telnet communication for FlashConsole

Provides unified interface for both serial port communication and
telnet connections for console monitoring.

File: network.py
Description: SerialConnection and TelnetConnection classes giving
             FlashConsole a shared connect/send/receive/is_online
             interface over either transport, plus standalone helpers for
             listing serial ports, testing a host:port, sending a
             SET_DEBUG_FLAGS UDP command directly, and OS-level ICMP
             pinging.
Author: FuzzBC
Date: 2026-08-27
"""

import codecs                                                           # incremental UTF-8 decoding across partial reads
import serial                                                           # pyserial - serial port I/O
import serial.tools.list_ports                                          # pyserial - serial port enumeration
import socket                                                           # TCP (telnet) and UDP (debug-flags/ping) sockets
import subprocess                                                        # runs the OS 'ping' command
import sys                                                               # platform check for Windows-only console-hiding flags
import threading                                                        # background receive-loop threads
import time                                                              # timestamps for liveness/online tracking
from queue import Queue                                                 # thread-safe handoff of received lines to the UI thread

# Hide the console window ping.exe would otherwise flash on screen every time
# it's launched from this windowless (.pyw) app - same reasoning as
# compiler.py's CREATE_FLAGS.
if sys.platform == 'win32':                                             # Windows-only console-hiding setup for the ping subprocess
    _PING_CREATE_FLAGS = subprocess.CREATE_NO_WINDOW                   # suppress any console window entirely
    _ping_si = subprocess.STARTUPINFO()                                 # startup-info object (kept for parity, no visible window to hide here)
    _ping_si.dwFlags |= subprocess.STARTF_USESHOWWINDOW                # tell Windows to honor wShowWindow below
    _ping_si.wShowWindow = subprocess.SW_HIDE                           # hide it, belt-and-braces alongside CREATE_NO_WINDOW
else:                                                                    # non-Windows platforms
    _PING_CREATE_FLAGS = 0                                              # no special creation flags needed
    _ping_si = None                                                     # no startup-info override needed


# Liveness ping/pong (see the SmartTV firmware's Globals.h LIVENESS_*
# constants and Debug.cpp/Telnet.cpp) - the board can no longer tell "cable
# plugged in" from "someone's actually reading" via DTR alone (both read
# true either way on this board's native USB CDC), so it pings on this
# byte periodically and stops sending after 30s without a reply. Auto-
# replying here, silently and immediately, keeps a live FlashConsole
# session from ever looking idle to the board. isprintable() in
# _receive_loop() already strips this control byte before it reaches the
# console text, so nothing needs to change there.
_LIVENESS_PING_BYTE = 0x05                                              # byte value the firmware sends as a liveness ping
_LIVENESS_PONG_BYTE = 0x06                                              # byte value this tool echoes back as a liveness reply

# How long without ANY received byte (a log line or a liveness ping) before
# is_online() reports False. Board pings every LIVENESS_PING_MS=10s (see
# Globals.h) even with nothing else to say, so 2x that gives one full cycle
# of slack for a delayed/lost packet before flipping the UI to offline.
_ONLINE_TIMEOUT_S = 20.0                                                 # seconds of silence before a connection is considered offline


class SerialConnection:
    """Serial port connection for device communication"""

    def __init__(self, port, baudrate=115200, timeout=1):
        """Initializes serial connection state.

        Args:
            port (str): serial port identifier (e.g. "COM5").
            baudrate (int): baud rate for the connection.
            timeout (float): pyserial read timeout, seconds.

        Returns:
            None.
        """
        self.port = port                                                # serial port identifier
        self.baudrate = baudrate                                        # configured baud rate
        self.timeout = timeout                                          # pyserial read timeout
        self.connection = None                                          # the open serial.Serial object, once connected
        self.running = False                                            # true while the receive thread should keep looping
        self.receive_thread = None                                      # background Thread reading incoming bytes
        self.data_queue = Queue()                                       # queue of decoded, line-split text ready for get_data()
        self.buffer = ""  # Buffer for incomplete lines                # holds a partial (not-yet-newline-terminated) line across reads
        # Incremental decoder keeps partial multi-byte UTF-8 sequences (e.g. a
        # box-drawing char split across two reads) buffered internally instead
        # of mangling each half into a "?" replacement character.
        self._decoder = codecs.getincrementaldecoder('utf-8')(errors='replace') # stateful UTF-8 decoder tolerant of split multi-byte sequences
        # None until the first byte ever arrives - is_online() reads False
        # for that "just connected, nothing heard yet" moment too, same as
        # an actual timeout, rather than defaulting to a false "online".
        self.last_rx_time = None                                        # timestamp of the most recent received byte, or None if none yet

    def is_online(self):
        """Checks last-rx time within the online timeout window.

        Returns:
            bool: True if any byte arrived within _ONLINE_TIMEOUT_S, False otherwise.
        """
        return self.last_rx_time is not None and (time.time() - self.last_rx_time) < _ONLINE_TIMEOUT_S # true only if we've heard something recently

    def connect(self):
        """Opens the serial port, starts the receive thread.

        Returns:
            tuple[bool, str]: (True, "Connected") on success, (False, error_text) on failure.
        """
        try:                                                            # opening the port can fail (busy, missing, permissions)
            self.connection = serial.Serial(                            # open the physical serial port
                port=self.port,
                baudrate=self.baudrate,
                timeout=self.timeout
            )
            self.last_rx_time = None                                    # reset liveness tracking for this fresh connection
            self.running = True                                         # allow the receive loop to run
            self.receive_thread = threading.Thread(target=self._receive_loop, daemon=True) # background thread reading incoming bytes
            self.receive_thread.start()                                 # start it immediately
            return True, "Connected"                                    # report success
        except Exception as e:                                          # port open failed for any reason
            return False, str(e)                                       # report the failure with the exception text

    def disconnect(self):
        """Stops the receive thread, closes the serial connection.

        Returns:
            None.
        """
        self.running = False                                           # signal the receive loop to stop
        if self.receive_thread:                                        # a thread was actually started
            self.receive_thread.join(timeout=1)                        # give it a moment to notice and exit
        if self.connection:                                             # a connection object exists
            try:                                                        # closing can raise if already in a bad state
                self.connection.close()                                 # release the serial port
            except:                                                     # ignore close errors - we're tearing down regardless
                pass                                                     # nothing more to do
            self.connection = None                                     # clear the reference so is_connected() reports False

    def send(self, data):
        """Writes utf-8 encoded data to the serial port.

        Args:
            data (str): text to send.

        Returns:
            tuple[bool, str]: (True, "Sent") on success, (False, error_text) on failure or if not connected.
        """
        if self.connection and self.connection.is_open:                # only attempt a write while genuinely connected
            try:                                                        # the write itself can fail (device unplugged mid-write)
                self.connection.write(data.encode('utf-8'))            # encode and write the bytes
                return True, "Sent"                                     # report success
            except Exception as e:                                      # write failed
                return False, str(e)                                   # report the failure with the exception text
        return False, "Not connected"                                  # no open connection to write to

    def _receive_loop(self):
        """Background thread reads/decodes bytes, handles liveness ping.

        Returns:
            None: pushes decoded lines onto self.data_queue as a side effect until self.running goes False.
        """
        while self.running and self.connection and self.connection.is_open: # loop while still supposed to be running and the port is open
            try:                                                        # any single iteration can raise on a device disconnect
                if self.connection.in_waiting > 0:                     # only read when bytes are actually available
                    data = self.connection.read(self.connection.in_waiting) # read everything currently buffered
                    self.last_rx_time = time.time()                     # any bytes at all count as liveness, even a lone ping byte

                    if _LIVENESS_PING_BYTE in data:                    # the firmware's liveness ping arrived in this chunk
                        try:                                             # replying can fail if the port just dropped
                            self.connection.write(bytes([_LIVENESS_PONG_BYTE])) # echo the pong byte back immediately
                        except Exception:                                # ignore - liveness is best-effort, not critical
                            pass                                         # nothing more to do

                    text = self._decoder.decode(data)                  # incrementally decode this chunk as UTF-8

                    # Clean up control characters and line endings
                    text = text.replace('\r\n', '\n').replace('\r', '\n') # normalise every line ending to a bare \n
                    # Remove problematic control characters but keep newlines and tabs
                    cleaned_text = ''.join(char for char in text if char.isprintable() or char in '\n\t') # strip control bytes (incl. the liveness ping) but keep whitespace

                    if cleaned_text:                                    # only bother buffering if something real remains
                        # Add to buffer and process complete lines
                        self.buffer += cleaned_text                    # append to the carry-over buffer
                        while '\n' in self.buffer:                     # drain every complete line currently buffered
                            line, self.buffer = self.buffer.split('\n', 1) # split off the first complete line, keep the remainder
                            if line.strip():  # Only send non-empty lines # skip blank lines
                                self.data_queue.put(line)                # hand the line to any consumer via get_data()
                time.sleep(0.01)                                         # brief yield so this loop doesn't spin the CPU
            except Exception as e:                                      # something went wrong reading/decoding (e.g. device unplugged)
                if self.running:                                        # only report if this wasn't a deliberate disconnect() shutdown
                    self.data_queue.put(f"Error: {str(e)}")             # surface the error as a synthetic console line
                break                                                    # stop the receive loop either way

    def get_data(self):
        """Drains queued received lines into a list.

        Returns:
            list[str]: every line currently queued, in arrival order.
        """
        data = []                                                       # accumulator for drained lines
        while not self.data_queue.empty():                             # keep draining until the queue is empty
            data.append(self.data_queue.get())                         # pop the next queued line
        return data                                                     # hand back everything drained this call

    def is_connected(self):
        """Checks the connection object is open.

        Returns:
            bool: True if a serial connection exists and reports itself open, False otherwise.
        """
        return self.connection and self.connection.is_open             # true only if we have a connection object and it's open


class TelnetConnection:
    """Telnet connection for console monitoring"""

    def __init__(self, host, port=23, timeout=5):
        """Initializes telnet connection state.

        Args:
            host (str): target device's hostname or IP address.
            port (int): TCP port to connect to.
            timeout (float): socket connect timeout, seconds.

        Returns:
            None.
        """
        self.host = host                                                # target device hostname/IP
        self.port = port                                                # target TCP port
        self.timeout = timeout                                          # socket connect timeout
        self.connection = None                                          # the open socket object, once connected
        self.running = False                                            # true while the receive thread should keep looping
        self.receive_thread = None                                      # background Thread reading incoming bytes
        self.data_queue = Queue()                                       # queue of decoded, line-split text ready for get_data()
        self.buffer = ""  # Buffer for incomplete lines                # holds a partial (not-yet-newline-terminated) line across reads
        self._decoder = codecs.getincrementaldecoder('utf-8')(errors='replace') # stateful UTF-8 decoder tolerant of split multi-byte sequences
        self.last_rx_time = None  # see SerialConnection.is_online()'s comment # timestamp of the most recent received byte, or None if none yet

    def is_online(self):
        """Checks last-rx time within the online timeout window.

        Returns:
            bool: True if any byte arrived within _ONLINE_TIMEOUT_S, False otherwise.
        """
        return self.last_rx_time is not None and (time.time() - self.last_rx_time) < _ONLINE_TIMEOUT_S # true only if we've heard something recently

    def connect(self):
        """Opens a TCP socket to host:port, starts the receive thread.

        Returns:
            tuple[bool, str]: (True, "Connected") on success, (False, error_text) on failure.
        """
        try:                                                            # connecting can fail (refused, timeout, unreachable)
            self.connection = socket.socket(socket.AF_INET, socket.SOCK_STREAM) # create a TCP socket
            self.connection.settimeout(self.timeout)                   # bound how long connect() may block
            self.connection.connect((self.host, self.port))            # attempt the connection
            self.last_rx_time = None                                    # reset liveness tracking for this fresh connection
            self.running = True                                         # allow the receive loop to run
            self.receive_thread = threading.Thread(target=self._receive_loop, daemon=True) # background thread reading incoming bytes
            self.receive_thread.start()                                 # start it immediately
            return True, "Connected"                                    # report success
        except Exception as e:                                          # connection attempt failed
            # socket.socket() above already assigned self.connection before
            # the .connect() call that actually failed - leaving it set here
            # made is_connected() (which just checked "is not None") report
            # a failed/timed-out connection as connected.
            if self.connection:                                         # the socket object exists even though connect() failed
                try:                                                    # closing can raise if already in a bad state
                    self.connection.close()                             # release the socket
                except Exception:                                       # ignore close errors - we're tearing down regardless
                    pass                                                 # nothing more to do
                self.connection = None                                 # clear the reference so is_connected() correctly reports False
            return False, str(e)                                       # report the failure with the exception text

    def disconnect(self):
        """Stops the receive thread, shuts down/closes the socket.

        Returns:
            None.
        """
        self.running = False                                           # signal the receive loop to stop
        if self.receive_thread:                                        # a thread was actually started
            self.receive_thread.join(timeout=1)                        # give it a moment to notice and exit
        if self.connection:                                             # a connection object exists
            try:                                                        # shutdown can raise if the socket's already half-closed
                self.connection.shutdown(socket.SHUT_RDWR)             # signal both directions closed to the peer
            except:                                                     # ignore - best-effort cleanup
                pass                                                     # nothing more to do
            try:                                                        # close can also raise in edge cases
                self.connection.close()                                 # release the socket
            except:                                                     # ignore - we're tearing down regardless
                pass                                                     # nothing more to do
            self.connection = None                                     # clear the reference so is_connected() reports False

    def send(self, data):
        """Sends data plus CRLF over the socket.

        Args:
            data (str): text to send (a trailing CRLF is appended).

        Returns:
            tuple[bool, str]: (True, "Sent") on success, (False, error_text) on failure or if not connected.
        """
        if self.connection:                                             # only attempt a send while a connection object exists
            try:                                                        # the send itself can fail (peer closed, network drop)
                self.connection.sendall((data + "\r\n").encode('utf-8')) # append CRLF (Telnet line convention) and send
                return True, "Sent"                                     # report success
            except Exception as e:                                      # send failed
                return False, str(e)                                   # report the failure with the exception text
        return False, "Not connected"                                  # no connection to send over

    def _receive_loop(self):
        """Background thread reads/decodes bytes, handles liveness ping.

        Returns:
            None: pushes decoded lines onto self.data_queue as a side effect until the connection drops or self.running goes False.
        """
        while self.running and self.connection:                        # loop while still supposed to be running and a socket exists
            try:                                                        # any single iteration can raise on a socket error
                self.connection.settimeout(0.1)                        # short recv timeout so the loop can re-check self.running promptly
                data = self.connection.recv(4096)                      # read up to 4KB from the socket
                if data:                                                 # got some bytes (empty bytes means the peer closed)
                    self.last_rx_time = time.time()                     # any bytes at all count as liveness
                    if _LIVENESS_PING_BYTE in data:                    # the firmware's liveness ping arrived in this chunk
                        try:                                             # replying can fail if the socket just dropped
                            self.connection.sendall(bytes([_LIVENESS_PONG_BYTE])) # echo the pong byte back immediately
                        except Exception:                                # ignore - liveness is best-effort, not critical
                            pass                                         # nothing more to do
                        data = data.replace(bytes([_LIVENESS_PING_BYTE]), b'') # strip the ping byte before decoding as text

                    text = self._decoder.decode(data)                  # incrementally decode this chunk as UTF-8

                    # Normalize line endings
                    text = text.replace('\r\n', '\n').replace('\r', '\n') # normalise every line ending to a bare \n

                    if text:                                             # only bother buffering if something real remains
                        # Add to buffer and process complete lines
                        self.buffer += text                             # append to the carry-over buffer
                        while '\n' in self.buffer:                     # drain every complete line currently buffered
                            line, self.buffer = self.buffer.split('\n', 1) # split off the first complete line, keep the remainder
                            if line.strip():  # Only send non-empty lines # skip blank lines
                                self.data_queue.put(line)                # hand the line to any consumer via get_data()
                else:                                                    # empty recv() - the peer closed the connection
                    break                                                # stop the receive loop
            except socket.timeout:                                     # the short recv timeout expired with nothing to read
                continue                                                 # normal - just loop back and check self.running again
            except Exception as e:                                      # some other socket error occurred
                if self.running:                                        # only report if this wasn't a deliberate disconnect() shutdown
                    self.data_queue.put(f"Error: {str(e)}")             # surface the error as a synthetic console line
                break                                                    # stop the receive loop either way
        # The loop only exits when the connection is gone (peer closed it -
        # e.g. our own firmware dropping this client because a new one just
        # connected - or a real socket error). Without this, is_connected()
        # kept reporting "connected" for a link the server had already torn
        # down, since self.running was otherwise only ever reset by an
        # explicit disconnect() call.
        self.running = False                                            # ensure is_connected() reflects the now-dead connection

    def get_data(self):
        """Drains queued received lines into a list.

        Returns:
            list[str]: every line currently queued, in arrival order.
        """
        data = []                                                       # accumulator for drained lines
        while not self.data_queue.empty():                             # keep draining until the queue is empty
            data.append(self.data_queue.get())                         # pop the next queued line
        return data                                                     # hand back everything drained this call

    def is_connected(self):
        """Checks the running flag and socket presence.

        Returns:
            bool: True if the receive loop is running and a socket object exists, False otherwise.
        """
        # self.running is only set True after a successful connect() and
        # False on disconnect()/receive-loop exit - checking it too (not just
        # "is self.connection an object") is what actually distinguishes a
        # live connection from a failed one, now that connect() also cleans
        # up self.connection on failure.
        return self.running and self.connection is not None            # both conditions must hold for a genuinely live connection


def get_serial_ports():
    """Lists available serial ports via pyserial.

    Returns:
        list[tuple[str, str]]: (device, description) pairs, or an empty list on failure.
    """
    try:                                                                # enumeration can fail on some platforms/driver states
        ports = serial.tools.list_ports.comports()                    # ask pyserial for every known serial port
        return [(port.device, port.description) for port in ports]    # reduce each port object to (device, description)
    except Exception as e:                                              # enumeration failed
        print(f"Error getting serial ports: {e}")                      # log it
        return []                                                       # report no ports available rather than raising


def test_connection(host, port, timeout=2):
    """Checks TCP host:port reachability.

    Args:
        host (str): hostname or IP address to probe.
        port (int): TCP port to probe.
        timeout (float): connect timeout, seconds.

    Returns:
        bool: True if a TCP connection to host:port succeeded, False otherwise.
    """
    try:                                                                # the probe itself can raise (invalid host, etc.)
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)      # create a throwaway TCP socket
        sock.settimeout(timeout)                                       # bound how long the probe may block
        result = sock.connect_ex((host, port))                         # non-raising connect - returns an errno, 0 on success
        sock.close()                                                    # always close the probe socket
        return result == 0                                              # 0 means the connection succeeded
    except:                                                             # anything else went wrong
        return False                                                    # treat as unreachable


def _crc8(data):
    """Dallas/Maxim CRC8, poly 0x31 (bit-reversed form) - matches the
    SmartTV's Proto::Crc8() (protocol_opcodes.cpp) and every Python test
    script this project uses against it exactly.

    Args:
        data (bytes): the bytes to checksum.

    Returns:
        int: the computed CRC8 checksum byte.
    """
    crc = 0                                                             # running checksum, starts at zero
    for b in data:                                                      # walk every input byte
        crc ^= b                                                        # fold this byte into the checksum
        for _ in range(8):                                              # process each of the 8 bits
            crc = (crc >> 1) ^ 0x8C if (crc & 1) else (crc >> 1)       # shift right, XOR the polynomial if the low bit was set
    return crc                                                          # report the final checksum


_SET_DEBUG_FLAGS_OPCODE = 0x46                                          # wire opcode for SET_DEBUG_FLAGS, must match protocol_opcodes.h
_UDP_FLAG_ACK_REQ = 1 << 0                                              # frame flag bit requesting an ACK reply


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

    Args:
        ip (str): target SmartTV's IP address.
        module (int): DBG::Module index to target.
        normal (bool|int): new normal-tier debug flag state.
        verbose (bool|int): new verbose-tier debug flag state.
        port (int): UDP port to bind/send on (the SmartTV's fixed AppLink port).
        timeout (float): how long to wait for an ACK reply, seconds.

    Returns:
        tuple[bool, str]: (ok, message) - ok is True on a clamped/no-reply-expected
            send too, only False on an actual socket/build error.
    """
    seq = int(time.time()) % 200 + 1                                    # cheap rolling sequence number, 1..200
    body = bytes([0xF2, _UDP_FLAG_ACK_REQ, seq, _SET_DEBUG_FLAGS_OPCODE, # frame header: magic, flags, seq, opcode
                  module & 0xFF, 1 if normal else 0, 1 if verbose else 0]) # payload: module id, normal flag, verbose flag
    frame = body + bytes([_crc8(body)])                                # append the CRC8 checksum over the header+payload

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)            # create the UDP socket used for this one call
    try:                                                                # ensure the socket is always closed via the finally below
        try:                                                            # binding to the fixed port may already be taken
            sock.bind(('0.0.0.0', port))                                # bind so the SmartTV's reply lands on this same socket
        except OSError:                                                 # port already owned by another local tool
            pass  # port already owned by another local tool - fire-and-forget below # fall through and send anyway, just without a bound reply port
        sock.settimeout(timeout)                                        # bound how long to wait for a reply
        sock.sendto(frame, (ip, port))                                  # send the SET_DEBUG_FLAGS frame
        try:                                                            # waiting for the ACK reply
            reply, _ = sock.recvfrom(300)                               # attempt to read a reply frame
            if len(reply) >= 5 and reply[0] == 0xF2 and reply[3] == 0x00: # a plausible ACK frame (magic ok, opcode 0x00 = ACK)
                result = reply[4] if len(reply) > 4 else 0xFF          # extract the AckResult byte, defaulting to 0xFF if missing
                return (result == 0, f'ACK result={result}')           # ok only if the result byte was 0 (AckResult::OK)
            return (True, 'sent (no ACK decoded)')                     # got something, but not a recognisable ACK - still counted as sent
        except socket.timeout:                                          # no reply arrived in time
            return (True, 'sent (no reply within timeout)')            # not a failure - see the docstring's "minor loss of confirmation" note
    except OSError as e:                                                 # sending itself failed (real network/socket error)
        return (False, str(e))                                          # report the failure with the exception text
    finally:                                                            # always clean up the socket
        sock.close()                                                    # release it regardless of outcome


def ping_host(host, timeout_ms=1000):
    """ICMP ping via the OS 'ping' command (no raw sockets, so no admin
    rights needed on Windows). This checks basic network/WiFi reachability
    at the OS level - an ESP8266 answers ping as soon as it has an IP,
    before its own sketch has even finished setup(), so it reports "online"
    sooner than a TCP probe against an application-level port (telnet,
    OTA, ...) would, especially right after a reboot.

    Args:
        host (str): hostname or IP address to ping.
        timeout_ms (int): per-packet wait timeout, milliseconds.

    Returns:
        bool: True if at least one of the two pings got a reply, False otherwise.
    """
    # 2 packets, not 1 - a single dropped ICMP echo (common enough on WiFi)
    # would otherwise read as "offline" when the device is actually fine.
    if sys.platform == 'win32':                                        # Windows ping.exe argument syntax
        cmd = ['ping', '-n', '2', '-w', str(timeout_ms), host]         # -n count, -w per-reply timeout in ms
    else:                                                                # POSIX ping argument syntax
        cmd = ['ping', '-c', '2', '-W', str(max(1, timeout_ms // 1000)), host] # -c count, -W per-reply timeout in whole seconds (min 1)
    try:                                                                # the ping subprocess itself can fail to launch/time out
        result = subprocess.run(                                        # run the OS ping command synchronously
            cmd, capture_output=True, text=True, encoding='utf-8', errors='replace',
            timeout=(timeout_ms / 1000) * 2 + 2,                       # overall subprocess timeout, generous vs. the 2-packet per-reply budget
            creationflags=_PING_CREATE_FLAGS, startupinfo=_ping_si     # apply the Windows console-hiding flags
        )
        # Windows' ping.exe can return 0 even for "Destination host
        # unreachable" replies (from an intermediate router, not the target),
        # so confirm an actual reply from the host rather than trusting the
        # exit code alone. Any one of the 2 packets getting a reply counts.
        return 'ttl=' in result.stdout.lower()                         # a genuine echo reply always includes a TTL field
    except Exception:                                                   # ping failed to run, timed out, or otherwise errored
        return False                                                    # treat as unreachable
