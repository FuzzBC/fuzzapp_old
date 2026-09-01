"""network.py - live Serial monitor for ledstools_console.py's MonitorManager.

SerialConnection is copied verbatim from _rmk_Compiler/.res/network.py (same
liveness ping/pong handling the SmartTV firmware expects - see the constants
below) - only the Telnet half of that file is dropped here, since the
Diffuser's live monitor reuses ledstools_console.py's own persistent
TelnetLink instead of opening a second connection (see MonitorManager's
docstring for why: the device only accepts one Telnet client at a time).

File: network.py
Description: Trimmed copy of _rmk_Compiler/.res/network.py carrying only
             SerialConnection - the SmartTV's live serial monitor
             transport for this HTA's relay. No TelnetConnection here;
             see the module docstring above for why.
Author: FuzzBC
Date: 2026-08-27
"""

import codecs                                                           # incremental UTF-8 decoding across partial reads
import serial                                                           # pyserial - serial port I/O
import time                                                              # brief poll-loop sleep
import threading                                                        # background receive-loop thread
from queue import Queue                                                 # thread-safe handoff of received lines to the consumer

# Liveness ping/pong (see the SmartTV firmware's Globals.h LIVENESS_*
# constants and Debug.cpp/Telnet.cpp) - the board can no longer tell "cable
# plugged in" from "someone's actually reading" via DTR alone (both read
# true either way on this board's native USB CDC), so it pings on this byte
# periodically and stops sending after 30s without a reply. Auto-replying
# here, silently and immediately, keeps a live monitor session from ever
# looking idle to the board. isprintable() in _receive_loop() already strips
# this control byte before it reaches the console text, so nothing needs to
# change there.
_LIVENESS_PING_BYTE = 0x05                                              # byte value the firmware sends as a liveness ping
_LIVENESS_PONG_BYTE = 0x06                                              # byte value this tool echoes back as a liveness reply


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

    def connect(self):
        """Opens the serial port and starts receive thread.

        Returns:
            tuple[bool, str]: (True, "Connected") on success, (False, error_text) on failure.
        """
        try:                                                            # opening the port can fail (busy, missing, permissions)
            self.connection = serial.Serial(                            # open the physical serial port
                port=self.port,
                baudrate=self.baudrate,
                timeout=self.timeout
            )
            self.running = True                                         # allow the receive loop to run
            self.receive_thread = threading.Thread(target=self._receive_loop, daemon=True) # background thread reading incoming bytes
            self.receive_thread.start()                                 # start it immediately
            return True, "Connected"                                    # report success
        except Exception as e:                                          # port open failed for any reason
            return False, str(e)                                       # report the failure with the exception text

    def disconnect(self):
        """Stops receive thread and closes port.

        Returns:
            None.
        """
        self.running = False                                           # signal the receive loop to stop
        if self.receive_thread:                                        # a thread was actually started
            self.receive_thread.join(timeout=1)                        # give it a moment to notice and exit
        if self.connection:                                             # a connection object exists
            try:                                                        # closing can raise if already in a bad state
                self.connection.close()                                 # release the serial port
            except Exception:                                           # ignore close errors - we're tearing down regardless
                pass                                                     # nothing more to do
            self.connection = None                                     # clear the reference so is_connected() reports False

    def _receive_loop(self):
        """Background thread reading/decoding/queuing lines.

        Returns:
            None: pushes decoded lines onto self.data_queue as a side effect until self.running goes False.
        """
        while self.running and self.connection and self.connection.is_open: # loop while still supposed to be running and the port is open
            try:                                                        # any single iteration can raise on a device disconnect
                if self.connection.in_waiting > 0:                     # only read when bytes are actually available
                    data = self.connection.read(self.connection.in_waiting) # read everything currently buffered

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
        """Drains queued received lines.

        Returns:
            list[str]: every line currently queued, in arrival order.
        """
        data = []                                                       # accumulator for drained lines
        while not self.data_queue.empty():                             # keep draining until the queue is empty
            data.append(self.data_queue.get())                         # pop the next queued line
        return data                                                     # hand back everything drained this call

    def is_connected(self):
        """Checks if port is open.

        Returns:
            bool: True if a serial connection exists and reports itself open, False otherwise.
        """
        return self.connection is not None and self.connection.is_open # true only if we have a connection object and it's open
