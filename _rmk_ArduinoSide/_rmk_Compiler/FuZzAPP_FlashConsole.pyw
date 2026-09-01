"""FuZzAPP_FlashConsole.pyw - Flash Console for SmartTV and Diffuser

Top device selection buttons for Smart TV R4 Wifi and Diffuser - WeMos D1 Mini.
Build/flash controls and docked console on the right.
Console source toggle: Serial ↔ Telnet.

File: FuZzAPP_FlashConsole.pyw
Description: Tkinter GUI application wrapping ArduinoCompiler (compiler.py)
             and SerialConnection/TelnetConnection (network.py) into a
             single dark-themed Flash Console: per-device compile/flash
             controls with live progress, a combined Serial+Telnet device
             console with liveness indicators, a per-module SmartTV debug
             flags panel, and automatic reconnect-after-flash handling for
             both transports.
Author: FuzzBC
Date: 2026-08-27
"""

import atexit                                                           # registers the single-instance lock-file cleanup on exit
import os                                                                # path handling
import subprocess                                                        # taskkill (single-instance enforcement)
import sys                                                               # platform check for Windows-only console-hiding flags
import time                                                              # timestamps for logging and reconnect budgets
import threading                                                        # worker threads for compile/flash/reconnect/status-check operations
import re                                                                # OTA password extraction, progress-percentage parsing
import tkinter as tk                                                    # base Tk widgets
from tkinter import ttk, scrolledtext, filedialog                      # themed widgets, scrollable text, file-open dialog

# Add .res to path for imports
res_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), '.res') # this app's resource/module directory
sys.path.insert(0, res_path)                                            # make network.py/compiler.py importable
from network import SerialConnection, TelnetConnection, get_serial_ports, ping_host, send_debug_flags # transport classes and helpers
from compiler import ArduinoCompiler                                    # arduino-cli/espota.py wrapper

_LOCK_FILE = os.path.join(res_path, '.flashconsole.lock')              # single-instance lock file path


def _load_ota_password():
    """Read OTA_PASSWORD_VALUE out of the shared, gitignored
    ../_rmk_Shared/WiFiCredentials.h (same file the _rmk_ Arduino sketches
    read their WiFi/OTA credentials from - see WiFiCredentials.h.example)
    so the OTA password lives in exactly one place. Returns None if that
    file hasn't been created yet (fresh clone before copying the example).

    Returns:
        str|None: the OTA password string if found, None if the credentials file is missing or the value isn't present.
    """
    creds_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', '_rmk_Shared', 'WiFiCredentials.h') # path to the shared credentials header
    try:                                                                # the file may not exist yet on a fresh clone
        with open(creds_path, 'r', encoding='utf-8') as f:             # open the credentials header for reading
            text = f.read()                                             # read its full contents
    except OSError:                                                     # file missing/unreadable
        return None                                                     # report no password available
    m = re.search(r'OTA_PASSWORD_VALUE\s+"([^"]*)"', text)             # find the #define's quoted string value
    return m.group(1) if m else None                                   # return the captured password, or None if the pattern wasn't found

if sys.platform == 'win32':                                             # Windows-only console-hiding setup for taskkill
    _TASKKILL_FLAGS = subprocess.CREATE_NO_WINDOW                      # suppress any console window from the taskkill call
else:                                                                    # non-Windows platforms
    _TASKKILL_FLAGS = 0                                                 # no special creation flags needed


def _enforce_single_instance():
    """Kill any previously-running FlashConsole so only one instance is ever
    open. Two live instances fighting over the same COM port / device state
    is what caused a stale, pre-update window to be mistaken for a fresh one.

    Returns:
        None: kills a prior instance and writes this process's PID to the lock file as a side effect.
    """
    try:                                                                # reading/parsing a stale or corrupt lock file must never crash startup
        if os.path.exists(_LOCK_FILE):                                 # a lock file from a previous run exists
            old_pid = open(_LOCK_FILE).read().strip()                  # read the PID it recorded
            if old_pid.isdigit() and int(old_pid) != os.getpid():      # a real, different PID (not garbage, not ourselves)
                subprocess.run(['taskkill', '/PID', old_pid, '/F'],    # force-kill that prior instance
                              capture_output=True, creationflags=_TASKKILL_FLAGS)
    except Exception:                                                  # anything went wrong reading/killing
        pass  # best-effort - a stale/unreadable lock file must never block startup # swallow and continue starting up regardless

    try:                                                                # writing the lock file can fail too (permissions, disk full)
        with open(_LOCK_FILE, 'w') as f:                                # open/create the lock file for writing
            f.write(str(os.getpid()))                                  # record this process's own PID
    except Exception:                                                  # write failed
        pass                                                            # best-effort - not fatal if the lock file can't be written

    atexit.register(_release_single_instance_lock)                     # ensure the lock file is cleaned up on normal exit


def _release_single_instance_lock():
    """Removes the lock file if it's owned by this process.

    Returns:
        None: deletes _LOCK_FILE as a side effect if this process still owns it.
    """
    try:                                                                # the lock file may already be gone or unreadable
        if open(_LOCK_FILE).read().strip() == str(os.getpid()):        # only remove it if it still names THIS process
            os.remove(_LOCK_FILE)                                      # delete the lock file
    except Exception:                                                  # anything went wrong (missing file, race, permissions)
        pass                                                            # best-effort cleanup - never raise on exit

# Theme: dark graphite, professional & low-glare (matching TestMode)
BG = '#1b1e24'                                                          # main window background
BG_SIDEBAR = '#14171c'                                                  # header/sidebar background
BG_ROW_HOVER = '#252a32'                                                # hovered-row background
BG_ROW_SELECTED = '#20344a'                                             # selected-row / active-device background
BG_PANEL = '#191c22'                                                    # panel/card group background
BG_CARD = '#20242b'                                                     # inner card background
BG_FIELD = '#262b33'                                                    # input field background
BG_BTN = '#282d36'                                                      # button background
BG_BTN_HOVER = '#343a44'                                                # hovered/pressed button background
CELL_BG = '#262b33'                                                     # table-cell background (kept for parity, not directly used below)
BORDER = '#343841'                                                      # default border colour
BORDER_STRONG = '#464c57'                                               # stronger border colour (kept for parity)
TEXT = '#e6e4de'                                                        # primary text colour
TEXT_SECONDARY = '#b6b3ac'                                              # secondary/label text colour
TEXT_MUTED = '#82807a'                                                  # muted/disabled text colour
WHITE = '#f4f3ef'                                                       # near-white accent text
ACCENT_BLUE = '#6fa3d8'                                                 # focus/accent blue
ACCENT_GREEN = '#7cb87c'                                                # success/online green
ACCENT_RED = '#d98a8a'                                                  # error/offline red
ACCENT_AMBER = '#d9b877'                                                # warning/sent-command amber
ACCENT_PURPLE = '#a693d1'                                               # purple accent (kept for parity)
BTN_GREEN_BG = '#203a28'                                                # green-button background (kept for parity)
BTN_GREEN_FG = '#8fd39a'                                                # green-button foreground (kept for parity)
BTN_GREEN_ACTIVE = '#2a4a34'                                            # green-button active background (kept for parity)


class Device:
    """Device configuration"""
    def __init__(self, device_id, name, button_text, device_type, sketch_path,
                 serial_port=None, ip=None, port=None, telnet_port=None, fqbn="arduino:avr:uno",
                 baud=115200, ota_password=None):
        """Stores device configuration fields.

        Args:
            device_id (str): short unique id for this device.
            name (str): display name.
            button_text (str): text shown on this device's selection button.
            device_type (str): 'serial' or 'wifi' - which flash path this device uses.
            sketch_path (str): path to this device's .ino sketch.
            serial_port (str|None): default serial port, if device_type is 'serial'.
            ip (str|None): default IP address, if device_type is 'wifi'.
            port (int|None): OTA/flash port, if device_type is 'wifi'.
            telnet_port (int|None): Telnet console port for this device.
            fqbn (str): fully-qualified board name to compile/flash for.
            baud (int): default serial baud rate.
            ota_password (str|None): OTA password for a WiFi device.

        Returns:
            None.
        """
        self.device_id = device_id                                     # short unique id for this device
        self.name = name                                                # display name
        self.button_text = button_text                                 # text shown on this device's selection button
        self.device_type = device_type  # 'serial' or 'wifi'           # which flash path this device uses
        self.sketch_path = sketch_path                                 # path to this device's .ino sketch
        self.serial_port = serial_port                                 # default serial port
        self.ip = ip                                                    # default IP address
        self.port = port                                                # OTA/flash port
        self.telnet_port = telnet_port                                 # Telnet console port
        self.fqbn = fqbn                                                # fully-qualified board name
        self.baud = baud                                                # default serial baud rate
        self.ota_password = ota_password                               # OTA password, if applicable


class FlashConsole:
    def __init__(self, root):
        """Builds the window, device list, connection/UI state, and starts
        the console-update and status-monitor timers.

        Args:
            root (tk.Tk): the Tk root window this app renders into.

        Returns:
            None.
        """
        self.root = root                                                # the Tk root window
        self.root.title("FuZzAPP Flash Console (rmk)")                # window title
        self.root.geometry("1000x750")                                 # initial window size
        self.root.configure(bg=BG)                                     # main background colour
        self._set_window_icon()                                        # apply the app's taskbar/titlebar icon

        # Configure modern styling
        self._setup_styles()                                            # configure every ttk widget style used below

        # Compiler instance
        self.arduino_cli_path = r"C:\Program Files\Arduino IDE\resources\app\lib\backend\resources\arduino-cli.exe"  # Default Arduino IDE path
        self.compiler = ArduinoCompiler(self.arduino_cli_path)         # the compile/flash backend

        # Resolve sketch paths relative to script directory
        script_dir = os.path.dirname(os.path.abspath(__file__))       # this script's own directory, for relative sketch paths

        # Devices configuration
        self.devices = [                                                # the two flashable devices this console manages
            Device(
                device_id='smarttv',                                    # SmartTV R4 - serial/USB flashed
                name='SmartTV R4 (rmk)',
                button_text='Smart TV R4 (rmk)',
                device_type='serial',
                sketch_path=os.path.join(script_dir, '../_rmk_SmartTV_R4/_rmk_SmartTV_R4.ino'),
                serial_port=None,  # Auto-detect
                telnet_port=23,
                fqbn='arduino:renesas_uno:unor4wifi'  # Correct FQBN for UNO R4 WiFi
            ),
            Device(
                device_id='diffuser',                                   # Diffuser - WiFi/OTA flashed
                name='Diffuser (rmk)',
                button_text='Diffuser - WeMos D1 Mini (rmk)',
                device_type='wifi',
                sketch_path=os.path.join(script_dir, '../_rmk_Diffuser/_rmk_Diffuser.ino'),
                ip='192.168.1.203',
                # 8266 is ArduinoOTA's default listen port (the sketch never
                # calls ArduinoOTA.setPort(), so it stays at the default) - this
                # is the actual OTA upload port, NOT the diffuser's own 8439 UDP
                # command port (see Globals.h DIF_UDP_PORT on the SmartTV relay
                # side). Flashing to 8439 would silently target the wrong
                # listener and fail.
                port=8266,
                telnet_port=23,
                # d1_mini, not the frozen tool's plain "d1" - this is the FQBN
                # _rmk_Diffuser was actually built/flashed against and verified
                # working (00_PLAN.md Phase 3/7 notes).
                fqbn='esp8266:esp8266:d1_mini',
                ota_password=_load_ota_password()  # from ../_rmk_Shared/WiFiCredentials.h - must match OTA_PASSWORD_VALUE there
            )
        ]

        self.active_device = self.devices[0]                           # SmartTV selected by default

        # Connections
        self.serial_connection = None                                  # active SerialConnection, if any
        self.telnet_connection = None                                  # active TelnetConnection, if any
        self._resume_connections = []  # [(kind, arg1, arg2), ...] to reopen after flash # connections suspended for a flash, to be reopened after
        # Guards against a second Compile/Flash click spawning a concurrent,
        # overlapping operation while one is already running.
        self._operation_busy = False                                   # true while a compile/flash cycle is in progress
        # Bumped whenever a telnet connect/disconnect happens by any means -
        # lets a background auto-reconnect chain notice it's been superseded
        # and stop itself instead of running on indefinitely. See
        # _reconnect_telnet_with_retry.
        self._telnet_reconnect_token = 0                                # cancellation token for the telnet auto-reconnect chain
        # Same idea as _telnet_reconnect_token, for the post-flash serial
        # reconnect chain. See _reconnect_serial_with_retry.
        self._serial_reconnect_token = 0                                # cancellation token for the serial auto-reconnect chain

        # UI state
        self.serial_ports = []                                          # cached list of currently-detected serial port names
        self.flash_port_var = tk.StringVar(value='')  # Configuration-panel port (source of truth for Flash) # the port Flash actually uses
        self.console_update_timer = None                               # handle for the recurring console-poll after() callback

        self._build_ui()                                                # construct every widget
        self._update_button_styles()                                   # paint the initially-active device button
        self._refresh_serial_ports()                                   # populate the serial port dropdowns
        self._start_console_update()                                    # start the recurring console-poll timer
        self._start_status_monitor()                                   # start the recurring online/offline status timer

        # Derive the minimum window size from what the layout actually needs
        # (button rows, the WiFi/Telnet config line, etc.) instead of a guessed
        # constant, so shrinking the window can never clip or hide a control.
        self.root.update_idletasks()                                    # force geometry calculation so winfo_reqwidth/height are accurate
        min_w, min_h = self.root.winfo_reqwidth(), self.root.winfo_reqheight() # the layout's actual required size
        self.root.minsize(min_w, min_h)                                # never let the window shrink smaller than that
        if min_w > 1000 or min_h > 750:                                 # the required size exceeds the initial geometry
            self.root.geometry(f"{max(1000, min_w)}x{max(750, min_h)}") # grow the window to fit

        # Check if arduino-cli is available (after UI is built)
        available, version = self.compiler.check_arduino_cli()        # probe for arduino-cli on PATH
        if not available:                                               # not found
            self._log(self.build_output, "Warning: arduino-cli not found in PATH") # warn in the build log
            self._log(self.build_output, "Please install arduino-cli or configure the path") # actionable follow-up
        else:                                                            # found
            self._log(self.build_output, f"arduino-cli found: {version.strip()}") # confirm with its reported version

    def _set_window_icon(self):
        """Loads and sets the app's taskbar/titlebar icon image.

        Returns:
            None: sets self._icon_image and the window's iconphoto as a side effect; silently no-ops on failure.
        """
        icon_path = os.path.join(res_path, 'fuzz_icon.png')            # bundled icon file
        try:                                                            # the icon is purely cosmetic - never let a load failure block startup
            self._icon_image = tk.PhotoImage(file=icon_path)  # kept alive on self # must stay referenced or Tk garbage-collects it
            self.root.iconphoto(True, self._icon_image)                # apply it to the window (and any future toplevels)
        except Exception:                                               # icon file missing/unreadable/unsupported format
            pass  # icon is cosmetic only - never block startup over it # continue without an icon

    def _setup_styles(self):
        """Configure styling to match TestMode design"""
        style = ttk.Style()                                             # the shared ttk style registry
        style.theme_use('clam')                                        # base theme that actually honors these color overrides

        # Configure frames
        style.configure('TFrame', background=BG)                       # default frame background
        style.configure('TPanel', background=BG_PANEL, relief='flat') # flat panel background

        # Configure labels
        style.configure('TLabel', background=BG, foreground=TEXT, font=('Arial', 9)) # default label look
        style.configure('Header.TLabel', background=BG, foreground=TEXT, font=('Arial', 11, 'bold')) # section header label
        style.configure('Title.TLabel', background=BG_PANEL, foreground=TEXT, font=('Arial', 10, 'bold')) # panel title label
        style.configure('Muted.TLabel', background=BG, foreground=TEXT_SECONDARY, font=('Arial', 8)) # secondary/caption label

        # Configure buttons
        # bordercolor/lightcolor/darkcolor pinned to the button's own background -
        # 'clam' still paints its default bevel colors even at borderwidth=0
        # otherwise, which showed up as a stray-colored sliver on one edge.
        style.configure('TButton',                                     # default button look
                       background=BG_BTN,
                       foreground=TEXT,
                       borderwidth=0,
                       relief='flat',
                       bordercolor=BG_BTN,
                       lightcolor=BG_BTN,
                       darkcolor=BG_BTN,
                       focuscolor='none',
                       font=('Arial', 9, 'bold'),
                       padding=(15, 8))
        style.map('TButton',                                            # hover/pressed state colors for the default button
                 background=[('active', BG_BTN_HOVER), ('pressed', BG_BTN_HOVER)],
                 bordercolor=[('active', BG_BTN_HOVER), ('pressed', BG_BTN_HOVER)],
                 lightcolor=[('active', BG_BTN_HOVER), ('pressed', BG_BTN_HOVER)],
                 darkcolor=[('active', BG_BTN_HOVER), ('pressed', BG_BTN_HOVER)])

        style.configure('Secondary.TButton',                            # de-emphasized button look (Browse, Refresh, Clear, ...)
                       background=BG_BTN,
                       foreground=TEXT_SECONDARY,
                       borderwidth=0,
                       relief='flat',
                       bordercolor=BG_BTN,
                       lightcolor=BG_BTN,
                       darkcolor=BG_BTN,
                       focuscolor='none',
                       font=('Arial', 9),
                       padding=(15, 8))
        style.map('Secondary.TButton',                                  # hover/pressed state colors for the secondary button
                 background=[('active', BG_BTN_HOVER), ('pressed', BG_BTN_HOVER)],
                 bordercolor=[('active', BG_BTN_HOVER), ('pressed', BG_BTN_HOVER)],
                 lightcolor=[('active', BG_BTN_HOVER), ('pressed', BG_BTN_HOVER)],
                 darkcolor=[('active', BG_BTN_HOVER), ('pressed', BG_BTN_HOVER)])

        # Configure progress bar with teal color. Same 'clam' bevel issue as the
        # buttons/entries above - pin border/light/dark colors to the trough
        # color so no stray-colored stroke outlines the bar.
        style.configure('Horizontal.TProgressbar',                      # explicit horizontal-orientation progress bar style
                       background='#008080',  # Teal color
                       troughcolor=BG_FIELD,
                       borderwidth=0,
                       bordercolor=BG_FIELD,
                       lightcolor='#008080',
                       darkcolor='#008080',
                       thickness=8)
        style.configure('TProgressbar',                                 # generic progress bar style (fallback)
                       background='#008080',  # Teal color
                       troughcolor=BG_FIELD,
                       borderwidth=0,
                       bordercolor=BG_FIELD,
                       lightcolor='#008080',
                       darkcolor='#008080',
                       thickness=8)

        style.configure('Device.TButton',                               # inactive device-selection button look
                       background=BG_BTN,
                       foreground=TEXT,
                       borderwidth=0,
                       relief='flat',
                       bordercolor=BG_BTN,
                       lightcolor=BG_BTN,
                       darkcolor=BG_BTN,
                       focuscolor='none',
                       font=('Arial', 10, 'bold'),
                       padding=(20, 12))
        style.map('Device.TButton',                                     # hover/pressed state colors for an inactive device button
                 background=[('active', BG_BTN_HOVER), ('pressed', BG_BTN_HOVER)],
                 bordercolor=[('active', BG_BTN_HOVER), ('pressed', BG_BTN_HOVER)],
                 lightcolor=[('active', BG_BTN_HOVER), ('pressed', BG_BTN_HOVER)],
                 darkcolor=[('active', BG_BTN_HOVER), ('pressed', BG_BTN_HOVER)])

        style.configure('DeviceActive.TButton',                         # active/selected device-selection button look
                       background=BG_ROW_SELECTED,
                       foreground=TEXT,
                       borderwidth=0,
                       relief='flat',
                       bordercolor=BG_ROW_SELECTED,
                       lightcolor=BG_ROW_SELECTED,
                       darkcolor=BG_ROW_SELECTED,
                       focuscolor='none',
                       font=('Arial', 10, 'bold'),
                       padding=(20, 12))

        # Configure entries
        # 'clam' paints a light bevel (lightcolor/darkcolor) around entries even
        # at borderwidth=0 unless it's pinned - that's the stray white stroke.
        # Give it a real, subtle dark border instead, with a blue ring on focus.
        style.configure('TEntry',                                       # default text-entry look
                       background=BG_FIELD,
                       foreground=TEXT,
                       fieldbackground=BG_FIELD,
                       borderwidth=1,
                       relief='flat',
                       bordercolor=BORDER,
                       lightcolor=BG_FIELD,
                       darkcolor=BG_FIELD,
                       insertcolor=TEXT,
                       padding=4,
                       font=('Arial', 9))
        style.map('TEntry',                                             # focus-state border color for entries
                 bordercolor=[('focus', ACCENT_BLUE), ('!focus', BORDER)],
                 lightcolor=[('focus', ACCENT_BLUE)],
                 darkcolor=[('focus', ACCENT_BLUE)])

        # Configure combobox
        style.configure('TCombobox',                                    # default combobox look
                       background=BG_FIELD,
                       foreground=TEXT,
                       fieldbackground=BG_FIELD,
                       arrowcolor=TEXT_SECONDARY,
                       borderwidth=1,
                       relief='flat',
                       bordercolor=BORDER,
                       lightcolor=BG_FIELD,
                       darkcolor=BG_FIELD,
                       padding=4,
                       font=('Arial', 9))
        # The 'clam' theme swaps in its own washed-out colors for the readonly
        # state (used by the Console's Serial/Baud dropdowns) unless overridden -
        # pin every state to the same dark-theme colors as the editable
        # Configuration-panel port dropdown so they look like one design.
        style.map('TCombobox',                                          # per-state color overrides for the combobox
                 fieldbackground=[('readonly', BG_FIELD), ('disabled', BG_FIELD)],
                 foreground=[('readonly', TEXT), ('disabled', TEXT_MUTED)],
                 background=[('readonly', BG_FIELD)],
                 bordercolor=[('focus', ACCENT_BLUE), ('!focus', BORDER)],
                 arrowcolor=[('readonly', TEXT_SECONDARY)])

        # Configure labelframe
        style.configure('TLabelframe',                                  # bordered group-box frame look
                       background=BG_PANEL,
                       foreground=TEXT,
                       borderwidth=0,
                       relief='flat')
        style.configure('TLabelframe.Label',                            # the group-box's title text look
                       background=BG_PANEL,
                       foreground=TEXT,
                       font=('Arial', 9, 'bold'))

        # Configure panedwindow
        style.configure('TPanedwindow', background=BG, sashwidth=4)    # the vertical build/console splitter's look

        # Configure notebook (tabs)
        style.configure('TNotebook', background=BG, borderwidth=0)     # tab-strip container look (kept for parity, no notebook currently used)
        style.configure('TNotebook.Tab',                                # individual tab look
                       background=BG_BTN,
                       foreground=TEXT,
                       padding=(20, 10),
                       font=('Arial', 9))
        style.map('TNotebook.Tab',                                      # selected-tab color override
                 background=[('selected', BG_PANEL)],
                 foreground=[('selected', TEXT)])

        # Configure scrollbar
        style.configure('TScrollbar',                                   # scrollbar look, used by the debug-flags panel's canvas
                       background=BG_BTN,
                       troughcolor=BG,
                       borderwidth=0,
                       arrowsize=12)

    def _build_ui(self):
        """Assembles header, device buttons, controls, console panels.

        Returns:
            None.
        """
        # Main container
        main_frame = tk.Frame(self.root, bg=BG)                        # top-level container filling the whole window
        main_frame.pack(fill=tk.BOTH, expand=True)                     # stretch to fill

        # Branded header bar
        self._build_header(main_frame)                                 # top title/logo bar

        # Top device selection buttons
        self._build_device_buttons(main_frame)                         # device tabs + Compile/Flash/progress row

        # Right panel - controls and console
        controls_frame = tk.Frame(main_frame, bg=BG)                   # container for the vertical build/console split
        controls_frame.pack(fill=tk.BOTH, expand=True, padx=15, pady=(5, 15))

        # Vertical split for controls and console
        right_pane = tk.PanedWindow(controls_frame, orient=tk.VERTICAL, # draggable splitter between build controls and console
                                   bg=BG, sashwidth=4, sashrelief=tk.FLAT)
        right_pane.pack(fill=tk.BOTH, expand=True)                     # stretch to fill

        # Top panel - build/flash controls
        self.build_frame = tk.Frame(right_pane, bg=BG)                 # holds Configuration + Build Output
        right_pane.add(self.build_frame, minsize=300)                  # add to the pane with a floor height

        # Bottom panel - console
        self.console_frame = tk.Frame(right_pane, bg=BG)               # holds Console + debug-flags panel
        right_pane.add(self.console_frame, minsize=300)                # add to the pane with a floor height

        self._build_controls()                                          # populate the build-controls panel
        self._build_console()                                           # populate the console panel

    def _build_header(self, parent):
        """Builds branded title header bar.

        Args:
            parent (tk.Widget): the widget this header is packed into.

        Returns:
            None.
        """
        header = tk.Frame(parent, bg=BG_SIDEBAR, height=52)            # fixed-height header bar
        header.pack(fill=tk.X, side=tk.TOP)                            # span the window's width, at the top
        header.pack_propagate(False)                                   # keep the fixed height regardless of content

        # Thumbnail of the brand icon (512px source -> 32px via subsample)
        try:                                                            # the icon may have failed to load in _set_window_icon
            self._header_logo = self._icon_image.subsample(16, 16)     # downscale the full-size icon for the header thumbnail
            tk.Label(header, image=self._header_logo, bg=BG_SIDEBAR).pack( # place the thumbnail
                side=tk.LEFT, padx=(18, 10))
        except Exception:                                               # no icon available - skip the thumbnail
            pass                                                        # header still works fine without it

        title_box = tk.Frame(header, bg=BG_SIDEBAR)                    # groups the title + subtitle labels
        title_box.pack(side=tk.LEFT, pady=8)                           # place left of center, vertically padded
        tk.Label(title_box, text="FuZzAPP Flash Console", bg=BG_SIDEBAR, fg=WHITE, # main title text
                font=('Arial', 13, 'bold')).pack(anchor='w')
        tk.Label(title_box, text="Arduino build • flash • device console", bg=BG_SIDEBAR, # subtitle text
                fg=TEXT_MUTED, font=('Arial', 8)).pack(anchor='w')

        # Thin accent underline to separate header from the rest of the window
        tk.Frame(parent, bg=ACCENT_BLUE, height=2).pack(fill=tk.X, side=tk.TOP) # a 2px accent-colored divider line

    def _build_device_buttons(self, parent):
        """Builds device tabs, compile/flash buttons, progress bar.

        Args:
            parent (tk.Widget): the widget this row is packed into.

        Returns:
            None.
        """
        # Top button bar with TestMode styling: device selection on the left,
        # Compile/Flash actions on the right of the same row.
        button_frame = tk.Frame(parent, bg=BG)                         # the shared row for device buttons + actions
        button_frame.pack(fill=tk.X, padx=15, pady=(15, 5))            # span the width, with outer padding

        # Device selection buttons
        self.device_buttons = []                                        # keeps a reference to each device's button for restyling

        for i, device in enumerate(self.devices):                      # one button per configured device
            btn_style = 'DeviceActive.TButton' if i == 0 else 'Device.TButton' # first device starts active
            btn = ttk.Button(
                button_frame,
                text=device.button_text,
                style=btn_style,
                command=lambda d=device: self._select_device(d)        # bind d by default-arg to avoid late-binding closure bug
            )
            btn.pack(side=tk.LEFT, padx=(0 if i == 0 else 10, 0))     # first button flush left, others spaced apart
            self.device_buttons.append(btn)                            # remember it for _update_button_styles()

        # Compile/Flash actions, right-aligned on the same row. Progress bar and
        # status live inside this same frame (below the buttons) so the bar's
        # width is pinned exactly to the Compile-button-start/Flash-button-end
        # span, rather than the full window width.
        action_frame = tk.Frame(button_frame, bg=BG)                   # groups Compile/Flash buttons + progress bar
        action_frame.pack(side=tk.RIGHT)                                # right-aligned within the button row

        btn_row = tk.Frame(action_frame, bg=BG)                        # the Compile/Flash button row itself
        btn_row.pack(fill=tk.X)                                        # span the action_frame's width

        # Fixed character width so the button doesn't resize when its label
        # toggles between "Compile" and "Stop" while a build is running.
        self.compile_btn = ttk.Button(btn_row, text="Compile", width=10, # doubles as Stop mid-compile
                                     command=self._on_compile_button)
        self.compile_btn.pack(side=tk.LEFT, padx=(0, 8))               # place with trailing gap before Flash

        self.flash_btn = ttk.Button(btn_row, text="Flash", width=10, command=self._flash) # triggers compile-then-flash
        self.flash_btn.pack(side=tk.LEFT)                               # place directly after Compile

        self.progress_var = tk.DoubleVar(value=0)                      # 0-100 progress value driving the bar
        self.progress_bar = ttk.Progressbar(action_frame, variable=self.progress_var,
                                          maximum=100, mode='determinate')
        self.progress_bar.pack(fill=tk.X, pady=(8, 4))                 # span the action row's width, below the buttons

        # status_var still gets updated (Ready/Compiling/Success/Error/elapsed
        # time) - kept around since other code reads/sets it - but no label is
        # shown for it anymore; Build Output already logs the same events.
        self.status_var = tk.StringVar(value="Ready")                  # tracked internally, no longer displayed directly

    def _build_controls(self):
        """Builds sketch path, device config, build output panel.

        Returns:
            None.
        """
        # Configuration frame with TestMode card style
        config_frame = ttk.LabelFrame(self.build_frame, text="Configuration", style='TLabelframe') # bordered group box
        config_frame.pack(fill=tk.X, padx=15, pady=(5, 10))            # span the build panel's width

        # Sketch path with TestMode styling
        path_frame = tk.Frame(config_frame, bg=BG_PANEL)               # holds the sketch-path row
        path_frame.pack(fill=tk.X, padx=10, pady=10)                   # span the config frame's width

        ttk.Label(path_frame, text="Sketch:", style='Muted.TLabel').pack(side=tk.LEFT) # row label
        self.sketch_path_var = tk.StringVar(value=self.active_device.sketch_path) # the currently-configured sketch path
        sketch_entry = ttk.Entry(path_frame, textvariable=self.sketch_path_var, style='TEntry') # editable path field
        sketch_entry.pack(side=tk.LEFT, fill=tk.X, expand=True, padx=(5, 0)) # stretch to fill remaining row width

        browse_btn = ttk.Button(path_frame, text="Browse", command=self._browse_sketch, # opens a file-picker dialog
                               style='Secondary.TButton')
        browse_btn.pack(side=tk.LEFT, padx=(5, 0))                     # place after the entry

        # Device-specific configuration
        self.device_config_frame = tk.Frame(config_frame, bg=BG_PANEL) # rebuilt per-device by _update_device_config()
        self.device_config_frame.pack(fill=tk.X, padx=10, pady=(0, 10)) # span the config frame's width
        self._update_device_config()                                    # populate it for the initially-active device

        # Build output with TestMode card style
        output_frame = ttk.LabelFrame(self.build_frame, text="Build Output", style='TLabelframe') # bordered group box
        output_frame.pack(fill=tk.BOTH, expand=True, padx=15, pady=(0, 10)) # fill remaining vertical space in the build panel

        self.build_output = scrolledtext.ScrolledText(output_frame, bg=BG_FIELD, fg=TEXT, # the scrolling compile/flash log
                                                       insertbackground=TEXT, height=8,
                                                       font=('Consolas', 9),
                                                       relief='flat', borderwidth=0)
        self.build_output.pack(fill=tk.BOTH, expand=True, padx=5, pady=5) # fill the output frame

        # Timestamp column color (tag/message columns default to fg=TEXT)
        self.build_output.tag_config('ts', foreground=TEXT_MUTED)      # dim the timestamp column

    def _build_console(self):
        """Builds serial/telnet controls, console output, command entry.

        Returns:
            None.
        """
        # Console header with source toggle - TestMode styling
        header_frame = tk.Frame(self.console_frame, bg=BG)             # holds the "Console" section title
        header_frame.pack(fill=tk.X, padx=15, pady=(15, 10))           # span the console panel's width

        ttk.Label(header_frame, text="Console", style='Header.TLabel').pack(side=tk.LEFT) # section title

        # Source toggle with TestMode styling
        # Connection controls with TestMode styling - both Serial and Telnet can be active
        conn_frame = tk.Frame(self.console_frame, bg=BG)               # holds the Serial + Telnet connection controls
        conn_frame.pack(fill=tk.X, padx=15, pady=(0, 10))              # span the console panel's width

        # Serial controls on left
        self.serial_conn_frame = tk.Frame(conn_frame, bg=BG)           # groups every serial-specific control
        self.serial_conn_frame.pack(side=tk.LEFT, padx=(0, 20))        # left-aligned, spaced from the telnet group

        ttk.Label(self.serial_conn_frame, text="Serial:", style='Muted.TLabel').pack(side=tk.LEFT) # group label
        self.serial_port_var = tk.StringVar(value=self.active_device.serial_port or '') # the console's own serial port field
        self.serial_port_combo = ttk.Combobox(self.serial_conn_frame, textvariable=self.serial_port_var, # port picker
                                             values=[], width=10, state="readonly")
        self.serial_port_combo.pack(side=tk.LEFT, padx=(5, 5))          # place after the label

        ttk.Label(self.serial_conn_frame, text="Baud:", style='Muted.TLabel').pack(side=tk.LEFT) # baud-rate label
        self.baud_var = tk.IntVar(value=self.active_device.baud)       # the console's own baud-rate field
        baud_combo = ttk.Combobox(self.serial_conn_frame, textvariable=self.baud_var, # baud picker, fixed common rates
                                 values=[9600, 19200, 38400, 57600, 115200],
                                 width=6, state="readonly")
        baud_combo.pack(side=tk.LEFT, padx=(5, 5))                     # place after the label

        self.serial_connect_btn = ttk.Button(self.serial_conn_frame, text="Connect", # opens the serial connection
                                            command=self._connect_serial,
                                            style='TButton')
        self.serial_connect_btn.pack(side=tk.LEFT, padx=(0, 5))        # place after the baud picker

        self.serial_disconnect_btn = ttk.Button(self.serial_conn_frame, text="Disconnect", # closes the serial connection
                                               command=self._disconnect_serial,
                                               style='TButton',
                                               state=tk.DISABLED)       # disabled until actually connected
        self.serial_disconnect_btn.pack(side=tk.LEFT)                  # place after Connect

        # Liveness indicator - reflects SerialConnection.is_online() (the
        # board's ping/pong, see network.py), not just "socket is open".
        # Blank while not connected; updated every _update_console() tick.
        self.serial_online_var = tk.StringVar(value="")                # "[ONLINE]"/"[OFFLINE]"/"" indicator text
        self.serial_online_label = tk.Label(self.serial_conn_frame, textvariable=self.serial_online_var,
                                           bg=BG, font=('Segoe UI', 9, 'bold'))
        self.serial_online_label.pack(side=tk.LEFT, padx=(8, 0))       # place after the Connect/Disconnect buttons

        # Telnet controls on right
        self.telnet_conn_frame = tk.Frame(conn_frame, bg=BG)           # groups every telnet-specific control
        self.telnet_conn_frame.pack(side=tk.LEFT)                      # left-aligned, immediately after the serial group

        ttk.Label(self.telnet_conn_frame, text="Telnet:", style='Muted.TLabel').pack(side=tk.LEFT) # group label
        self.telnet_ip_var = tk.StringVar(value=self.active_device.ip or '192.168.1.203') # target IP field
        ttk.Entry(self.telnet_conn_frame, textvariable=self.telnet_ip_var, # editable IP entry
                 style='TEntry', width=12).pack(side=tk.LEFT, padx=(5, 5))

        ttk.Label(self.telnet_conn_frame, text="Port:", style='Muted.TLabel').pack(side=tk.LEFT) # port label
        self.telnet_port_var = tk.IntVar(value=self.active_device.telnet_port or 23) # target port field
        ttk.Entry(self.telnet_conn_frame, textvariable=self.telnet_port_var, # editable port entry
                 style='TEntry', width=5).pack(side=tk.LEFT, padx=(5, 5))

        self.telnet_connect_btn = ttk.Button(self.telnet_conn_frame, text="Connect", # opens the telnet connection
                                            command=self._connect_telnet,
                                            style='TButton')
        self.telnet_connect_btn.pack(side=tk.LEFT, padx=(0, 5))        # place after the port entry

        self.telnet_disconnect_btn = ttk.Button(self.telnet_conn_frame, text="Disconnect", # closes the telnet connection
                                               command=self._disconnect_telnet,
                                               style='TButton',
                                               state=tk.DISABLED)       # disabled until actually connected
        self.telnet_disconnect_btn.pack(side=tk.LEFT)                  # place after Connect

        # Liveness indicator - same idea as serial_online_label above.
        self.telnet_online_var = tk.StringVar(value="")                # "[ONLINE]"/"[OFFLINE]"/"" indicator text
        self.telnet_online_label = tk.Label(self.telnet_conn_frame, textvariable=self.telnet_online_var,
                                           bg=BG, font=('Segoe UI', 9, 'bold'))
        self.telnet_online_label.pack(side=tk.LEFT, padx=(8, 0))       # place after the Connect/Disconnect buttons

        # Clear console button
        clear_btn = ttk.Button(conn_frame, text="Clear", command=self._clear_console, # wipes the console output
                              style='Secondary.TButton')
        clear_btn.pack(side=tk.RIGHT, padx=(10, 0))                    # right-aligned in the connection row

        # Console output with TestMode card style, debug-flags panel docked
        # to its left (see _build_debug_flags_panel()).
        output_row = tk.Frame(self.console_frame, bg=BG)               # holds the debug-flags panel + console output side by side
        output_row.pack(fill=tk.BOTH, expand=True, padx=15, pady=(0, 10)) # fill remaining vertical space in the console panel

        self._build_debug_flags_panel(output_row)                      # docked panel on the left

        console_output_frame = ttk.LabelFrame(output_row, text="Output", style='TLabelframe') # bordered group box
        console_output_frame.pack(side=tk.LEFT, fill=tk.BOTH, expand=True) # fills remaining width after the debug-flags panel

        self.console_output = scrolledtext.ScrolledText(console_output_frame, bg=BG_FIELD, fg=TEXT, # the scrolling device console
                                                         insertbackground=TEXT, height=12,
                                                         font=('Consolas', 9),
                                                         relief='flat', borderwidth=0)
        self.console_output.pack(fill=tk.BOTH, expand=True, padx=5, pady=5) # fill the output frame

        # Configure tags for colored output
        self.console_output.tag_config('serial', foreground='#FF6600')  # Orange for serial # serial-sourced lines
        self.console_output.tag_config('telnet', foreground='#00CCCC')   # Cyan for telnet   # telnet-sourced lines
        self.console_output.tag_config('sent', foreground=ACCENT_AMBER)  # Amber for commands you sent # user-sent command echoes
        self.console_output.tag_config('ts', foreground=TEXT_MUTED)      # Muted for timestamp column # timestamp column dimming

        # Command input with TestMode styling
        cmd_frame = tk.Frame(self.console_frame, bg=BG)                # holds the command-entry row
        cmd_frame.pack(fill=tk.X, padx=15, pady=(0, 15))               # span the console panel's width

        ttk.Label(cmd_frame, text="Command:", style='Muted.TLabel').pack(side=tk.LEFT) # row label
        self.console_cmd_var = tk.StringVar()                          # text typed into the command entry
        # Fixed, compact width - these are short device commands (M2, P30, D, ...),
        # not long text, so it doesn't need to expand and fill the row.
        cmd_entry = ttk.Entry(cmd_frame, textvariable=self.console_cmd_var, style='TEntry', width=30) # the command entry field
        cmd_entry.pack(side=tk.LEFT, padx=(5, 10))                     # place after the label
        cmd_entry.bind('<Return>', lambda e: self._send_console_command()) # Enter key sends the command

        # Where to send the command: both / serial-only / telnet-only. Sits
        # directly to the left of Send.
        self.cmd_target_var = tk.StringVar(value='both')               # which transport(s) to send to
        target_combo = ttk.Combobox(cmd_frame, textvariable=self.cmd_target_var, # target picker
                                   values=['both', 'serial', 'telnet'], width=7, state="readonly")
        target_combo.pack(side=tk.LEFT, padx=(0, 10))                  # place after the command entry

        send_btn = ttk.Button(cmd_frame, text="Send", command=self._send_console_command) # sends the typed command
        send_btn.pack(side=tk.LEFT)                                     # place after the target picker

    # Short button labels -> the value _send_debug_flag() expects, and back.
    _FLAG_LEVELS = ('Off', 'Norm', 'Verb')                              # button labels shown in each debug-flag row
    _FLAG_LEVEL_FULL = {'Off': 'Off', 'Norm': 'Normal', 'Verb': 'Verbose'} # short label -> full level name sent over the wire

    def _build_debug_flags_panel(self, parent):
        """SmartTV-only per-module Off/Normal/Verbose debug flags, sent as
        SET_DEBUG_FLAGS directly over UDP (network.send_debug_flags()) -
        independent of whatever Serial/Telnet connection is open above, so
        it works even with neither connected (you'll just need one of them
        open to actually see the resulting log lines). Same 3-way semantics
        as the phone app's LOG FLAGS popup and TestMode HTA: Off = both
        clear, Normal = normal only, Verbose = both set - see
        DebugConfig.h's own comment for why every flag resets on reboot.

        Modules are grouped into the same 4 categories (NETWORK/VISUAL/
        SENSOR/SYSTEM) and colours as the phone app's LOG FLAGS popup, in a
        scrollable list (15 modules doesn't fit in the console's height
        otherwise) with one-click Off/Norm/Verb buttons per row instead of
        a dropdown that has to be opened first.

        SmartTV-only because SET_DEBUG_FLAGS/DebugConfig.h's per-module
        tiers are a SmartTV firmware feature - the Diffuser has its own,
        separate, simpler logging (Log.cpp/Diag.cpp), not this opcode.

        Args:
            parent (tk.Widget): the widget this panel is packed into.

        Returns:
            None.
        """
        self.debug_flags_frame = ttk.LabelFrame(parent, text="Debug Flags (SmartTV)", style='TLabelframe') # bordered group box
        self.debug_flags_frame.pack(side=tk.LEFT, fill=tk.Y, padx=(0, 10)) # docked to the left of the console output
        self.debug_flags_frame.configure(width=205)                    # fixed panel width
        self.debug_flags_frame.pack_propagate(False)  # fixed width regardless of row content # don't let child rows resize the panel

        ip_row = tk.Frame(self.debug_flags_frame, bg=BG_PANEL)         # holds the target-IP field
        ip_row.pack(fill=tk.X, padx=8, pady=(8, 6))                    # span the panel's width, near the top
        ttk.Label(ip_row, text="IP:", style='Muted.TLabel').pack(side=tk.LEFT) # row label
        # Own field, not shared with telnet_ip_var - that one defaults to
        # the Diffuser's IP and only gets pointed at the SmartTV when a
        # wifi-type device is active (see _select_device()), so reusing it
        # here would silently target the wrong board in the common case.
        self.debug_flags_ip_var = tk.StringVar(value='192.168.1.202')  # dedicated target-IP field for this panel
        ttk.Entry(ip_row, textvariable=self.debug_flags_ip_var, style='TEntry', width=13).pack(side=tk.LEFT, padx=(5, 0)) # editable IP entry

        # Canvas + Scrollbar is the standard Tk way to get a scrollable
        # region - ttk has no scrollable-frame widget of its own. The inner
        # frame's <Configure> keeps the scrollregion in sync with its real
        # content height; the canvas's own <Configure> keeps the inner
        # frame exactly canvas-width wide so rows don't get their own
        # horizontal scrollbar.
        list_area = tk.Frame(self.debug_flags_frame, bg=BG_PANEL)      # holds the canvas + scrollbar pair
        list_area.pack(fill=tk.BOTH, expand=True, padx=(8, 0), pady=(0, 8)) # fill remaining panel space

        canvas = tk.Canvas(list_area, bg=BG_PANEL, highlightthickness=0) # scrollable viewport for the module rows
        vsb = ttk.Scrollbar(list_area, orient='vertical', command=canvas.yview) # vertical scrollbar driving the canvas
        canvas.configure(yscrollcommand=vsb.set)                        # keep the scrollbar thumb in sync with the canvas view
        canvas.pack(side=tk.LEFT, fill=tk.BOTH, expand=True)            # canvas fills the list area
        vsb.pack(side=tk.LEFT, fill=tk.Y)                                # scrollbar docked beside it

        inner = tk.Frame(canvas, bg=BG_PANEL)                          # the actual content frame holding every module row
        inner_id = canvas.create_window((0, 0), window=inner, anchor='nw') # embed the inner frame into the canvas
        inner.bind('<Configure>', lambda e: canvas.configure(scrollregion=canvas.bbox('all'))) # keep scrollregion matching real content height
        canvas.bind('<Configure>', lambda e: canvas.itemconfig(inner_id, width=e.width)) # keep inner frame exactly canvas-width wide

        # Mouse wheel only while actually hovering this panel - binding globally
        # for the widget's whole lifetime would steal scroll from every other
        # scrollable area (build/console output) once the mouse had ever
        # entered here.
        def _wheel(event):
            """Mousewheel scroll handler bound only while hovering this canvas.

            Args:
                event: the Tk mousewheel event, carrying .delta.

            Returns:
                None: scrolls the canvas as a side effect.
            """
            canvas.yview_scroll(int(-1 * (event.delta / 120)), 'units') # Windows wheel delta is ±120 per notch; scroll by whole units
        canvas.bind('<Enter>', lambda e: canvas.bind_all('<MouseWheel>', _wheel)) # bind wheel scrolling only while the mouse is over this canvas
        canvas.bind('<Leave>', lambda e: canvas.unbind_all('<MouseWheel>')) # unbind again once the mouse leaves, so other panels scroll normally

        self.debug_flag_vars = {}                                       # module_index -> StringVar holding its current level
        self.debug_flag_buttons = {}                                    # module_index -> {level: button} for repainting
        groups = [[] for _ in self._DEBUG_FLAG_GROUP_NAMES]             # one bucket per display group
        for module_index, group_id in enumerate(self._DEBUG_FLAG_MODULE_GROUP): # walk every module's assigned group
            groups[group_id].append(module_index)                      # file it into that group's bucket

        for group_id, module_indices in enumerate(groups):              # render each group as its own labeled section
            tk.Label(inner, text=self._DEBUG_FLAG_GROUP_NAMES[group_id], # group header label
                     bg=BG_PANEL, fg=self._DEBUG_FLAG_GROUP_COLORS[group_id],
                     font=('Arial', 8, 'bold')).pack(fill=tk.X, padx=2, pady=(8, 2), anchor='w')
            for module_index in module_indices:                        # render every module row within this group
                self._build_debug_flag_row(inner, module_index)        # one Off/Norm/Verb row per module

    def _build_debug_flag_row(self, parent, module_index):
        """Builds one module's Off/Norm/Verb row.

        Args:
            parent (tk.Widget): the widget this row is packed into.
            module_index (int): index into _DEBUG_FLAG_MODULES for this row.

        Returns:
            None.
        """
        name = self._DEBUG_FLAG_MODULES[module_index]                  # this module's short display name
        row = tk.Frame(parent, bg=BG_PANEL)                            # container for this one row
        row.pack(fill=tk.X, padx=2, pady=1)                            # span the list width, tightly packed
        tk.Label(row, text=name, bg=BG_PANEL, fg=TEXT_SECONDARY, font=('Arial', 8), # module name label
                 width=8, anchor='w').pack(side=tk.LEFT)

        self.debug_flag_vars[module_index] = tk.StringVar(value='Off') # this module's current level, default Off
        buttons = {}                                                    # level -> button, for this row only
        for level in self._FLAG_LEVELS:                                # one button per level (Off/Norm/Verb)
            btn = tk.Button(row, text=level, font=('Arial', 7, 'bold'), # the clickable level button
                             relief='flat', bd=0, padx=4, pady=1, cursor='hand2',
                             command=lambda m=module_index, l=level: self._set_debug_flag_level(m, l)) # bind m/l by default-arg
            btn.pack(side=tk.LEFT, padx=1)                              # place tightly beside the others
            buttons[level] = btn                                        # remember it for repainting
        self.debug_flag_buttons[module_index] = buttons                # store this row's button set
        self._paint_debug_flag_buttons(module_index, 'Off')            # paint the initial (Off) active state

    # Off/Norm/Verb -> (background, foreground) when that button is the
    # currently-active one for its row - a plain neutral highlight for Off,
    # then progressively louder colours for Norm/Verb so a glance at the
    # panel shows which modules are currently noisy without reading text.
    _FLAG_LEVEL_ACTIVE_COLOR = {'Off': (BG_ROW_SELECTED, TEXT), 'Norm': (ACCENT_AMBER, BG_PANEL), 'Verb': (ACCENT_RED, BG_PANEL)} # per-level highlight colors

    def _paint_debug_flag_buttons(self, module_index, active_level):
        """Recolors row buttons for the active level.

        Args:
            module_index (int): which module's row to repaint.
            active_level (str): the level ('Off'/'Norm'/'Verb') that should look active.

        Returns:
            None.
        """
        for level, btn in self.debug_flag_buttons[module_index].items(): # walk every button in this row
            if level == active_level:                                  # this is the now-active level
                bg, fg = self._FLAG_LEVEL_ACTIVE_COLOR[level]          # use its highlight colour pair
            else:                                                       # inactive level
                bg, fg = BG_BTN, TEXT_MUTED                             # neutral, muted colour pair
            btn.configure(bg=bg, fg=fg, activebackground=bg, activeforeground=fg) # apply to both normal and pressed states

    def _set_debug_flag_level(self, module_index, level):
        """Updates state, paints, sends flag.

        Args:
            module_index (int): which module's level changed.
            level (str): the new short level label ('Off'/'Norm'/'Verb').

        Returns:
            None.
        """
        self.debug_flag_vars[module_index].set(level)                  # record the new level
        self._paint_debug_flag_buttons(module_index, level)            # repaint this row to reflect it
        self._send_debug_flag(module_index, self._FLAG_LEVEL_FULL[level]) # push the change to the device

    def _send_debug_flag(self, module_index, level):
        """Sends debug flag UDP command on worker thread.

        Args:
            module_index (int): which module to target.
            level (str): full level name ('Off'/'Normal'/'Verbose').

        Returns:
            None.
        """
        ip = self.debug_flags_ip_var.get().strip()                     # target SmartTV's IP
        if not ip:                                                      # nothing to send to
            self._log(self.console_output, "Debug flags: no IP set", tag='dbgflag') # tell the user why nothing happened
            return                                                      # bail out
        normal = 1 if level in ('Normal', 'Verbose') else 0            # normal tier is on for both Normal and Verbose
        verbose = 1 if level == 'Verbose' else 0                       # verbose tier only on for Verbose
        module_name = self._DEBUG_FLAG_MODULES[module_index]           # human-readable name for the log line

        def worker():
            """Nested thread func calling send_debug_flags.

            Returns:
                None: logs the result via root.after() as a side effect.
            """
            ok, msg = send_debug_flags(ip, module_index, normal, verbose) # perform the actual UDP send (blocks briefly)
            line = f"{module_name} -> {level}  ({msg})"                # human-readable summary line
            self.root.after(0, lambda: self._log(self.console_output, line, tag='dbgflag')) # log it on the UI thread

        threading.Thread(target=worker, daemon=True).start()           # don't block the UI while the UDP send/ACK-wait happens

    def _update_button_styles(self):
        """Highlights the active device button.

        Returns:
            None.
        """
        for i, (btn, device) in enumerate(zip(self.device_buttons, self.devices)): # walk every device button in lockstep with its device
            if device == self.active_device:                            # this is the currently-selected device
                btn.configure(style='DeviceActive.TButton')             # give it the active look
            else:                                                        # every other device
                btn.configure(style='Device.TButton')                   # give it the inactive look

    def _update_device_config(self):
        """Rebuilds serial or WiFi config sub-panel.

        Returns:
            None.
        """
        # Clear previous config
        for widget in self.device_config_frame.winfo_children():       # remove whatever the previous device's panel left behind
            widget.destroy()                                            # tear down each child widget

        device = self.active_device                                    # the device to build config for

        if device.device_type == 'serial':                             # USB/serial-flashed device (SmartTV)
            # Serial port config - same compact single-row layout as the WiFi
            # config below, so switching between device tabs doesn't jump size.
            port_frame = tk.Frame(self.device_config_frame, bg=BG_CARD) # holds the serial-specific controls
            port_frame.pack(fill=tk.X, pady=(5, 10))                   # span the config frame's width

            ttk.Label(port_frame, text="Port:", style='Muted.TLabel').pack(side=tk.LEFT) # row label
            # Auto-fill with the first detected Arduino port so the field is
            # never blank when a board is actually plugged in; still editable
            # and offers the rest of the detected ports as a dropdown.
            self.flash_port_var.set(device.serial_port or (self.serial_ports[0] if self.serial_ports else '')) # best-guess default port
            self.flash_port_combo = ttk.Combobox(port_frame, textvariable=self.flash_port_var, # editable port picker
                                                values=self.serial_ports, width=13)
            self.flash_port_combo.pack(side=tk.LEFT, padx=(5, 10))     # place after the label

            ttk.Button(port_frame, text="Refresh", command=self._refresh_serial_ports, # re-scans available ports
                      style='Secondary.TButton').pack(side=tk.LEFT)

            # Online/Offline: is the configured port actually enumerated right
            # now (board plugged in over USB)? Kept live by _check_device_status.
            self.device_status_var = tk.StringVar(value="● Checking...") # placeholder until the first check completes
            self.device_status_label = tk.Label(port_frame, textvariable=self.device_status_var,
                                                bg=BG_CARD, fg=TEXT_MUTED, font=('Arial', 9, 'bold'))
            self.device_status_label.pack(side=tk.LEFT, padx=(10, 0))  # place after the Refresh button

            if self.serial_ports:                                      # at least one port was detected
                ttk.Label(port_frame, text=f"Available: {', '.join(self.serial_ports[:3])}", # show up to 3 detected ports as a hint
                         style='Muted.TLabel').pack(side=tk.LEFT, padx=(10, 0))
        else:                                                            # WiFi/OTA-flashed device (Diffuser)
            # WiFi config with modern styling - IP, Port, FQBN on same line, smaller
            wifi_frame = tk.Frame(self.device_config_frame, bg=BG_CARD) # holds the WiFi-specific controls
            wifi_frame.pack(fill=tk.X, pady=(5, 10))                   # span the config frame's width

            # IP
            ttk.Label(wifi_frame, text="IP:", style='Muted.TLabel').pack(side=tk.LEFT) # row label
            self.wifi_ip_var = tk.StringVar(value=device.ip or '192.168.1.203') # target device's IP
            ttk.Entry(wifi_frame, textvariable=self.wifi_ip_var, style='TEntry', width=15).pack(side=tk.LEFT, padx=(5, 10)) # editable IP entry

            # Port
            ttk.Label(wifi_frame, text="Port:", style='Muted.TLabel').pack(side=tk.LEFT) # row label
            self.wifi_port_var = tk.IntVar(value=device.port or 8266) # OTA upload port
            ttk.Entry(wifi_frame, textvariable=self.wifi_port_var, style='TEntry', width=6).pack(side=tk.LEFT, padx=(5, 10)) # editable port entry

            # FQBN
            ttk.Label(wifi_frame, text="FQBN:", style='Muted.TLabel').pack(side=tk.LEFT) # row label
            self.fqbn_var = tk.StringVar(value=device.fqbn)            # this device's fixed board identifier
            fqbn_entry = ttk.Entry(wifi_frame, textvariable=self.fqbn_var, style='TEntry', state='readonly', width=24) # read-only - not meant to be edited casually
            fqbn_entry.pack(side=tk.LEFT, padx=(5, 10))                 # place after the label

            # Online/Offline: is the device actually reachable on the network
            # right now (necessary for OTA flashing to have any chance of
            # working)? Kept live by _check_device_status.
            self.device_status_var = tk.StringVar(value="● Checking...") # placeholder until the first check completes
            self.device_status_label = tk.Label(wifi_frame, textvariable=self.device_status_var,
                                                bg=BG_CARD, fg=TEXT_MUTED, font=('Arial', 9, 'bold'))
            self.device_status_label.pack(side=tk.LEFT)                 # place after the FQBN entry

        # Check right away rather than waiting for the next periodic tick, so
        # switching tabs doesn't leave "Checking..." showing for seconds.
        self._check_device_status()                                     # kick off an immediate status refresh

    def _select_device(self, device):
        """Switches active device, refreshes UI/config.

        Args:
            device (Device): the device to make active.

        Returns:
            None.
        """
        self.active_device = device                                    # record the new active device
        self._update_button_styles()                                    # repaint the device button row
        self.sketch_path_var.set(self.active_device.sketch_path)      # show this device's sketch path
        self._update_device_config()                                    # rebuild the serial/WiFi config sub-panel

        # Update console connection defaults based on device type
        if self.active_device.device_type == 'serial':                # serial device selected
            self.flash_port_var.set(                                   # default the flash port to this device's or the first detected one
                self.active_device.serial_port or (self.serial_ports[0] if self.serial_ports else ''))
            self._auto_set_console_serial()                             # sync the console's own Serial/Baud fields too
        else:                                                            # WiFi device selected
            self.telnet_ip_var.set(self.active_device.ip or '192.168.1.203') # default the console's telnet IP
            self.telnet_port_var.set(self.active_device.telnet_port or 23) # default the console's telnet port

    def _refresh_serial_ports(self):
        """Re-scans serial ports, updates combo values.

        Returns:
            None.
        """
        ports = get_serial_ports()                                     # ask the OS for currently-enumerated serial ports
        self.serial_ports = [p[0] for p in ports]                      # keep just the device names
        self.serial_port_combo['values'] = self.serial_ports           # refresh the console's own port dropdown

        # Keep the Configuration-panel port field (only present while a serial
        # device is selected) in sync with what's actually detected.
        if self.active_device.device_type == 'serial' and hasattr(self, 'flash_port_combo'): # the Configuration panel's port field exists
            self.flash_port_combo['values'] = self.serial_ports        # refresh its dropdown values too
            if not self.flash_port_var.get().strip() and self.serial_ports: # it was empty and a port is now available
                self.flash_port_var.set(self.serial_ports[0])          # auto-fill with the first detected port

        self._auto_set_console_serial()                                 # keep the console's Serial/Baud fields in sync too

    def _auto_set_console_serial(self):
        """Auto-fills console Port/Baud from device.

        Returns:
            None.
        """
        device = self.active_device                                    # the currently-active device
        port = self.flash_port_var.get().strip() or device.serial_port or (self.serial_ports[0] if self.serial_ports else '') # best available port, in priority order
        if port:                                                        # only set if we actually found one
            self.serial_port_var.set(port)                              # apply it to the console's own port field
        self.baud_var.set(device.baud)                                  # always apply the device's configured baud rate

    _STATUS_POLL_MS = 3000  # how often the Online/Offline indicator re-checks

    def _start_status_monitor(self):
        """Schedules recurring online/offline status check.

        Returns:
            None: reschedules itself via root.after() as a side effect, forever.
        """
        self._check_device_status()                                     # run an immediate check
        self.root.after(self._STATUS_POLL_MS, self._start_status_monitor) # schedule the next check

    def _check_device_status(self):
        """Checks serial presence or pings WiFi device.
        Serial: is the configured port actually enumerated right now (board
        plugged in over USB)? Cheap/local, checked synchronously.
        WiFi: is the IP actually reachable on the network right now (a
        necessary precondition for OTA to have any chance of working)? Uses a
        blocking socket connect, so it runs on a background thread and the
        active device is re-checked before applying the result, in case the
        user switched tabs while the check was still in flight.

        Returns:
            None: applies the result via _set_device_status(), synchronously for serial or asynchronously for WiFi.
        """
        if not hasattr(self, 'device_status_var'):                     # Configuration panel not built yet, or torn down mid-switch
            return  # Configuration panel not built yet, or torn down mid-switch # nothing to update

        device = self.active_device                                    # snapshot which device this check is for

        if device.device_type == 'serial':                             # serial device - check port enumeration
            ports = get_serial_ports()                                 # re-scan the OS's serial port list
            self.serial_ports = [p[0] for p in ports]                  # keep just the device names
            configured_port = (self.flash_port_var.get().strip() if hasattr(self, 'flash_port_var') else '') # the port currently configured
            online = bool(configured_port) and configured_port in self.serial_ports # online iff that port is actually present
            self._set_device_status(online, device)                    # apply immediately - this check is cheap/synchronous
        else:                                                            # WiFi device - check network reachability
            ip = self.wifi_ip_var.get().strip() if hasattr(self, 'wifi_ip_var') else device.ip # the IP currently configured

            def worker():
                """Nested thread func pinging WiFi device.

                Returns:
                    None: applies the result via root.after() as a side effect.
                """
                # ICMP ping instead of a telnet-port probe: the ESP8266
                # answers ping at the OS/WiFi level as soon as it has an IP,
                # before the sketch has even reached setup() - so it reports
                # "online" sooner (e.g. right after an OTA reboot) than
                # waiting for the telnet server specifically to be listening.
                online = bool(ip) and ping_host(ip, timeout_ms=1000)   # blocking ping, hence the worker thread
                self.root.after(0, lambda: self._set_device_status(online, device)) # apply the result on the UI thread

            threading.Thread(target=worker, daemon=True).start()       # don't block the UI while pinging

    def _set_device_status(self, online, checked_device):
        """Updates online/offline label for device.

        Args:
            online (bool): whether the device was found online.
            checked_device (Device): which device this result is for (may be stale).

        Returns:
            None.
        """
        # The active tab may have changed while an async WiFi check was still
        # running - don't paint a stale result over the now-different panel.
        if self.active_device is not checked_device or not hasattr(self, 'device_status_var'): # stale result or panel gone
            return                                                      # discard it
        try:                                                            # the widget could be destroyed mid-update (rapid tab switching)
            if online:                                                  # device is reachable
                self.device_status_var.set("● Online")                 # show the online indicator
                self.device_status_label.config(fg=ACCENT_GREEN)       # in green
            else:                                                       # device is not reachable
                self.device_status_var.set("● Offline")                # show the offline indicator
                self.device_status_label.config(fg=ACCENT_RED)         # in red
        except tk.TclError:                                             # widget no longer exists
            pass  # widget was destroyed mid-update (rapid tab switching) - harmless # safe to ignore

    def _browse_sketch(self):
        """Opens file dialog to pick .ino sketch.

        Returns:
            None: updates sketch_path_var and the active device's sketch_path as a side effect.
        """
        filename = filedialog.askopenfilename(                         # native file-open dialog
            title="Select Arduino Sketch",
            filetypes=[("Arduino Sketch", "*.ino"), ("All Files", "*.*")]
        )
        if filename:                                                    # user actually picked a file (didn't cancel)
            self.sketch_path_var.set(filename)                         # reflect it in the UI
            self.active_device.sketch_path = filename                  # and persist it on the device object

    # Fixed column widths so the console lines up like a table (Consolas is monospace)
    _TS_COL_WIDTH = 14   # "[HH:MM:SS.mmm]"                            # width reserved for the timestamp column
    _TAG_COL_WIDTH = 9   # "[SERIAL] " / "[TELNET] " / "[OUTPUT] "     # width reserved for the source-tag column

    # tag -> (bracket label, Tk color-tag name). "serial_sent"/"telnet_sent" show
    # the same [SERIAL]/[TELNET] label as received data but color it differently
    # (see 'sent' tag config) so commands you typed stand out from device output.
    _TAG_INFO = {                                                       # maps a logical tag name to its display label and Tk color tag
        'serial': ('[SERIAL]', 'serial'),
        'telnet': ('[TELNET]', 'telnet'),
        'serial_sent': ('[SERIAL]', 'sent'),
        'telnet_sent': ('[TELNET]', 'sent'),
        'dbgflag': ('[DBGFLAG]', 'sent'),
    }

    # Wire index order for SET_DEBUG_FLAGS' `module` field / TELEM_DEBUG_FLAGS'
    # bit position - must match the SmartTV's DebugConfig.h DBG::Module enum
    # exactly (0=NET..14=TASK). Same list, same order as the phone app's
    # SettingsManager.SET_DebugFlagModule and TestMode HTA's data.js.
    _DEBUG_FLAG_MODULES = ['NET', 'LED', 'TV', 'MOTION', 'HB', 'EE', 'UDPRAW', # module index 0-6
                            'BME', 'LISENS', 'APP', 'DIF', 'MQTT', 'MQTTCRED', 'TELNET', 'TASK'] # module index 7-14

    # Group id per _DEBUG_FLAG_MODULES entry (index-parallel) - purely a
    # display grouping/colour aid, no wire meaning. Same grouping and same
    # colours as the phone app's MainActivity.DEBUG_FLAG_GROUP_COLOR/NAME
    # (see colors.xml's dbgflag_group_* entries) so the two tools group
    # modules identically.
    _DEBUG_FLAG_MODULE_GROUP = [0, 1, 3, 2, 1, 3, 1, 2, 2, 3, 3, 0, 0, 0, 3] # display group id per module, index-parallel to _DEBUG_FLAG_MODULES
    _DEBUG_FLAG_GROUP_NAMES = ['NETWORK', 'VISUAL', 'SENSOR', 'SYSTEM'] # display names for the 4 groups
    _DEBUG_FLAG_GROUP_COLORS = ['#5FA8AE', '#A66FD9', '#6FAE4A', '#D9883C'] # header colours for the 4 groups

    def _log(self, text_widget, message, timestamp=True, tag=None):
        """Log message to text widget in aligned columns: <timestamp> [<tag>] <message>

        The tag column is only shown when a source tag (serial/telnet) is given -
        untagged messages (e.g. build output) skip straight from timestamp to
        message, no "[OUTPUT]" filler.

        Every line of `message` gets its own timestamp + tag prefix (not just the
        first), so multi-line dumps like the telnet help banner stay in-column
        instead of trailing off with raw, unprefixed text.

        Args:
            text_widget (scrolledtext.ScrolledText): the console/build-output widget to append to.
            message (str): the (possibly multi-line) text to log.
            timestamp (bool): whether to prefix each line with a timestamp column.
            tag (str|None): key into _TAG_INFO selecting a bracket label + color, or None for plain text.

        Returns:
            None: appends formatted, tagged lines to text_widget as a side effect.
        """
        # Only keep auto-scrolling while the user is already at (or very near)
        # the bottom - if they've scrolled up to read something, a fresh line
        # arriving shouldn't yank the view back down out from under them.
        # Captured before the insert since inserting new lines shifts the
        # fraction yview() would report afterward.
        was_at_bottom = text_widget.yview()[1] >= 0.999                # whether the view was already scrolled to the bottom

        info = self._TAG_INFO.get(tag)                                  # look up this tag's (label, color) pair, if any
        color_tag = info[1] if info else None                          # the Tk tag name to color the message with
        tag_field = info[0].ljust(self._TAG_COL_WIDTH) + ' ' if info else '' # the bracket label column, padded, or empty

        if timestamp:                                                   # a timestamp column was requested
            now = time.time()                                          # current wall-clock time
            # time.strftime has no %f (milliseconds) support - build it manually
            ts_field = time.strftime('[%H:%M:%S', time.localtime(now)) + f".{int(now % 1 * 1000):03d}]" # HH:MM:SS.mmm, built by hand
        else:                                                            # no timestamp requested
            ts_field = ''                                                # empty column
        ts_field = ts_field.ljust(self._TS_COL_WIDTH)                  # pad to the fixed column width either way

        # Split on any line breaks so every line of the message gets the same
        # timestamp/tag prefix and stays aligned in its own columns.
        lines = message.splitlines() or ['']                           # split multi-line messages; a truly empty message still logs one blank line

        for line in lines:                                              # walk every line of the (possibly multi-line) message
            formatted_line = f"{ts_field} {tag_field}{line}"           # assemble the full column-aligned line

            # Line number BEFORE inserting: at this point 'end-1c' points at the
            # (empty) line the new text is about to occupy. Computing it AFTER
            # the insert (as this used to) is off by one - Text always keeps a
            # trailing phantom empty line, so 'end-1c' post-insert lands on
            # *that* line instead of the one just written, and tag_add silently
            # no-ops on an empty range. That's why colors never showed up.
            line_num = int(text_widget.index('end-1c').split('.')[0]) # capture the line number BEFORE inserting (see comment above)
            text_widget.insert(tk.END, formatted_line + "\n")          # append the formatted line

            try:                                                        # tag_add can no-op/fail on an unexpected range
                if timestamp:                                            # only color the timestamp column if one was written
                    text_widget.tag_add('ts', f"{line_num}.0", f"{line_num}.{self._TS_COL_WIDTH}") # dim the timestamp column
                if color_tag:                                            # this tag has an associated color
                    # Color the tag AND the message body (not just the tag word) so
                    # Serial vs Telnet lines are visually distinct at a glance while
                    # scrolling, not just when reading the small tag label closely.
                    tag_start_col = self._TS_COL_WIDTH + 1  # +1 for the space between columns # where the tag/message portion starts
                    text_widget.tag_add(color_tag, f"{line_num}.{tag_start_col}", f"{line_num}.end") # color from there to the end of the line
            except Exception:                                           # tag coloring failed for some reason
                # Tag coloring failed, but the line was already inserted
                pass                                                     # the text itself is still there, just uncolored

        if was_at_bottom:                                                # the view was at the bottom before this insert
            text_widget.see(tk.END)                                     # keep it pinned to the bottom, following new output

    def _make_build_callback(self):
        """Build a callback for ArduinoCompiler ops (compile/flash/flash_ota).
        These run on a worker thread, so every UI touch is marshaled onto the
        main thread via root.after - Tk widgets are not thread-safe.

        Returns:
            callable: a fn(status, message) suitable for passing to ArduinoCompiler methods.
        """
        def callback(status, message):
            """Nested dispatcher marshaling onto UI thread.

            Args:
                status (str): one of "start"/"success"/"error"/"output"/"progress"/"progress_only".
                message (str): the associated message/line text.

            Returns:
                None: schedules apply() on the Tk main thread via root.after().
            """
            def apply():
                """Nested UI-thread handler updating log/progress/buttons.

                Returns:
                    None: mutates build_output, status_var, progress_var, and compile_btn as a side effect.
                """
                if status in ("start", "success", "error"):            # major lifecycle events - always logged with a timestamp
                    self._log(self.build_output, message)               # log the event
                    if status == "start":                                # an operation just started
                        # The Compile button becomes a Stop button only while a
                        # stoppable phase (compile / core install) is running -
                        # flashing/uploading can't be safely interrupted.
                        if self.compiler.current_operation in ["compile", "core_install"]: # a stoppable phase
                            self.compile_btn.config(text="Stop")        # let the button double as Stop
                        else:                                            # a non-stoppable phase (flash/OTA)
                            self.compile_btn.config(text="Compile")     # keep the normal label
                    elif status == "success":                            # the operation finished successfully
                        self.status_var.set("Success")                  # update the (internal) status string
                        self.progress_var.set(100)                      # snap the progress bar to full
                        self.compile_btn.config(text="Compile")         # restore the normal label
                    elif status == "error":                              # the operation failed
                        self.status_var.set("Error")                    # update the (internal) status string
                        self.progress_var.set(0)                        # reset the progress bar
                        self.compile_btn.config(text="Compile")         # restore the normal label
                elif status == "output":                                 # a raw output line from the subprocess
                    self._log(self.build_output, message, timestamp=False) # log it without a timestamp (too noisy otherwise)
                elif status == "progress_only":                          # a line carrying a percentage, not meant for the log
                    # Extract percentage without showing output
                    if '%' in message:                                  # only bother parsing if a percent sign is present
                        try:                                             # the regex/float conversion could fail on odd input
                            # Look for patterns like "45%" or "45 %"
                            match = re.search(r'(\d+)\s*%', message)   # find the numeric percentage
                            if match:                                    # found one
                                self.progress_var.set(float(match.group(1))) # drive the progress bar directly from it
                        except:                                          # parsing failed
                            pass                                         # just skip updating progress this tick
                elif status == "progress":                               # a heartbeat tick with no real percentage available
                    self.status_var.set(message)                        # show the raw progress message as status
                    # Estimate progress from elapsed time, since Flash/OTA give
                    # no real percentage the way Compile does. The reference
                    # duration must roughly match how long the operation
                    # actually takes - using the full 300s operation timeout as
                    # the denominator here made the bar crawl to ~5% over a
                    # typical 15s flash and look "stuck at 0" the whole time.
                    if "elapsed" in message:                             # this heartbeat message carries an elapsed-time figure
                        try:                                              # parsing could fail on unexpected message shape
                            match = re.search(r'(\d+)s elapsed', message) # extract the elapsed-seconds figure
                            if match:                                     # found one
                                elapsed = int(match.group(1))            # elapsed seconds so far
                                if message.startswith(("Flash:", "WiFi OTA:")): # a flash/OTA operation
                                    reference_seconds = 30   # typical upload: 10-25s # tuned reference duration for this operation type
                                elif message.startswith("Compilation:"):  # a compile operation
                                    reference_seconds = 60   # typical compile: 10-40s # tuned reference duration for this operation type
                                else:                                      # anything else (core/platform install)
                                    reference_seconds = 300  # core/platform install: can be slow # a much longer reference duration
                                progress = min(95, (elapsed / reference_seconds) * 100)  # Max 95% until success # cap below 100% until a real success arrives
                                self.progress_var.set(progress)          # drive the progress bar from the estimate
                        except:                                          # parsing/math failed
                            pass                                         # just skip updating progress this tick
            self.root.after(0, apply)                                   # marshal every UI update onto the main thread
        return callback                                                 # hand back the ready-to-use callback

    def _on_compile_button(self):
        """Compile button doubles as Stop while a compile/core-install is running.

        Returns:
            None: routes to _stop_operation() or _compile() as a side effect.
        """
        if self.compiler.running and self.compiler.current_operation in ("compile", "core_install"): # a stoppable phase is active
            self._stop_operation()                                      # this click means Stop
        elif self._operation_busy:                                     # something else (e.g. a flash's upload phase) is running
            # Something else (e.g. a Flash's upload phase) is already running -
            # Stop only applies to the stoppable compile phase, so just ignore
            # rather than starting a second, overlapping compile.
            return                                                      # ignore the click entirely
        else:                                                            # nothing running - this click means Compile
            self._compile()                                              # start a fresh compile

    def _compile(self):
        """Starts compile-only operation on worker thread.

        Returns:
            None.
        """
        if self._operation_busy:                                        # guard against a second concurrent operation
            return                                                       # ignore the click
        self._begin_operation()                                         # mark busy, disable Flash

        sketch_path = self.sketch_path_var.get()                       # sketch to compile
        fqbn = self.active_device.fqbn                                  # board to compile for
        self.progress_var.set(0)                                        # reset the progress bar
        self._log(self.build_output, f"Compiling {os.path.basename(sketch_path)} for {fqbn}...") # announce the compile
        self.status_var.set("Compiling...")                            # update the (internal) status string

        def worker():
            """Nested thread func calling compiler.compile.

            Returns:
                None: runs the compile and always calls _end_operation() afterward.
            """
            try:                                                        # ensure _end_operation always runs, even on an exception
                self.compiler.compile(sketch_path, fqbn, self._make_build_callback()) # perform the (potentially slow) compile
            finally:                                                    # always clean up busy state
                self.root.after(0, self._end_operation)                # re-enable Flash on the UI thread

        thread = threading.Thread(target=worker)                       # background thread so the UI stays responsive
        thread.daemon = True                                            # never block app exit
        thread.start()                                                  # kick it off

    def _begin_operation(self):
        """Mark a compile/flash cycle as in progress and disable Flash so a
        second click can't spawn a concurrent, overlapping operation - which
        previously raced two independent post-flash telnet reconnect
        sequences against each other, among other things. Compile stays
        enabled since it doubles as Stop during its own stoppable phase.

        Returns:
            None.
        """
        self._operation_busy = True                                    # mark an operation in progress
        self.flash_btn.state(['disabled'])                              # prevent a second, overlapping Flash click

    def _end_operation(self):
        """Clears busy flag, re-enables Flash button.

        Returns:
            None.
        """
        self._operation_busy = False                                    # clear the busy flag
        self.flash_btn.state(['!disabled'])                             # re-enable the Flash button

    def _stop_operation(self):
        """Stops current compiler operation, resets UI.

        Returns:
            None.
        """
        if self.compiler.stop():                                        # actually stopped something
            self._log(self.build_output, "Operation stopped by user")  # log the manual stop
            self.status_var.set("Stopped")                              # update the (internal) status string
            self.progress_var.set(0)                                    # reset the progress bar
            self.compile_btn.config(text="Compile")                    # restore the normal button label

    def _flash(self):
        """Resolves target port/IP, starts compile+flash thread.

        Returns:
            None.
        """
        if self._operation_busy:                                        # guard against a second concurrent operation
            self._log(self.build_output, "A compile/flash is already running - please wait for it to finish") # tell the user why nothing happened
            return                                                       # ignore the click
        self._begin_operation()                                         # mark busy, disable Flash

        device = self.active_device                                    # the device being flashed
        sketch_path = self.sketch_path_var.get()                       # sketch to compile+flash
        self.progress_var.set(0)                                        # reset the progress bar

        if device.device_type == 'serial':                              # USB/serial-flashed device
            # Prefer the port the user typed/selected in the Configuration panel
            port = self.flash_port_var.get().strip() or device.serial_port # configured port, falling back to the device's own default
            if not port:                                                 # still nothing configured
                # Auto-detect if still not specified
                ports = get_serial_ports()                              # re-scan for any available port
                if ports:                                                 # found at least one
                    port = ports[0][0]                                   # use the first detected port
                    self._log(self.build_output, f"Auto-detected port: {port}") # tell the user which one was picked
                else:                                                     # nothing detected at all
                    self._log(self.build_output, "No serial ports found") # explain the failure
                    self.status_var.set("Error")                        # update the (internal) status string
                    self._end_operation()                                # clear the busy state before bailing
                    return                                                # can't flash without a port
            target = ('serial', port)                                    # target tuple consumed by _compile_then_flash_body
        else:                                                            # WiFi/OTA-flashed device
            target = ('wifi', (self.wifi_ip_var.get(), self.wifi_port_var.get())) # target tuple consumed by _compile_then_flash_body

        thread = threading.Thread(target=self._compile_then_flash,     # background thread so the UI stays responsive
                                 args=(sketch_path, device.fqbn, target, device.ota_password, device.telnet_port or 23))
        thread.daemon = True                                            # never block app exit
        thread.start()                                                  # kick it off

    def _compile_then_flash(self, sketch_path, fqbn, target, ota_password=None, telnet_port=23):
        """Worker wrapper ensuring _end_operation runs.
        target: ('serial', port) or ('wifi', (ip, port))

        Args:
            sketch_path (str): the sketch to compile+flash.
            fqbn (str): fully-qualified board name.
            target (tuple): ('serial', port) or ('wifi', (ip, port)).
            ota_password (str|None): OTA password, if the target is WiFi.
            telnet_port (int): the device's Telnet console port, for the post-flash reconnect.

        Returns:
            None.
        """
        try:                                                            # ensure _end_operation always runs, even on an exception
            self._compile_then_flash_body(sketch_path, fqbn, target, ota_password, telnet_port) # do the actual compile+flash work
        finally:                                                        # always clean up busy state
            self.root.after(0, self._end_operation)                    # re-enable Flash on the UI thread

    def _compile_then_flash_body(self, sketch_path, fqbn, target, ota_password, telnet_port):
        """Compiles, suspends console, flashes, queues reconnect.

        Args:
            sketch_path (str): the sketch to compile+flash.
            fqbn (str): fully-qualified board name.
            target (tuple): ('serial', port) or ('wifi', (ip, port)).
            ota_password (str|None): OTA password, if the target is WiFi.
            telnet_port (int): the device's Telnet console port, for the post-flash reconnect.

        Returns:
            None.
        """
        callback = self._make_build_callback()                         # shared UI-updating callback for compile and flash
        mode, dest = target                                             # unpack the target tuple

        self.root.after(0, lambda: self.status_var.set("Compiling...")) # update status on the UI thread
        ok, msg = self.compiler.compile(sketch_path, fqbn, callback)   # compile first - flashing a stale/missing binary would be pointless
        if not ok:                                                      # compile failed
            self.root.after(0, lambda: self.status_var.set("Error"))   # reflect the failure
            self.root.after(0, lambda: self.progress_var.set(0))       # reset the progress bar
            return                                                      # don't attempt to flash a failed build

        # Reset progress for flash phase
        self.root.after(0, lambda: self.progress_var.set(0))           # start the flash phase's progress fresh

        # Close existing connections for flash
        self.root.after(0, lambda: self._suspend_console_connection(mode, dest)) # free the port/socket the flash needs
        time.sleep(0.3)  # let COM/socket release before flash claims it # brief pause so the OS actually releases the resource

        # Perform flash
        if mode == 'serial':                                            # USB/serial flash
            self._log(self.build_output, f"=== Flashing to {dest} ===") # announce the flash
            self.root.after(0, lambda: self.status_var.set("Flashing...")) # update status on the UI thread
            self.compiler.flash(sketch_path, dest, fqbn, callback)     # perform the serial upload
        else:                                                            # WiFi OTA flash
            ip, port = dest                                              # unpack the WiFi target
            self._log(self.build_output, f"=== WiFi OTA to {ip}:{port} ===") # announce the flash
            self.root.after(0, lambda: self.status_var.set("Flashing...")) # update status on the UI thread
            self.compiler.flash_ota(sketch_path, ip, port, fqbn, callback, ota_password) # perform the OTA upload

        # Always auto-connect after flash to the target port
        if mode == 'serial':                                            # serial flash just completed
            self._resume_connections.append(('serial', dest, 115200))  # Default baud rate # queue a serial reconnect at a safe default baud
        else:                                                            # WiFi/OTA flash just completed
            # dest's port is the OTA/flash port (e.g. 8266) - NOT the telnet
            # port. Reusing it here meant every post-OTA-flash auto-reconnect
            # tried to open a telnet session against the OTA port and got
            # refused for the device's entire uptime, no matter how long it
            # retried, while a real telnet connect on the correct port (23)
            # worked instantly the whole time. Confirmed via the self-test
            # suite - "actively refused" never once cleared over 2+ minutes
            # of retries, despite ping and a direct telnet connect both
            # working fine throughout.
            ip, _ota_port = dest                                        # only the IP is reused - the OTA port is discarded
            self._resume_connections.append(('telnet', ip, telnet_port)) # queue a telnet reconnect on the real console port

        self.root.after(0, self._resume_console_connection)            # reopen whatever was suspended, on the UI thread

    def _suspend_console_connection(self, mode=None, dest=None):
        """Closes only the conflicting serial/telnet link before flash.
        A serial upload only needs its own COM port free (telnet runs over TCP,
        totally unrelated to that port, so it's never touched for a serial
        flash regardless of which device it's connected to - e.g. flashing
        the SmartTV over USB must not drop an unrelated telnet session to
        the Diffuser, or vice versa). A WiFi OTA flash only risks
        contending with a telnet session to the SAME device (shared RAM/
        WiFi buffers on that one target) - a session to some other device
        stays open too. mode/dest mirror _flash()'s target tuple: ('serial',
        port) or ('wifi', (ip, port)).

        Args:
            mode (str|None): 'serial' or 'wifi', matching the flash target.
            dest: the port (serial) or (ip, port) tuple (wifi) being flashed.

        Returns:
            None: closes the conflicting connection and records it in self._resume_connections as a side effect.
        """
        self._resume_connections = []                                   # reset - only THIS flash's suspended link(s) should be queued
        if mode == 'serial':                                            # a serial flash needs its own COM port free
            if (self.serial_connection and self.serial_connection.is_connected() # a serial connection is open
                    and self.serial_connection.port == dest):          # and it's on the exact port being flashed
                self._resume_connections.append(('serial', self.serial_connection.port, self.serial_connection.baudrate)) # remember it for reopening
                self._log(self.build_output, "Closing serial connection before flash...") # tell the user why the console went quiet
                self._disconnect_serial()                                # actually close it, freeing the port
        elif mode == 'wifi':                                            # a WiFi OTA flash only risks contending with the SAME device's telnet
            ip, _port = dest                                            # the device's IP being flashed
            if (self.telnet_connection and self.telnet_connection.is_connected() # a telnet connection is open
                    and self.telnet_connection.host == ip):             # and it's to the exact device being flashed
                self._resume_connections.append(('telnet', self.telnet_connection.host, self.telnet_connection.port)) # remember it for reopening
                self._log(self.console_output, "Closing telnet connection before flash...") # tell the user why the console went quiet
                self._disconnect_telnet()                                # actually close it

    def _resume_console_connection(self):
        """Reopens links closed for flash via retry chains.

        Returns:
            None: clears the console and starts a reconnect-with-retry chain per suspended connection as a side effect.
        """
        # Clear console before reconnecting
        self.console_output.delete(1.0, tk.END)                        # start the post-flash console fresh

        for kind, a, b in self._resume_connections:                    # walk every connection that was suspended for this flash
            if kind == 'serial':                                        # a serial connection needs reopening
                self.serial_port_var.set(a)                             # restore its port
                self.baud_var.set(b)                                    # restore its baud rate
                # Not a plain _connect_serial(): esptool has only just closed
                # the port, and Windows can briefly keep holding the OS-level
                # handle before it's actually free - an instant single
                # attempt here regularly lost that race with
                # PermissionError(13, 'Access is denied').
                self._reconnect_serial_with_retry()                     # retry until the OS actually releases the port
            else:                                                        # a telnet connection needs reopening
                self.telnet_ip_var.set(a)                                # restore its IP
                self.telnet_port_var.set(b)                             # restore its port
                # Not a plain _connect_telnet(): right after an OTA flash the
                # device is mid-reboot (espota reports success the instant the
                # device acks the upload and starts ESP.restart(), well before
                # WiFi/telnet are back up), so an instant single attempt is
                # near-certain to fail with "refused"/"timed out" - that's
                # exactly what was showing up here.
                self._reconnect_telnet_with_retry()                     # retry until the device finishes rebooting/rejoining WiFi
        self._resume_connections = []                                   # every queued connection has now been (re)started

    # esptool closes the port itself right after flashing, but Windows can
    # take a moment to actually release the underlying OS handle - a single
    # immediate reopen here regularly raced that and lost with
    # PermissionError(13, 'Access is denied'). This is a local resource, not
    # a network round-trip like the telnet reboot wait below, so the budget
    # and delay are both far shorter.
    _SERIAL_RECONNECT_BUDGET_S = 5                                      # total time budget for the serial reconnect chain
    _SERIAL_RECONNECT_DELAY_MS = 250                                    # delay between serial reconnect attempts

    def _reconnect_serial_with_retry(self, deadline=None, attempt=0, token=None):
        """Retries serial reconnect until budget expires.
        pyserial's open() fails (or
        succeeds) essentially instantly, so unlike the telnet chain below
        this runs straight on the UI thread instead of a worker thread.

        token: mirrors _reconnect_telnet_with_retry's cancellation guard - a
        manual Connect/Disconnect click (or a newer chain) supersedes and
        silently stops this one. See that method's docstring for why a
        stale chain left running is worse than it sounds.

        Args:
            deadline (float|None): time.time() cutoff for giving up; None on the first call, computed then.
            attempt (int): 0-based attempt counter (informational only).
            token (int|None): this chain's cancellation token; None on the first call, assigned then.

        Returns:
            None: connects and updates UI state on success, or reschedules itself via root.after() until the deadline.
        """
        now = time.time()                                                # current time, used for both deadline math and staleness checks
        first_call = deadline is None                                   # true only on the very first invocation
        if first_call:                                                  # establish this chain's identity and deadline
            self._serial_reconnect_token += 1                           # invalidate any previous chain
            token = self._serial_reconnect_token                        # this chain's own token
            deadline = now + self._SERIAL_RECONNECT_BUDGET_S           # compute the absolute cutoff time
        elif token != self._serial_reconnect_token:                    # a newer chain (or a manual action) has taken over
            return  # superseded - a manual connect/disconnect or a newer chain took over # stop silently

        port = self.serial_port_var.get().strip()                      # port to attempt (kept in sync by _resume_console_connection)
        baud = self.baud_var.get()                                      # baud to attempt

        conn = SerialConnection(port, baud)                            # fresh connection object for this attempt
        success, message = conn.connect()                              # try to open the port

        if success:                                                     # reconnected
            self.serial_connection = conn                               # adopt this connection as the active one
            self._log(self.console_output, f"Connected to {port} @ {baud}", tag='serial') # confirm to the user
            self.serial_connect_btn.state(['disabled'])                 # reflect connected state in the UI
            self.serial_disconnect_btn.state(['!disabled'])            # reflect connected state in the UI
            return                                                      # chain is done

        if now >= deadline:                                             # out of time
            self._log(self.console_output, f"Connection failed: {message}", tag='serial') # report the final failure
            return                                                      # give up

        self.root.after(self._SERIAL_RECONNECT_DELAY_MS,               # try again after a short delay
                       lambda: self._reconnect_serial_with_retry(deadline, attempt + 1, token))

    # A device's WiFi-rejoin time after an OTA reboot varies a lot in
    # practice (observed anywhere from ~5s to 90s+ on the same device/network)
    # - a fixed attempt count either gives up too early on a slow reconnect or
    # wastes time on a fast one, so retry against a total time budget instead.
    _TELNET_RECONNECT_BUDGET_S = 120                                    # total time budget for the telnet reconnect chain
    _TELNET_RECONNECT_DELAY_MS = 3000                                   # delay between telnet reconnect attempts
    _TELNET_RECONNECT_LOG_EVERY_S = 15  # periodic debug status, not spammy # minimum gap between "still retrying" status lines
    # espota reports OTA "success" the instant the device acks the upload and
    # starts ESP.restart() - not once it's actually finished rebooting. A
    # first reconnect attempt right then can catch the device in some
    # not-actually-ready transient state: the TCP accept succeeds, but the
    # link then gets forcibly reset (WinError 10054) on first real use.
    # Confirmed live: a reconnect that succeeded in 9ms broke exactly this
    # way a few seconds later. Waiting before the very first attempt avoids
    # racing that window.
    _TELNET_RECONNECT_INITIAL_DELAY_MS = 5000                           # cool-down before the very first telnet reconnect attempt

    def _reconnect_telnet_with_retry(self, deadline=None, attempt=0, last_log=None, token=None):
        """Retries telnet reconnect after OTA reboot.
        Each attempt's blocking socket connect runs on a
        worker thread so the wait doesn't freeze the UI. Logs the start, a
        periodic status line with the last error seen (debug visibility
        without spamming every ~3s attempt), and the final outcome.

        token: this chain silently stops the moment it's no longer current -
        i.e. the user clicked Connect/Disconnect manually, or another chain
        was started. Without this, a stale chain kept running in the
        background indefinitely (nothing ever cancelled it), and its next
        tick could open a brand-new connection that - thanks to the device
        now always accepting a new client and dropping the old one - silently
        booted out whatever the user had just connected manually. That's
        what made "reconnect" seem broken only after a flash, and fine again
        after a full app restart (no stale chain left running).

        Args:
            deadline (float|None): time.time() cutoff for giving up; None on the first call, computed then.
            attempt (int): 0-based attempt counter, used in log messages.
            last_log (float|None): time.time() of the last periodic status line, for rate-limiting.
            token (int|None): this chain's cancellation token; None on the first call, assigned then.

        Returns:
            None: starts a worker-thread connect attempt and reschedules via root.after() as a side effect.
        """
        now = time.time()                                                # current time, used for both deadline math and staleness checks
        first_call = deadline is None                                   # true only on the very first invocation
        if first_call:                                                  # establish this chain's identity, deadline, and initial cool-down
            self._telnet_reconnect_token += 1                           # invalidate any previous chain
            token = self._telnet_reconnect_token                        # this chain's own token
            deadline = now + self._TELNET_RECONNECT_BUDGET_S           # compute the absolute cutoff time
            last_log = now                                              # seed the periodic-log timer
            self._log(self.console_output,                              # announce the start of the retry chain
                     f"Waiting for device to come back online after reboot "
                     f"(retrying for up to {self._TELNET_RECONNECT_BUDGET_S}s)...", tag='telnet')
            # Cool-down before the first real attempt - see
            # _TELNET_RECONNECT_INITIAL_DELAY_MS above.
            self.root.after(self._TELNET_RECONNECT_INITIAL_DELAY_MS,   # wait out the reboot-transient window before trying at all
                           lambda: self._reconnect_telnet_with_retry(deadline, attempt, last_log, token))
            return                                                      # the real first attempt happens after this delay
        elif token != self._telnet_reconnect_token:                    # a newer chain (or a manual action) has taken over
            return  # superseded - a manual connect/disconnect or a newer chain took over # stop silently

        ip = self.telnet_ip_var.get()                                   # target IP for this attempt
        port = self.telnet_port_var.get()                               # target port for this attempt

        def worker():
            """Nested thread func attempting telnet connect.

            Returns:
                None: applies the result via root.after() as a side effect.
            """
            # Must always reach root.after below, no matter what happens -
            # an uncaught exception here would kill the thread silently and
            # permanently stall the retry chain with no further log output,
            # looking exactly like "stuck after one message" even once the
            # device is back up and genuinely reachable.
            try:                                                        # guard against any exception silently killing the retry chain
                conn = TelnetConnection(ip, port, timeout=3)            # fresh connection object for this attempt
                success, message = conn.connect()                      # try to open the connection
            except Exception as e:                                     # something unexpected went wrong
                conn, success, message = None, False, str(e)           # treat it as a failed attempt, not a dead thread
            self.root.after(0, lambda: self._on_telnet_reconnect_result( # apply the result on the UI thread
                success, message, conn, ip, port, deadline, attempt + 1, last_log, token))

        threading.Thread(target=worker, daemon=True).start()           # don't block the UI while the connect attempt runs

    def _on_telnet_reconnect_result(self, success, message, conn, ip, port, deadline, attempt, last_log, token):
        """Applies/reschedules telnet reconnect attempt result.

        Args:
            success (bool): whether this attempt connected.
            message (str): success/failure message from the attempt.
            conn (TelnetConnection|None): the connection object, if successful.
            ip (str): the IP this attempt targeted.
            port (int): the port this attempt targeted.
            deadline (float): time.time() cutoff for the overall chain.
            attempt (int): this attempt's 1-based number.
            last_log (float): time.time() of the last periodic status line.
            token (int): this chain's cancellation token.

        Returns:
            None: adopts the connection on success, logs/reschedules on failure, or discards a superseded result.
        """
        if token != self._telnet_reconnect_token:                      # this chain was superseded while the connect() was in flight
            # Superseded while this attempt's connect() was in flight - don't
            # apply its result (could otherwise silently replace a connection
            # the user just made some other way) and don't reschedule.
            if success and conn:                                       # the now-irrelevant attempt actually succeeded
                conn.disconnect()                                       # close it - it must not silently take over
            return                                                      # do nothing else

        if success:                                                     # reconnected
            self.telnet_connection = conn                               # adopt this connection as the active one
            self._log(self.console_output,                              # confirm to the user, including how many attempts it took
                     f"Connected to {ip}:{port} (after {attempt} attempt{'s' if attempt != 1 else ''})", tag='telnet')
            self.telnet_connect_btn.state(['disabled'])                 # reflect connected state in the UI
            self.telnet_disconnect_btn.state(['!disabled'])            # reflect connected state in the UI
            return                                                      # chain is done

        now = time.time()                                                # current time, for deadline/log-rate checks
        if now >= deadline:                                             # out of time
            self._log(self.console_output,                              # report the final failure
                     f"Connection failed after {attempt} attempts: {message}", tag='telnet')
            return                                                      # give up

        if now - last_log >= self._TELNET_RECONNECT_LOG_EVERY_S:       # enough time has passed since the last status line
            self._log(self.console_output,                              # emit a periodic "still retrying" update
                     f"Still retrying ({int(deadline - now)}s left, attempt {attempt}) - "
                     f"last error: {message}", tag='telnet')
            last_log = now                                              # reset the rate-limiting timer

        self.root.after(self._TELNET_RECONNECT_DELAY_MS,               # try again after the configured delay
                       lambda: self._reconnect_telnet_with_retry(deadline, attempt, last_log, token))

    def _connect_serial(self):
        """Manually opens serial connection, updates buttons.

        Returns:
            None.
        """
        port = self.serial_port_var.get().strip()                      # the configured port
        if not port:                                                    # nothing configured yet
            self._refresh_serial_ports()                                # try to auto-populate one
            port = self.serial_port_var.get().strip()                  # re-read after the refresh
        baud = self.baud_var.get()                                      # the configured baud rate

        self.serial_connection = SerialConnection(port, baud)          # create the connection object
        success, message = self.serial_connection.connect()            # attempt to open it

        if success:                                                     # connected
            # Only a successful manual connect supersedes a still-running
            # post-flash retry chain - see _reconnect_serial_with_retry's
            # docstring (mirrors the same reasoning as the telnet token).
            self._serial_reconnect_token += 1                           # invalidate any stray auto-reconnect chain
            self._log(self.console_output, f"Connected to {port} @ {baud}", tag='serial') # confirm to the user
            self.serial_connect_btn.state(['disabled'])                 # reflect connected state in the UI
            self.serial_disconnect_btn.state(['!disabled'])            # reflect connected state in the UI
        else:                                                            # failed
            self._log(self.console_output, f"Connection failed: {message}", tag='serial') # report the failure

    def _disconnect_serial(self):
        """Closes serial connection, supersedes retry chain.

        Returns:
            None.
        """
        # Also supersede any pending auto-reconnect chain - an explicit
        # Disconnect means the user doesn't want to be reconnected out from
        # under them a moment later.
        self._serial_reconnect_token += 1                               # invalidate any pending auto-reconnect chain

        if self.serial_connection:                                      # only meaningful if actually connected
            self.serial_connection.disconnect()                        # close the underlying connection
            self.serial_connection = None                               # clear the reference
            self._log(self.console_output, "Disconnected", tag='serial') # confirm to the user
            self.serial_connect_btn.state(['!disabled'])                # reflect disconnected state in the UI
            self.serial_disconnect_btn.state(['disabled'])              # reflect disconnected state in the UI

    def _connect_telnet(self):
        """Manually opens telnet connection, updates buttons.

        Returns:
            None.
        """
        ip = self.telnet_ip_var.get()                                   # the configured IP
        port = self.telnet_port_var.get()                               # the configured port

        self.telnet_connection = TelnetConnection(ip, port)            # create the connection object
        success, message = self.telnet_connection.connect()            # attempt to open it

        if success:                                                     # connected
            # Only a *successful* manual connect supersedes any auto-reconnect
            # chain still running from an earlier flash - otherwise its next
            # tick could open a second connection and (since the device now
            # always accepts a new client and drops the old one) silently
            # boot out the one just made here. Bumping the token on a FAILED
            # manual attempt too was tried first and made things worse: a
            # manual click that missed the device's boot window would cancel
            # the auto chain and then not retry itself, leaving nothing
            # retrying at all - confirmed by the self-test suite.
            self._telnet_reconnect_token += 1                           # invalidate any stray auto-reconnect chain
            self._log(self.console_output, f"Connected to {ip}:{port}", tag='telnet') # confirm to the user
            self.telnet_connect_btn.state(['disabled'])                 # reflect connected state in the UI
            self.telnet_disconnect_btn.state(['!disabled'])            # reflect connected state in the UI
        else:                                                            # failed
            self._log(self.console_output, f"Connection failed: {message}", tag='telnet') # report the failure

    def _disconnect_telnet(self):
        """Closes telnet connection, supersedes retry chain.

        Returns:
            None.
        """
        # Also supersede any pending auto-reconnect chain - an explicit
        # Disconnect means the user doesn't want to be reconnected out from
        # under them a few seconds later.
        self._telnet_reconnect_token += 1                               # invalidate any pending auto-reconnect chain

        if self.telnet_connection:                                      # only meaningful if actually connected
            self.telnet_connection.disconnect()                        # close the underlying connection
            self.telnet_connection = None                               # clear the reference
            self._log(self.console_output, "Disconnected", tag='telnet') # confirm to the user
            self.telnet_connect_btn.state(['!disabled'])                # reflect disconnected state in the UI
            self.telnet_disconnect_btn.state(['disabled'])              # reflect disconnected state in the UI

    def _send_console_command(self):
        """Sends typed command to serial/telnet/both targets.

        Returns:
            None.
        """
        cmd = self.console_cmd_var.get()                                # the text currently typed into the command entry
        if not cmd:                                                     # nothing to send
            return                                                      # ignore an empty command

        target = self.cmd_target_var.get()                              # which transport(s) to send to
        sent = False                                                    # true once at least one transport actually sent it

        if target in ['serial', 'both'] and self.serial_connection:    # serial is a valid target and is connected
            success, message = self.serial_connection.send(cmd)        # attempt the send
            if success:                                                 # sent successfully
                self._log(self.console_output, f"> {cmd}", tag='serial_sent') # echo the sent command, distinctly colored
                sent = True                                              # record that something was sent
            else:                                                       # send failed
                self._log(self.console_output, f"Send failed: {message}", tag='serial') # report the failure

        if target in ['telnet', 'both'] and self.telnet_connection:    # telnet is a valid target and is connected
            success, message = self.telnet_connection.send(cmd)        # attempt the send
            if success:                                                 # sent successfully
                self._log(self.console_output, f"> {cmd}", tag='telnet_sent') # echo the sent command, distinctly colored
                sent = True                                              # record that something was sent
            else:                                                       # send failed
                self._log(self.console_output, f"Send failed: {message}", tag='telnet') # report the failure

        if sent:                                                        # at least one transport accepted the command
            self.console_cmd_var.set("")                                # clear the entry for the next command
        elif not self.serial_connection and not self.telnet_connection: # nothing sent because nothing is connected at all
            self._log(self.console_output, "Not connected to any interface") # explain why nothing happened

    def _clear_console(self):
        """Clears console output text widget.

        Returns:
            None.
        """
        self.console_output.delete(1.0, tk.END)                        # remove every line from the console output

    def _start_console_update(self):
        """Schedules recurring console poll tick.

        Returns:
            None: reschedules itself via root.after() as a side effect, forever.
        """
        self._update_console()                                          # run an immediate poll
        self.console_update_timer = self.root.after(100, self._start_console_update) # schedule the next poll

    def _update_console(self):
        """Pulls queued serial/telnet data into console, updates indicators.

        Returns:
            None.
        """
        # Get data from both connections and display in same console with colored tags
        if self.serial_connection:                                      # a serial connection exists
            data = self.serial_connection.get_data()                   # drain every queued line
            for d in data:                                              # walk each line
                self._log(self.console_output, d, timestamp=True, tag='serial') # log it, tagged as serial
        if self.telnet_connection:                                      # a telnet connection exists
            data = self.telnet_connection.get_data()                   # drain every queued line
            for d in data:                                              # walk each line
                self._log(self.console_output, d, timestamp=True, tag='telnet') # log it, tagged as telnet

        self._update_online_indicator(self.serial_connection, self.serial_online_var, self.serial_online_label) # refresh the serial liveness label
        self._update_online_indicator(self.telnet_connection, self.telnet_online_var, self.telnet_online_label) # refresh the telnet liveness label

    def _update_online_indicator(self, connection, text_var, label):
        """Refreshes one ONLINE/OFFLINE liveness label.
        Blank while not
        connected at all, so it doesn't compete visually with the
        Connect/Disconnect buttons for "is there a session" - only whether
        an existing session is actually hearing from the board.

        Args:
            connection (SerialConnection|TelnetConnection|None): the connection to check, or None if not connected.
            text_var (tk.StringVar): the indicator label's text variable.
            label (tk.Label): the indicator label widget, for color updates.

        Returns:
            None.
        """
        if connection is None:                                          # no session at all
            text_var.set("")                                            # leave the indicator blank
            return                                                      # nothing more to do
        if connection.is_online():                                      # the board has been heard from recently
            text_var.set("[ONLINE]")                                   # show the online indicator
            label.config(fg=ACCENT_GREEN)                               # in green
        else:                                                            # connected, but silent for too long
            text_var.set("[OFFLINE]")                                  # show the offline indicator
            label.config(fg=ACCENT_RED)                                 # in red


def main():
    """Enforces single instance, builds root window, runs mainloop.

    Returns:
        None.
    """
    _enforce_single_instance()                                          # kill any prior instance, claim the lock file
    root = tk.Tk()                                                      # create the Tk root window
    app = FlashConsole(root)                                            # build the entire application UI
    root.mainloop()                                                     # run the Tk event loop until the window closes


if __name__ == "__main__":                                             # only run when invoked directly, not when imported
    main()                                                              # start the Flash Console application
