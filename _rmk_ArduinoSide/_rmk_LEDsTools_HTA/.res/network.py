"""network.py - live Serial monitor for ledstools_console.py's MonitorManager.

SerialConnection is copied verbatim from _rmk_Compiler/.res/network.py (same
liveness ping/pong handling the SmartTV firmware expects - see the constants
below) - only the Telnet half of that file is dropped here, since the
Diffuser's live monitor reuses ledstools_console.py's own persistent
TelnetLink instead of opening a second connection (see MonitorManager's
docstring for why: the device only accepts one Telnet client at a time).
"""

import codecs
import serial
import time
import threading
from queue import Queue

# Liveness ping/pong (see the SmartTV firmware's Globals.h LIVENESS_*
# constants and Debug.cpp/Telnet.cpp) - the board can no longer tell "cable
# plugged in" from "someone's actually reading" via DTR alone (both read
# true either way on this board's native USB CDC), so it pings on this byte
# periodically and stops sending after 30s without a reply. Auto-replying
# here, silently and immediately, keeps a live monitor session from ever
# looking idle to the board. isprintable() in _receive_loop() already strips
# this control byte before it reaches the console text, so nothing needs to
# change there.
_LIVENESS_PING_BYTE = 0x05
_LIVENESS_PONG_BYTE = 0x06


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

    def connect(self):
        """Open serial connection"""
        try:
            self.connection = serial.Serial(
                port=self.port,
                baudrate=self.baudrate,
                timeout=self.timeout
            )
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
            except Exception:
                pass
            self.connection = None

    def _receive_loop(self):
        """Background thread to receive data"""
        while self.running and self.connection and self.connection.is_open:
            try:
                if self.connection.in_waiting > 0:
                    data = self.connection.read(self.connection.in_waiting)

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
        return self.connection is not None and self.connection.is_open
