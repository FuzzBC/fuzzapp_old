"""compiler.py - Arduino compilation and flashing operations

File: compiler.py
Description: Local copy of _rmk_Compiler/.res/compiler.py, used by this
             HTA's ledstools_console.py relay so it doesn't need a
             cross-folder import. Wraps arduino-cli (compile/upload) and
             a direct espota.py invocation (WiFi OTA flash) behind a
             small ArduinoCompiler class, streaming subprocess output
             back through a callback with heartbeat progress ticks so
             the relay's compile/flash job status never looks frozen
             during a silent compile/link/OTA stretch. Keep the two
             copies in lockstep by hand if either changes.
Author: FuzzBC
Date: 2026-08-27
"""

import glob                                                             # locates the installed ESP8266 core's python3.exe/espota.py
import re                                                                # filters/extracts progress percentages from subprocess output
import subprocess                                                       # runs arduino-cli and espota.py as child processes
import threading                                                        # background thread reading a subprocess's stdout
import os                                                                # path/env handling
import time                                                              # elapsed-time tracking, retry delays
import sys                                                               # platform check for the Windows-only console-hiding flags
from queue import Queue, Empty                                          # thread-safe line queue between the reader thread and the poll loop

# Windows-specific flags to hide console windows.
#
# CREATE_NO_WINDOW alone hides arduino-cli.exe's own window, but arduino-cli
# spawns its own subprocess to actually do the upload (avrdude for AVR boards,
# bossac for the UNO R4, espota.py for ESP8266 OTA) and that tool doesn't know
# to hide itself. When the parent process has NO console at all (which is what
# CREATE_NO_WINDOW gives it), Windows auto-allocates a brand-new *visible*
# console for any console-subsystem child that doesn't request otherwise -
# that's the flash-of-a-console-window on every Compile/Flash. Giving
# arduino-cli its own console (CREATE_NEW_CONSOLE) but keeping that console
# hidden (SW_HIDE) fixes it: children then attach to the existing hidden
# console instead of allocating a new visible one.
if sys.platform == 'win32':                                             # Windows-only console-hiding setup
    CREATE_FLAGS = subprocess.CREATE_NEW_CONSOLE                       # give the child its own (initially hidden) console
    STARTUPINFO = subprocess.STARTUPINFO                                # alias, kept for readability at call sites
    si = subprocess.STARTUPINFO()                                       # startup-info object controlling the new console's visibility
    si.dwFlags |= subprocess.STARTF_USESHOWWINDOW                      # tell Windows to honor wShowWindow below
    si.wShowWindow = subprocess.SW_HIDE                                 # hide that console immediately
else:                                                                    # non-Windows platforms
    CREATE_FLAGS = 0                                                    # no special creation flags needed
    si = None                                                           # no startup-info override needed


class ArduinoCompiler:                                                  # wraps arduino-cli/espota.py compile+flash operations
    def __init__(self, arduino_cli_path="arduino-cli"):
        """Initializes compiler state, timeouts, and the output queue.

        Args:
            arduino_cli_path (str): path or bare command name for arduino-cli.

        Returns:
            None.
        """
        self.arduino_cli_path = arduino_cli_path                       # command/path used to invoke arduino-cli
        self.current_process = None                                    # the currently-running subprocess.Popen, if any
        self.running = False                                           # true while an operation is in progress
        self.output_queue = Queue()                                    # every raw output line, for any consumer that wants the full log
        self.installed_cores = set()                                   # cache of "vendor:arch" core ids known to be installed
        self._cores_checked = False                                    # whether _check_installed_cores() has run yet this session
        self.start_time = None                                         # time.time() when the current operation started
        self.timeout_seconds = 300      # 5 minutes, per operation      # default per-operation timeout
        self.heartbeat_interval = 1.0   # seconds between progress ticks # how often to emit a "still alive" progress tick when quiet
        self.stall_notice_seconds = 8   # log a reassurance line after this much silence # (currently unused threshold, kept for future stall messaging)
        self.current_operation = None   # Track current operation for stop button logic # name of the in-progress operation, used by the UI's Stop button

    def _check_installed_cores(self):
        """Runs `arduino-cli core list` and populates installed_cores.

        Returns:
            None: populates self.installed_cores as a side effect; prints on failure instead of raising.
        """
        try:                                                            # core-list can fail (cli missing, timeout) - don't let that crash startup
            result = subprocess.run(                                    # run arduino-cli core list synchronously
                [self.arduino_cli_path, "core", "list"],
                capture_output=True,                                    # capture stdout/stderr instead of inheriting the console
                text=True, encoding='utf-8', errors='replace',         # decode as text, tolerating undecodable bytes
                timeout=10,                                             # short timeout - this should be near-instant
                creationflags=CREATE_FLAGS,                             # apply the Windows console-hiding flags
                startupinfo=si                                          # apply the Windows startup-info override
            )
            if result.returncode == 0:                                 # command succeeded
                for line in result.stdout.split('\n'):                 # walk each output line
                    if line.strip():                                    # skip blank lines
                        parts = line.split()                            # split on whitespace into columns
                        if len(parts) >= 2:                             # a real core row has at least ID and version columns
                            core_name = f"{parts[0]}:{parts[1]}"        # (this actually reconstructs vendor:arch from two whitespace-split tokens - see table format)
                            self.installed_cores.add(core_name)         # remember this core as installed
        except Exception as e:                                          # anything went wrong (missing cli, timeout, parse issue)
            print(f"Error checking installed cores: {e}")               # log it and continue with whatever cores we do know about

    def stop(self):
        """Terminates/kills the current running subprocess.

        Returns:
            bool: True if a running process was stopped, False if nothing was running.
        """
        if self.running and self.current_process:                     # only meaningful while something is actually running
            self.running = False                                       # flag the operation as no longer running (stops the poll loop too)
            try:                                                        # try a graceful terminate first
                self.current_process.terminate()                       # ask the process to exit
                self.current_process.wait(timeout=2)                   # give it a couple seconds to actually exit
            except:                                                     # terminate didn't work in time (or process object is in a bad state)
                try:                                                    # fall back to a hard kill
                    self.current_process.kill()                        # force-terminate the process
                except:                                                 # even the kill failed - nothing more we can do here
                    pass                                                # swallow and move on
            return True                                                 # report that we did stop something
        return False                                                   # nothing was running to stop

    def _ensure_core_installed(self, fqbn, callback=None):
        """Installs the board core for fqbn if it isn't already present.

        Args:
            fqbn (str): fully-qualified board name (vendor:arch:board...).
            callback (callable): optional fn(status, message) for progress/output.

        Returns:
            tuple[bool, str]: (True, message) on success, (False, message) on failure.
        """
        core = ':'.join(fqbn.split(':')[:2])                           # core id is just the vendor:arch prefix of the fqbn

        if not self._cores_checked:                                    # only refresh the installed-cores cache once per session
            self._check_installed_cores()                               # populate self.installed_cores
            self._cores_checked = True                                  # don't re-check on every subsequent compile/flash

        if callback:                                                    # report progress if a callback was given
            callback("output", f"Checking for core: {core}")            # tell the UI what we're checking

        if core in self.installed_cores:                                # already installed - nothing to do
            if callback:                                                 # report that too
                callback("output", f"Core {core} already installed")    # confirm to the UI
            return True, "Core already installed"                      # short-circuit success

        if callback:                                                    # about to actually install - tell the UI
            callback("output", f"Installing core: {core}...")           # progress message before the (potentially slow) install

        try:                                                            # the actual install can fail in many ways
            self.running = True                                        # mark an operation in progress
            self.current_operation = "core_install"                    # record which operation, for the Stop button/logging
            self.start_time = time.time()                               # start the operation's elapsed-time clock
            process = subprocess.Popen(                                 # launch `arduino-cli core install <core>`
                [self.arduino_cli_path, "core", "install", core],
                stdout=subprocess.PIPE,                                 # capture stdout for streaming
                stderr=subprocess.STDOUT,                                # merge stderr into the same stream
                text=True, encoding='utf-8', errors='replace',         # decode as text, tolerating undecodable bytes
                bufsize=1,                                               # line-buffered for timely streaming
                creationflags=CREATE_FLAGS,                             # apply the Windows console-hiding flags
                startupinfo=si                                          # apply the Windows startup-info override
            )

            return_code, timed_out = self._stream_process(process, callback, "Core install", quiet=False) # stream output until the install finishes/times out
            self.running = False                                       # operation no longer running
            self.current_operation = None                              # clear the operation label

            if timed_out:                                               # the install exceeded its timeout
                return False, "Core install timed out"                 # report the timeout as a failure

            if return_code == 0:                                       # install succeeded
                self.installed_cores.add(core)                         # remember it for next time, skipping a re-check
                if callback:                                            # report success
                    callback("output", f"Core {core} installed successfully") # confirm to the UI
                return True, "Core installed"                          # report success to the caller
            else:                                                       # install failed
                if callback:                                            # report the failure
                    callback("error", "Failed to install core")        # tell the UI
                return False, "Core installation failed"               # report failure to the caller
        except Exception as e:                                          # anything unexpected blew up the install attempt
            self.running = False                                       # clear the running flag regardless
            if callback:                                                 # surface the exception to the UI
                callback("error", f"Error installing core: {str(e)}")   # include the exception text
            return False, f"Error: {str(e)}"                           # report failure with the exception text

    def compile(self, sketch_path, fqbn="arduino:avr:uno", callback=None):
        """Runs arduino-cli compile with export-binaries for the given sketch.

        Args:
            sketch_path (str): path to the .ino sketch (or its containing directory).
            fqbn (str): fully-qualified board name to compile for.
            callback (callable): optional fn(status, message) for progress/output.

        Returns:
            tuple[bool, str]: (True, message) on success, (False, message) on failure.
        """
        if not os.path.exists(sketch_path):                            # sanity-check the sketch actually exists first
            error = f"Sketch not found: {sketch_path}"                 # build the error text
            if callback:                                                 # report it
                callback("error", error)                                # tell the UI
            return False, error                                        # short-circuit failure

        core_installed, core_msg = self._ensure_core_installed(fqbn, callback) # make sure the target board's core is present first
        if not core_installed:                                          # core install failed
            return False, core_msg                                     # propagate that failure, no point attempting to compile

 # Use --verbose to get progress info, but filter output. Increase timeout for compilation/linking
        original_timeout = self.timeout_seconds                        # remember the default timeout to restore afterward
        self.timeout_seconds = 180  # 3 minutes for compilation        # compilation gets a longer budget than the default
        self.current_operation = "compile"                              # record which operation, for the Stop button/logging
        try:                                                            # ensure the timeout is restored even if compile() raises
            # --export-binaries puts the built .bin at a predictable
            # <sketchDir>/build/<fqbn-with-dots>/<sketchName>.ino.bin path (see
            # _compute_binary_path) instead of arduino-cli's internal temp
            # build-cache directory, which flash_ota needs to find the file to
            # upload directly via espota.py.
            cmd = [self.arduino_cli_path, "compile", "--fqbn", fqbn, "--export-binaries", "--verbose", sketch_path] # the arduino-cli compile command line
            # _rmk_ variant of the frozen compiler.py's own comment: both
            # sketches read WiFi/OTA credentials AND the generated protocol
            # codec (protocol_opcodes.h) from the shared, gitignored/generated
            # _rmk_Shared sibling folder via #include <WiFiCredentials.h> /
            # <protocol_opcodes.h> - a quoted relative include does NOT
            # reliably resolve under arduino-cli (confirmed on the frozen
            # side: "No such file or directory" even though the file exists
            # on disk), so it's added as an ad-hoc library search path here
            # instead. One folder covers both needs now (unlike the frozen
            # project's separate _Shared), since _rmk_Shared already existed
            # for the protocol codec and WiFiCredentials.h was consolidated
            # into it during the _rmk_~FuZz_APPv8.0 project split - see that
            # move's own notes in _rmk_docs/00_PLAN.md. Flat directory of
            # headers only (no library.properties/src/) is a valid
            # legacy-layout library.
            shared_dir = os.path.normpath(os.path.join(os.path.dirname(sketch_path), '..', '_rmk_Shared')) # resolve the sibling _rmk_Shared folder's path
            if os.path.isdir(shared_dir):                                # only add it if it actually exists
                cmd += ["--library", shared_dir]                        # register it as an ad-hoc library search path
            return self._run_command(cmd, "Compilation", callback, quiet=True) # run the compile, streaming filtered output
        finally:                                                        # always restore state, success or failure
            self.timeout_seconds = original_timeout                    # restore the default per-operation timeout
            self.current_operation = None                              # clear the operation label

    def flash(self, sketch_path, port, fqbn="arduino:avr:uno", callback=None):
        """Runs arduino-cli upload over a serial port for the given sketch.

        Args:
            sketch_path (str): path to the .ino sketch (or its containing directory).
            port (str): serial port to upload over (e.g. "COM5").
            fqbn (str): fully-qualified board name to upload for.
            callback (callable): optional fn(status, message) for progress/output.

        Returns:
            tuple[bool, str]: (True, message) on success, (False, message) on failure.
        """
        # Use --verbose for flash to get progress information, but filter output
        self.current_operation = "flash"                                # record which operation, for the Stop button/logging
        cmd = [self.arduino_cli_path, "upload", "-p", port, "--fqbn", fqbn, "--verbose", sketch_path] # the arduino-cli upload command line
        return self._run_command(cmd, "Flash", callback, quiet=True)   # run the upload, streaming filtered output

    # Uploading via "arduino-cli upload --port <ip>" routes through arduino-
    # cli's own mDNS-based board/port discovery, redone from scratch on every
    # single invocation. Empirically, on this network, that live discovery
    # only succeeds roughly 1 out of every 2-3 attempts - even back-to-back,
    # even with a longer --discovery-timeout. It also only gives a "." per
    # 1460-byte chunk sent (no real percentage) since arduino-cli never passes
    # espota.py's own -r/--progress flag, and there's no supported way to make
    # it do so (--upload-property overrides of the recipe string were tested
    # and silently ignored).
    #
    # Both problems disappear by calling espota.py ourselves, directly, the
    # same way arduino-cli's platform.txt recipe would - see
    # tools.esptool.upload.network_pattern in
    # esp8266/hardware/esp8266/<ver>/platform.txt. No discovery needed (we
    # already have the IP), and -r gives real "\rUploading: [====] NN%" lines.
    _OTA_MAX_ATTEMPTS = 3                                                # how many espota.py attempts before giving up on a transient failure
    _OTA_RETRY_DELAY_S = 1.5                                            # pause between retry attempts, seconds

    def _find_esp8266_espota_tools(self):
        """Locate python3.exe and espota.py for the installed ESP8266 core.
        Resolved dynamically (glob under the Arduino data dir) rather than
        hardcoded, since the exact core/tool version varies by machine and
        changes on every ESP8266 core update.

        Returns:
            tuple[str|None, str|None]: (python3_path, espota_path), or (None, None) if either is missing.
        """
        data_dir = os.path.join(os.environ.get('LOCALAPPDATA', ''), 'Arduino15') # Arduino's per-user data directory on Windows
        espota_matches = sorted(glob.glob(os.path.join(                # find every installed ESP8266 core version's espota.py
            data_dir, 'packages', 'esp8266', 'hardware', 'esp8266', '*', 'tools', 'espota.py')))
        python3_matches = sorted(glob.glob(os.path.join(               # find every installed ESP8266 tool-chain's python3.exe
            data_dir, 'packages', 'esp8266', 'tools', 'python3', '*', 'python3.exe')))
        if not espota_matches or not python3_matches:                  # neither tool was found at all
            return None, None                                          # report both missing
        return python3_matches[-1], espota_matches[-1]  # newest version if more than one installed # sorted() puts the highest version last

    @staticmethod
    def _compute_binary_path(sketch_path, fqbn):
        """Matches the layout arduino-cli's --export-binaries produces:
        <sketchDir>/build/<fqbn-with-dots>/<sketchBaseName>.ino.bin

        Args:
            sketch_path (str): path to the .ino sketch that was compiled.
            fqbn (str): fully-qualified board name used for the compile.

        Returns:
            str: the expected path to the exported .bin file.
        """
        sketch_dir = os.path.dirname(os.path.abspath(sketch_path))     # absolute directory containing the sketch
        sketch_name = os.path.splitext(os.path.basename(sketch_path))[0] # sketch base name, without its .ino extension
        fqbn_dir = fqbn.replace(':', '.')                               # arduino-cli replaces ':' with '.' for the build subfolder name
        return os.path.join(sketch_dir, 'build', fqbn_dir, f'{sketch_name}.ino.bin') # assemble the predictable export path

    def flash_ota(self, sketch_path, ip_address, port=8266, fqbn="esp8266:esp8266:nodemcuv2", callback=None, ota_password=None):
        """Flash an Arduino sketch via WiFi OTA by invoking espota.py directly
        (bypasses arduino-cli's flaky network-port discovery entirely) with
        real percentage progress. Requires compile() to have run first with
        --export-binaries so the .bin exists at the predictable path.

        Args:
            sketch_path (str): path to the .ino sketch that was compiled.
            ip_address (str): target device's IP address.
            port (int): OTA UDP port the device is listening on.
            fqbn (str): fully-qualified board name the sketch was compiled for.
            callback (callable): optional fn(status, message) for progress/output.
            ota_password (str|None): OTA password, if the device requires one.

        Returns:
            tuple[bool, str]: (True, message) on success, (False, message) on failure after all retries.
        """
        bin_path = self._compute_binary_path(sketch_path, fqbn)        # resolve where the exported .bin should be
        if not os.path.exists(bin_path):                                # the expected binary isn't there
            error = f"Compiled binary not found: {bin_path} (compile first)" # explain why, with the expected path
            if callback:                                                 # report it
                callback("error", error)                                # tell the UI
            return False, error                                        # short-circuit failure

        python3_path, espota_path = self._find_esp8266_espota_tools()  # locate the ESP8266 core's own python3/espota.py
        if not python3_path:                                            # tools not found
            error = "Could not locate espota.py / python3 for the ESP8266 core" # explain the failure
            if callback:                                                 # report it
                callback("error", error)                                # tell the UI
            return False, error                                        # short-circuit failure

        for attempt in range(1, self._OTA_MAX_ATTEMPTS + 1):           # try up to _OTA_MAX_ATTEMPTS times
            ok, msg, transient = self._flash_ota_attempt(               # run one attempt
                python3_path, espota_path, ip_address, port, ota_password, bin_path, callback, attempt)
            if ok or not transient or attempt == self._OTA_MAX_ATTEMPTS: # succeeded, a non-retryable failure, or out of attempts
                return ok, msg                                          # report this attempt's result as final
            if callback:                                                 # a transient failure, and attempts remain - tell the UI we're retrying
                callback("output", f"No response from the device this pass "
                                    f"(attempt {attempt}/{self._OTA_MAX_ATTEMPTS}) - retrying...")
            time.sleep(self._OTA_RETRY_DELAY_S)                        # brief pause before the next attempt
        return False, "WiFi OTA failed"                                 # exhausted all attempts (defensive - the loop above should always return first)

    def _flash_ota_attempt(self, python3_path, espota_path, ip_address, port, ota_password, bin_path, callback, attempt):
        """One direct espota.py upload attempt. Returns (ok, message, was_transient_network_hiccup).

        Args:
            python3_path (str): path to the ESP8266 core's bundled python3.exe.
            espota_path (str): path to the ESP8266 core's espota.py script.
            ip_address (str): target device's IP address.
            port (int): OTA UDP port the device is listening on.
            ota_password (str|None): OTA password, if the device requires one.
            bin_path (str): path to the compiled .bin to upload.
            callback (callable): optional fn(status, message) for progress/output.
            attempt (int): 1-based attempt number, used in progress messages.

        Returns:
            tuple[bool, str, bool]: (success, message, was_transient) - was_transient
                marks a "no response" failure as worth retrying.
        """
        try:                                                            # this single attempt can fail in many ways
            self.running = True                                        # mark an operation in progress
            self.current_operation = "flash_ota"                       # record which operation, for the Stop button/logging
            self.start_time = time.time()                               # start this attempt's elapsed-time clock
            if callback:                                                 # announce the attempt starting
                suffix = f" (attempt {attempt}/{self._OTA_MAX_ATTEMPTS})" if attempt > 1 else "" # only mention attempt number after the first try
                callback("start", f"WiFi OTA to {ip_address}:{port}...{suffix}") # tell the UI

            cmd = [python3_path, "-I", espota_path, "-i", ip_address, "-p", str(port), # the espota.py command line
                   "-a", ota_password or "", "-r", "-f", bin_path]     # -a password (or empty), -r real progress, -f the binary to send

            self.current_process = subprocess.Popen(                    # launch espota.py
                cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding='utf-8', errors='replace', bufsize=1,
                creationflags=CREATE_FLAGS,                              # apply the Windows console-hiding flags
                startupinfo=si                                          # apply the Windows startup-info override
            )

            captured_lines = []                                        # every output line, for post-hoc failure-marker scanning
            def _capturing_callback(status, message):
                """Wraps the caller's callback, capturing output lines and
                routing espota.py's own progress-percentage lines to a
                progress-only channel instead of the scrolling log.

                Args:
                    status (str): the underlying status ("output"/"progress"/"error"/...).
                    message (str): the line/message text.

                Returns:
                    None: forwards to the outer callback as a side effect.
                """
                if status == "output":                                  # only inspect real output lines
                    captured_lines.append(message)                     # record it for the failure-marker scan below
                    # espota.py -r prints "\rUploading: [====    ] 45% " -
                    # each \r-flushed update arrives as its own line here
                    # (universal newlines treats lone \r as a line break too).
                    # Route the number to the progress bar, not the log - the
                    # log doesn't need dozens of these lines scrolling past.
                    match = re.search(r'(\d+)%', message)               # look for a percentage in this line
                    if match and callback:                               # found one, and a callback exists
                        callback("progress_only", message)              # route it to the progress-only channel
                        return                                          # don't also log it as a normal output line
                if callback:                                             # every other status/message passes straight through
                    callback(status, message)                            # forward unchanged

            return_code, timed_out = self._stream_process(self.current_process, _capturing_callback, "WiFi OTA", quiet=False) # stream espota.py's output
            self.running = False                                       # operation no longer running
            self.current_operation = None                              # clear the operation label

            if timed_out:                                               # espota.py exceeded its timeout
                return False, "OTA timed out", False                    # not transient - a genuine timeout, don't auto-retry via this path

            combined_output = "\n".join(captured_lines).lower()        # every captured line, joined and lowercased for keyword scanning
            transient = any(m in combined_output for m in ("no answer", "no response from device")) # device just didn't answer - worth retrying
            failure_markers = ("fail", "error uploading", "bad answer") # substrings indicating a real (non-transient) failure
            ota_failure = next((m for m in failure_markers if m in combined_output), None) # the first matching failure marker, if any

            if return_code == 0 and not ota_failure:                    # process exited cleanly and no failure marker was seen
                if callback:                                             # report success
                    callback("success", "WiFi OTA completed successfully") # tell the UI
                return True, "WiFi OTA successful", False               # report success, not transient (nothing to retry)
            else:                                                       # something went wrong
                if transient:                                           # device didn't respond - worth another attempt
                    return False, "No response from device", True      # signal the caller this is retryable
                if callback:                                             # a real failure - report it with as much detail as we have
                    reason = f" ({ota_failure})" if ota_failure else f" with code {return_code}" # prefer the specific marker, fall back to the exit code
                    callback("error", f"WiFi OTA failed{reason}")       # tell the UI
                return False, "WiFi OTA failed", False                  # report failure, not transient (don't blindly retry a real error)

        except Exception as e:                                          # anything unexpected blew up this attempt
            self.running = False                                       # clear the running flag regardless
            self.current_operation = None                              # clear the operation label
            error = f"Error: {str(e)}"                                 # build the error text
            if callback:                                                 # surface the exception to the UI
                callback("error", error)                                # tell the UI
            return False, error, False                                 # report failure, not transient (unexpected exceptions aren't auto-retried)

    def _stream_process(self, process, callback, operation_name, quiet=False):
        """Read a subprocess's combined stdout on a background thread and
        report it through callback, emitting a heartbeat "progress" tick
        every heartbeat_interval seconds even when the tool prints nothing -
        so the UI never looks frozen during silent stretches (core install,
        linking, OTA transfer, ...).

        Params:
            process:        started subprocess.Popen with stdout=PIPE, text mode
            callback:       fn(status, message) -> None; status one of
                             "output" | "progress" | "error"
            operation_name: label used in progress/timeout messages
            quiet:          if True, filter output to show only errors and key info

        Returns: (return_code, timed_out)
        """
        line_queue = Queue()                                            # thread-safe handoff of output lines from the reader thread

        def reader():
            """Background-thread body: reads process.stdout line by line
            and forwards each line to line_queue, finishing with a None
            sentinel once the pipe closes.

            Returns:
                None: pushes lines (and a final None) onto line_queue as a side effect.
            """
            # Any exception here (e.g. a decode error) must still reach the
            # sentinel below - otherwise the main loop never learns the process
            # finished and just spins on heartbeat ticks until the operation
            # timeout fires, reporting a false "timed out" for a build that
            # actually succeeded seconds in.
            try:                                                        # guard against a decode/read error stalling the sentinel forever
                for line in iter(process.stdout.readline, ''):         # read lines until EOF (readline returns '' at EOF)
                    line_queue.put(line)                                 # hand each line to the main loop
            except Exception as e:                                      # something went wrong reading the pipe
                line_queue.put(f"[reader error: {e}]")                  # surface the error as a synthetic output line
            line_queue.put(None)  # sentinel: stdout pipe closed        # always signal completion, success or failure

        threading.Thread(target=reader, daemon=True).start()           # start the reader thread; daemon so it never blocks process exit

        last_output = time.time()                                      # timestamp of the last real output line seen
        last_stall_notice = 0                                          # (tracked but not currently used to gate a stall message)
        while self.running:                                             # poll until stopped, finished, or timed out
            elapsed = time.time() - self.start_time                    # seconds since this operation started
            remaining = max(0, self.timeout_seconds - int(elapsed))    # seconds left before the operation times out

            if remaining <= 0:                                          # operation has exceeded its timeout budget
                process.terminate()                                    # kill the stalled subprocess
                if callback:                                             # report the timeout
                    callback("error", f"{operation_name} timed out after {self.timeout_seconds}s") # tell the UI
                return None, True                                       # report timeout to the caller

            try:                                                        # wait for the next line, but not forever
                line = line_queue.get(timeout=self.heartbeat_interval) # block up to one heartbeat interval for a line
            except Empty:                                               # nothing arrived within this heartbeat window
                # Nothing printed since the last tick - still alive, just quiet.
                silence = time.time() - last_output                    # how long it's been quiet (computed but only used implicitly below)
                if callback:                                             # emit a heartbeat so the UI doesn't look frozen
                    # Only send progress updates, no "still working" messages
                    callback("progress", f"{operation_name}: {int(elapsed)}s elapsed, {remaining}s left") # progress-only tick
                continue                                                 # go back and wait for the next line/timeout check

            if line is None:                                            # reader thread's sentinel - stdout pipe closed
                break  # process finished producing output               # stop reading, fall through to process.wait() below

            last_output = time.time()                                  # record that we just got real output
            last_stall_notice = 0                                      # reset the (currently-unused) stall-notice tracker
            text = line.strip()                                        # trim the line's trailing newline/whitespace
            self.output_queue.put(text)                                # always record the raw line for any full-log consumer
            # arduino-cli's --verbose echoes the exact subprocess command it's
            # about to run (gcc/linker during compile, espota.py during OTA) -
            # a single quoted-path-plus-flags wall of text that's rarely useful
            # and looks alarming/like a hang. Drop it regardless of quiet mode
            # (still recorded in output_queue above for anyone who needs it).
            is_command_echo = text.startswith('"') and any(            # detect a quoted-command echo line
                marker in text for marker in ('.exe"', 'python3"', '.py"'))
            if text and callback and not is_command_echo:              # only forward non-empty, non-echo lines through the callback
                # In quiet mode, only show errors and memory usage summary
                if quiet:                                                # quiet mode filters aggressively
                    # Show lines containing error/warning/failed as whole words -
                    # a plain substring match also fired on paths like
                    # ".../tools/warnings/none-cflags", leaking the full raw
                    # compiler/linker command line (very noisy, looks "stuck").
                    if re.search(r'\b(error|warning|failed)\b', text, re.IGNORECASE): # whole-word match to avoid false positives from path substrings
                        callback("output", text)                        # surface error/warning/failure lines
                    # Show only the one-line memory usage summaries (they all
                    # start with ". "), not the box-drawing breakdown table
                    # underneath each one (e.g. "..IROM  306924  code in
                    # flash") - that detail row also contains "code in flash"
                    # as a substring, so a plain keyword match let it leak too.
                    if text.startswith('.') and any(                    # only consider lines that look like a summary row
                        keyword in text.lower() for keyword in
                        ['sketch uses', 'global variables', 'instruction ram', 'code in flash', 'variables and constants']
                    ):
                        callback("output", text)                        # surface the memory-usage summary line
                    # Extract progress percentages without showing verbose output
                    if '%' in text:                                     # this line carries a percentage
                        # Still pass through for progress bar extraction, but mark as progress-only
                        callback("progress_only", text)                 # route it to the progress-only channel
                else:                                                   # not quiet - show everything
                    callback("output", text)                            # forward the raw line unfiltered

        if not self.running:                                            # stop() was called while we were reading
            process.terminate()                                        # make sure the subprocess actually stops
            return None, False                                          # report neither a return code nor a timeout - just "stopped"

        process.wait()                                                  # reap the process now that its stdout has closed
        return process.returncode, False                               # report the real exit code, no timeout

    def _run_command(self, cmd, operation_name, callback=None, quiet=False):
        """Spawns a subprocess, streams its output, and reports the result.

        Args:
            cmd (list[str]): the command and arguments to run.
            operation_name (str): label used in progress/success/error messages.
            callback (callable): optional fn(status, message) for progress/output.
            quiet (bool): if True, filters streamed output to errors/key info only.

        Returns:
            tuple[bool, str]: (True, message) on success, (False, message) on failure/timeout.
        """
        try:                                                            # the subprocess can fail to launch or crash mid-run
            self.running = True                                        # mark an operation in progress
            self.start_time = time.time()                               # start this operation's elapsed-time clock
            if callback:                                                 # announce the operation starting
                callback("start", f"{operation_name} started...")       # tell the UI
                if not quiet:                                           # in verbose mode, also echo the exact command line
                    callback("output", f"Running: {' '.join(cmd)}")     # show the full command for debugging

            self.current_process = subprocess.Popen(                    # launch the command
                cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding='utf-8', errors='replace', bufsize=1,
                creationflags=CREATE_FLAGS,                              # apply the Windows console-hiding flags
                startupinfo=si                                          # apply the Windows startup-info override
            )

            return_code, timed_out = self._stream_process(self.current_process, callback, operation_name, quiet) # stream its output until it finishes/times out
            self.running = False                                       # operation no longer running
            self.current_operation = None                              # clear the operation label

            if timed_out:                                               # the command exceeded its timeout
                return False, "Operation timed out"                     # report the timeout as a failure

            if return_code == 0:                                       # command exited cleanly
                if callback:                                             # report success
                    callback("success", f"{operation_name} completed successfully") # tell the UI
                return True, f"{operation_name} successful"            # report success to the caller
            else:                                                       # command exited with a non-zero code
                if callback:                                             # report the failure
                    callback("error", f"{operation_name} failed with code {return_code}") # tell the UI, including the exit code
                return False, f"{operation_name} failed"               # report failure to the caller

        except FileNotFoundError:                                       # the command itself couldn't be found (arduino-cli not on PATH)
            self.running = False                                       # clear the running flag
            error = "arduino-cli not found. Please install and add to PATH." # specific, actionable error message
            if callback:                                                 # surface it to the UI
                callback("error", error)                                # tell the UI
            return False, error                                        # report failure with the specific message
        except Exception as e:                                          # any other unexpected failure
            self.running = False                                       # clear the running flag
            error = f"Error: {str(e)}"                                 # build the error text
            if callback:                                                 # surface the exception to the UI
                callback("error", error)                                # tell the UI
            return False, error                                        # report failure with the exception text

    def check_arduino_cli(self):
        """Runs `arduino-cli version` to verify the tool is available.

        Returns:
            tuple[bool, str]: (True, version_output) if arduino-cli responded, (False, error_text) otherwise.
        """
        try:                                                            # the check itself can fail (missing binary, timeout)
            result = subprocess.run(                                    # run arduino-cli version synchronously
                [self.arduino_cli_path, "version"],
                capture_output=True,                                    # capture stdout/stderr instead of inheriting the console
                text=True, encoding='utf-8', errors='replace',         # decode as text, tolerating undecodable bytes
                timeout=5,                                               # short timeout - this should be near-instant
                creationflags=CREATE_FLAGS,                             # apply the Windows console-hiding flags
                startupinfo=si                                          # apply the Windows startup-info override
            )
            return result.returncode == 0, result.stdout                # success iff exit code 0, and hand back the version text either way
        except Exception as e:                                          # arduino-cli missing, timed out, or otherwise failed to run
            return False, str(e)                                       # report the failure with the exception text
