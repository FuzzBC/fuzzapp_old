/* net.js - real UDP/TCP sends for LEDsTools.hta.
 *
 * mshta.exe hosts JScript inside Trident/MSHTML - there is no socket API
 * available to script at all (no WebSocket, no raw UDP/TCP, nothing). Every
 * send goes through the HTTP relay: `python ledstools_console.py --serve`
 * owns one already-open UDP socket (and a persistent Telnet link) to the
 * device, and mshta talks to it with a plain HTTP request to localhost
 * (Msxml2.XMLHTTP/XMLHttpRequest) - no window flash, no process spawn per
 * command. probeRelay() checks once at startup whether the relay is up and
 * auto-launches it (tryLaunchRelay()) if not; every actual send still talks
 * to the relay directly rather than trusting that cached state, since a
 * refused connection to 127.0.0.1 fails near-instantly and the relay may
 * finish starting moments later. If the relay genuinely isn't reachable,
 * the send reports a clear ERROR rather than silently doing nothing.
 * shutdownRelay() reverses the auto-launch on the way out (window's
 * beforeunload -> POST /shutdown), so the relay doesn't outlive the HTA.
 *
 * The relay's HTTP response body is a small, deliberately hex-encoded
 * envelope instead of JSON:
 *   OK\r\n<replyCount>\r\n<hex bytes of reply 1>\r\n<hex bytes of reply 2>\r\n...
 *   TIMEOUT\r\n<message>
 *   ERROR\r\n<message>
 * Hex-encoding every reply (rather than raw text, or joining replies with a
 * delimiter character) means the body only ever holds plain ASCII,
 * regardless of what's actually in the reply - which matters because the
 * LED colour-sync 'LK' reply is a raw BINARY packet (arbitrary byte
 * values, not text), and any text-based encoding/delimiter risks
 * corrupting or mis-splitting it. Not JSON: the classic JScript engine
 * behind cscript.exe/mshta.exe (jscript.dll, not a modern V8/Chakra-class
 * engine) has no native JSON object at all, confirmed live: JSON.parse/
 * JSON.stringify throw "'JSON' is undefined" rather than just being slow
 * or quirky.
 *
 * File: net.js
 * Description: HTA-side transport layer - every command actually reaches
 *              the wire through the local ledstools_console.py HTTP
 *              relay (mshta/JScript has no socket API of its own). Also
 *              owns the relay's own lifecycle (probe/auto-launch/
 *              shutdown), compiler/monitor job control, %TEMP%-file
 *              polling for the two things a timer-driven XHR can't
 *              reliably do here, and small file-I/O helpers for the
 *              activity log.
 * Author: FuzzBC
 * Date: 2026-08-27
 */

var Net = (function () {                                                // IIFE module exposing the transport API on window.Net
  'use strict';

  var shell = new ActiveXObject('WScript.Shell');                      // for ExpandEnvironmentStrings/Run (process launch, env vars)
  var fso = new ActiveXObject('Scripting.FileSystemObject');           // for file/folder I/O (no such API in plain JScript)

  // Client-side half of a debug trail for diagnosing exactly this class of
  // "something's stuck and nobody can tell why" bug without needing screen
  // access to reproduce it live - ledstools_console.py writes the server
  // side to its own DEBUG_LOG_PATH (same %TEMP% folder, "ledstools_debug.
  // log"), so between the two, what the HTA did and what the relay did can
  // both be read back after the fact from plain text files. Append-only,
  // one line per call, wrapped in try/catch - this must never itself be a
  // new way for something to hang or throw.
  /**
   * Appends a timestamped line to the client debug log file.
   * @param {string} msg - the message to log.
   * @returns {void}
   */
  function debugLog(msg) {
    try {                                                                // this must never itself be the thing that breaks
      var path = shell.ExpandEnvironmentStrings('%TEMP%') + '\\ledstools_client_debug.log'; // fixed log path under the user's temp folder
      var stream = fso.OpenTextFile(path, 8, true, 0); // 8 = ForAppending, create if missing, ASCII # open (or create) the log for appending
      var d = new Date();                                                // current time for the timestamp prefix
      var hh = d.getHours(), mm = d.getMinutes(), ss = d.getSeconds(), ms = d.getMilliseconds(); // extract each time component
      var ts = (hh < 10 ? '0' : '') + hh + ':' + (mm < 10 ? '0' : '') + mm + ':' + (ss < 10 ? '0' : '') + ss + // zero-pad hours/minutes/seconds
        '.' + (ms < 100 ? (ms < 10 ? '00' : '0') : '') + ms;            // zero-pad milliseconds to 3 digits
      stream.WriteLine(ts + ' ' + msg);                                // write the timestamped line
      stream.Close();                                                    // release the file handle
    } catch (e) { /* must never be the thing that breaks - best effort only */ } // swallow any failure - logging is best-effort only
  }

  // This .hta's own folder, so script paths work no matter what the
  // process's current directory happens to be (double-click, shortcut,
  // "Run as administrator", ...). Computed up front, before probeRelay()/
  // tryLaunchRelay() run below - they need RES_DIR immediately, not after
  // the rest of this IIFE has finished executing.
  /**
   * Derives the HTA's own folder from location.href.
   * @returns {string} the HTA's containing directory as a Windows-style path.
   */
  function computeBaseDir() {
    var p = location.href;                                              // the HTA's own file:// URL
    p = p.replace(/^file:\/\/\//, '');                                 // strip the file:// scheme prefix
    try { p = decodeURIComponent(p); } catch (e) { /* leave as-is */ } // undo URL-encoding (e.g. spaces as %20), tolerating a malformed sequence
    p = p.replace(/\//g, '\\');                                        // normalise to Windows-style backslashes
    var i = p.lastIndexOf('\\');                                        // find the last path separator
    return i === -1 ? p : p.substring(0, i);                           // return everything before the filename (or the whole string if no separator)
  }
  var BASE_DIR = computeBaseDir();                                      // this HTA's own directory
  var RES_DIR = BASE_DIR + '\\.res';                                    // the .res subfolder holding every script/resource

  /**
   * Quotes a string for Win32 command-line use.
   * @param {string} s - the value to quote (typically a file path).
   * @returns {string} the value wrapped in double quotes, with embedded quotes escaped.
   */
  function q(s) {
    // Win32/CreateProcess argument quoting (what WshShell.Run's command
    // line expects) - wrap in quotes, escape any embedded quote as \" .
    // Only ever used on file paths here (the relay script, a saved log),
    // which shouldn't legitimately contain a quote, but this covers the
    // (unlikely) case a folder got renamed to something containing one.
    return '"' + String(s).replace(/"/g, '\\"') + '"';                 // wrap in quotes, escaping any embedded quote
  }

  // ---------------------------------------------------------- HTTP relay
  // ledstools_console.py --serve runs a tiny local HTTP server that owns one
  // already-open, persistent UDP socket (and a persistent Telnet link) to
  // the device. mshta/JScript can't open a raw socket itself, but it CAN do
  // a plain HTTP request to localhost (no console-window flash, no process
  // spawn) - this is the only way a send reaches the wire. Callers
  // (protocol.js, ui.js) just get back a {status, replies} result either
  // way, whether the relay answered or the call failed outright.
  var RELAY_HOST = '127.0.0.1';                                         // the relay always runs on this machine
  var RELAY_PORT = 8765;                                                // fixed local port the relay listens on
  var RELAY_BASE = 'http://' + RELAY_HOST + ':' + RELAY_PORT;          // base URL for every relay HTTP call
  // 'unknown' until the startup probe resolves (or times out) - treated the
  // same as 'unavailable' so nothing blocks waiting on it.
  var relayState = 'unknown';                                           // 'unknown' | 'available' | 'unavailable'

  /**
   * Creates an XMLHTTP object (ActiveX or native), whichever is available.
   * @returns {Object|null} a usable XHR-like object, or null if neither constructor is available.
   */
  function newXhr() {
    try { return new ActiveXObject('Msxml2.XMLHTTP.6.0'); } catch (e) { /* try next */ } // preferred: modern MSXML XHR implementation
    try { return new XMLHttpRequest(); } catch (e2) { return null; }   // fallback: native XHR, or give up entirely
  }

  // Set once the auto-launch has been attempted this session, so a still-
  // starting relay (or one that genuinely isn't installed) doesn't get a
  // fresh `python ... --serve` spawned on every single failed probe/send.
  var relayLaunchAttempted = false;                                     // guards tryLaunchRelay() to at most one attempt per session

  // Every relay call is SYNCHRONOUS (xhr.open(..., false)), not async with
  // onreadystatechange - an earlier async version left commands silently
  // failing with no visible error, and it's still unconfirmed whether
  // Msxml2.XMLHTTP's async completion event even
  // fires reliably inside mshta's specific hosting of Trident (proven
  // working under cscript, but cscript has no message pump, so that only
  // validated the synchronous path). A blocking call here is a real
  // trade-off - it freezes the HTA's UI thread for the call's duration -
  // but every target is 127.0.0.1: a refused connection (relay not
  // running) fails near-instantly rather than hanging on a slow network
  // timeout, and a live relay answers in low tens of ms (which the
  // "Command" UI already waits on today regardless).
  /**
   * Checks relay health, triggers auto-launch if down.
   * @returns {void}: sets the module-level relayState as a side effect.
   */
  function probeRelay() {
    var xhr = newXhr();                                                 // acquire a usable XHR object
    if (!xhr) { relayState = 'unavailable'; return; }                  // no XHR implementation available at all - give up
    try {                                                                // the request itself can throw (connection refused, etc.)
      xhr.open('GET', RELAY_BASE + '/health', false);                  // synchronous health-check request
      xhr.send();                                                        // fire it
      relayState = (xhr.status === 200) ? 'available' : 'unavailable'; // 200 means the relay answered and is healthy
    } catch (e) {
      relayState = 'unavailable';                                       // the request itself failed (relay not listening)
    }
    if (relayState === 'unavailable') tryLaunchRelay();                // not running - attempt to start it
  }

  // Bare "python.exe" resolves through Windows' App Execution Alias stub
  // (PythonSoftwareFoundation.PythonManager) - confirmed live to be
  // inconsistent: some launches land on the real interpreter, others spawn
  // a process that never binds any socket at all and just sits there doing
  // nothing (same root-cause class as arduino-cli's own bare-command
  // problem - see ledstools_console.py's _default_arduino_cli_path()).
  // Prefer a direct, fully-qualified path to the real install under
  // %LOCALAPPDATA%\Python\pythoncore-*\python.exe (the python.org
  // installer's own layout; version-globbed via FileSystemObject's
  // SubFolders rather than hardcoded so a Python upgrade doesn't silently
  // break this), falling back to the bare command only if that layout
  // isn't found - matches degrading gracefully to a clear ERROR per send
  // if python genuinely isn't installed at all.
  /**
   * Locates the real python.exe under LOCALAPPDATA.
   * @returns {string} a fully-qualified path to python.exe if found, otherwise the bare command name as a fallback.
   */
  function findPythonExe() {
    try {                                                                // any step here can fail on an unusual install layout
      var pyRoot = shell.ExpandEnvironmentStrings('%LOCALAPPDATA%') + '\\Python'; // the python.org installer's install root
      if (fso.FolderExists(pyRoot)) {                                   // that layout actually exists on this machine
        var folders = new Enumerator(fso.GetFolder(pyRoot).SubFolders); // every version folder under it
        for (; !folders.atEnd(); folders.moveNext()) {                 // walk each version folder
          var f = folders.item();                                       // this folder's File/Folder object
          if (/^pythoncore-/i.test(f.Name)) {                          // matches the "pythoncore-<version>" naming pattern
            var exe = f.Path + '\\python.exe';                         // expected interpreter path inside it
            if (fso.FileExists(exe)) return exe;                       // found a real interpreter - use it
          }
        }
      }
    } catch (e) { /* fall through to the bare command below */ }        // any failure just falls through to the generic fallback
    return 'python.exe';                                                // last resort: hope the bare command resolves correctly
  }

  // The relay (ledstools_console.py --serve) is a separate process nobody
  // starts automatically. Auto-launching it here, hidden (WshShell.Run,
  // windowStyle 0 - no console flash), means it's available by default with
  // no separate manual step, while still degrading gracefully (a clear
  // ERROR per send, see sendUdp/sendTcp) if python isn't on PATH or the
  // script has been moved/deleted.
  /**
   * Hidden-launches the relay process once per session.
   * @returns {void}
   */
  function tryLaunchRelay() {
    if (relayLaunchAttempted) return;                                  // already tried this session - don't spawn another
    relayLaunchAttempted = true;                                        // mark the attempt as made, regardless of outcome
    var script = RES_DIR + '\\ledstools_console.py';                  // the relay server script's path
    if (!fso.FileExists(script)) return;                               // script missing/moved - nothing to launch
    try {                                                                // launching can fail (python not found, permissions)
      shell.Run(q(findPythonExe()) + ' ' + q(script) + ' --serve --no-hello', 0, false); // launch hidden (windowStyle 0), don't wait
    } catch (e) {
      return;   // python not on PATH, or launch failed - sends will report ERROR # nothing more to do - later sends will surface the failure
    }
    // Give it a moment to bind its sockets and start listening before the
    // next probe - a UDP socket + HTTP server start in well under a
    // second, but this errs generous since a failed retry just means sends
    // keep reporting ERROR a little longer until the relay actually comes
    // up. window.setTimeout itself is a plain DOM timer (not a COM async
    // event), so this part isn't the same unverified risk as async XHR.
    window.setTimeout(probeRelay, 1800);                                 // re-probe after giving the relay time to start listening
  }

  // The relay was auto-launched detached from this window (WshShell.Run,
  // not a child process WshShell can wait on or kill) - left alone it keeps
  // running invisibly forever after the HTA closes, still holding its UDP
  // socket and the 8765 port, until someone finds and kills python.exe by
  // hand. Telling it to stop on the way out (POST /shutdown, see
  // ledstools_console.py's RelayHandler) closes that gap. beforeunload
  // (not unload) so the still-synchronous XHR call reliably finishes before
  // the window actually tears down; best-effort - if nothing's listening
  // the POST just fails near-instantly (same refused-localhost-connection
  // behaviour probeRelay()'s comment describes) and there's nothing to
  // clean up anyway.
  /**
   * POSTs /shutdown to the relay on window unload.
   * @returns {void}
   */
  function shutdownRelay() {
    var xhr = newXhr();                                                 // acquire a usable XHR object
    if (!xhr) return;                                                   // no XHR available - nothing we can do
    try {                                                                // the relay may not even be running
      xhr.open('POST', RELAY_BASE + '/shutdown', false);                // synchronous shutdown request
      xhr.send();                                                        // fire it
    } catch (e) { /* relay wasn't running - nothing to do */ }          // failure just means there was nothing to shut down
  }
  window.addEventListener('beforeunload', shutdownRelay);               // fire the shutdown request as the window is closing

  probeRelay();                                                          // check relay health (and auto-launch if needed) at startup

  // hex = the payload as a hex string (already what strToHex(payload)
  // produces), timeoutMs goes on the query string - the request body is
  // JUST the hex text, nothing to parse structurally. The response is the
  // OK/TIMEOUT/ERROR hex envelope described in this file's header - not
  // JSON (see probeRelay()'s comment on why) - parsed by parseEnvelope()
  // below.
  // ip/port (only meaningful for /udp) tell the relay WHICH device this
  // command targets - the SmartTV (192.168.1.202:8472) and the Diffuser
  // (192.168.1.203:8439) are different devices that each only reply to
  // the port they themselves listen on, so the relay keeps one persistent
  // socket per (ip, port) target (see ledstools_console.py's ConsolePool)
  // rather than one fixed socket for everything. Omitting them targets
  // whatever the relay process itself was started against.
  /**
   * Synchronous POST to relay, parses envelope.
   * @param {string} path - the relay endpoint path (e.g. '/udp', '/tcp').
   * @param {string} hex - the hex-encoded payload to send as the request body.
   * @param {number} timeoutMs - reply-collection timeout, passed on the query string.
   * @param {string} [ip] - target device IP, for /udp and /tcp requests.
   * @param {number} [port] - target device port, for /udp and /tcp requests.
   * @returns {{status:string, replies:string[]}|null} the parsed envelope on success, or null on any transport failure.
   */
  function relayPost(path, hex, timeoutMs, ip, port) {
    // Returns {status, replies} on success, or null on any transport
    // failure - null means the caller should report the relay as unavailable.
    var xhr = newXhr();                                                 // acquire a usable XHR object
    if (!xhr) { debugLog('relayPost: newXhr() failed'); relayState = 'unavailable'; return null; } // no XHR available - report unavailable
    try {                                                                // the request itself can throw (connection refused, etc.)
      var url = RELAY_BASE + path + '?timeout_ms=' + parseInt(timeoutMs, 10); // base URL plus the timeout query param
      if (ip) url += '&ip=' + encodeURIComponent(ip);                  // add the target IP, if given
      if (port) url += '&port=' + parseInt(port, 10);                  // add the target port, if given
      debugLog('relayPost -> ' + url + '  body=' + hex);               // trace the outgoing request, including which device it targets
      xhr.open('POST', url, false);                                    // synchronous POST request
      xhr.send(hex);                                                    // body is just the hex payload text
      debugLog('relayPost <- ' + url + '  status=' + xhr.status);      // trace the response status
      if (xhr.status !== 200) { relayState = 'unavailable'; return null; } // non-200 means something's wrong with the relay
      var parsed = parseEnvelope(xhr.responseText);                    // decode the OK/TIMEOUT/ERROR envelope
      debugLog('relayPost <- ' + url + '  envelope=' + (parsed ? parsed.status : 'null')); // trace the decoded outcome
      return parsed;                                                     // hand back the decoded envelope
    } catch (e) {
      debugLog('relayPost: exception ' + e.message);                  // trace the transport exception
      relayState = 'unavailable';                                       // the request itself failed
      return null;                                                       // report transport failure to the caller
    }
  }

  // UTF-8 decode, not a 1:1 byte->char map - the Diffuser's Telnet console
  // banner uses real UTF-8 box-drawing characters (e.g. U+2500 '-', 3 bytes
  // E2 94 80), and treating each byte as its own Latin-1 code point turned
  // every one of those into 3 garbled characters ("a" + two control chars)
  // instead of one. Handles the 1/2/3-byte UTF-8 forms actually seen on the
  // wire (ASCII console text plus a handful of box-drawing/status glyphs);
  // any byte that doesn't decode cleanly falls back to its raw code point
  // rather than throwing, since this is diagnostic console text, not a
  // strict protocol field.
  /**
   * Decodes a hex string as UTF-8 text.
   * @param {string} hex - the hex-encoded bytes to decode.
   * @returns {string} the decoded text, with malformed sequences falling back to raw code points.
   */
  function hexToStr(hex) {
    var bytes = [];                                                     // decoded raw byte values
    for (var i = 0; i + 1 < hex.length; i += 2) bytes.push(parseInt(hex.substr(i, 2), 16)); // decode each 2-char hex pair
    var out = '', n = bytes.length;                                     // accumulator string and byte count
    for (i = 0; i < n; i++) {                                            // walk every decoded byte, advancing by variable amounts below
      var b0 = bytes[i];                                                 // the lead byte of this character
      if (b0 < 0x80) {                                                   // single-byte ASCII
        out += String.fromCharCode(b0);                                 // pass it through directly
      } else if ((b0 & 0xE0) === 0xC0 && i + 1 < n && (bytes[i + 1] & 0xC0) === 0x80) { // 2-byte UTF-8 sequence
        out += String.fromCharCode(((b0 & 0x1F) << 6) | (bytes[i + 1] & 0x3F)); // decode the 2-byte code point
        i += 1;                                                          // consumed one extra continuation byte
      } else if ((b0 & 0xF0) === 0xE0 && i + 2 < n && (bytes[i + 1] & 0xC0) === 0x80 && (bytes[i + 2] & 0xC0) === 0x80) { // 3-byte UTF-8 sequence
        out += String.fromCharCode(((b0 & 0x0F) << 12) | ((bytes[i + 1] & 0x3F) << 6) | (bytes[i + 2] & 0x3F)); // decode the 3-byte code point (covers box-drawing glyphs)
        i += 2;                                                          // consumed two extra continuation bytes
      } else if ((b0 & 0xF8) === 0xF0 && i + 3 < n && (bytes[i + 1] & 0xC0) === 0x80 && (bytes[i + 2] & 0xC0) === 0x80 && (bytes[i + 3] & 0xC0) === 0x80) { // 4-byte UTF-8 sequence
        // Surrogate pair - codepoint > 0xFFFF, never actually emitted by
        // this console's text but handled for completeness.
        var cp = ((b0 & 0x07) << 18) | ((bytes[i + 1] & 0x3F) << 12) | ((bytes[i + 2] & 0x3F) << 6) | (bytes[i + 3] & 0x3F); // decode the full 4-byte code point
        cp -= 0x10000;                                                   // offset into the surrogate-pair range
        out += String.fromCharCode(0xD800 + (cp >> 10), 0xDC00 + (cp & 0x3FF)); // emit as a UTF-16 surrogate pair
        i += 3;                                                          // consumed three extra continuation bytes
      } else {                                                           // malformed/unexpected byte sequence
        out += String.fromCharCode(b0);                                 // fall back to treating it as a raw code point
      }
    }
    return out;                                                         // hand back the decoded text
  }
  /**
   * Formats a byte as 2-digit hex.
   * @param {number} b - the byte value (masked to [0,255]).
   * @returns {string} zero-padded 2-character hex string.
   */
  function hex2(b) { var s = (b & 0xFF).toString(16); return s.length < 2 ? '0' + s : s; } // pad a single hex digit with a leading zero
  // Payload bytes are sent to the relay hex-encoded, not raw - keeps the
  // HTTP request body plain ASCII (matching the hex envelope this file's
  // header describes) no matter what's actually in the payload, and the
  // relay decodes it right back with bytes.fromhex() (see
  // ledstools_console.py).
  /**
   * Encodes a byte-string as hex.
   * @param {string} s - a byte-string (charCodeAt(i) is byte i).
   * @returns {string} the hex-encoded representation.
   */
  function strToHex(s) {
    var out = '';                                                       // accumulates the hex string
    for (var i = 0; i < s.length; i++) out += hex2(s.charCodeAt(i));   // hex-encode each byte
    return out;                                                         // hand back the complete hex string
  }

  /**
   * Parses the relay's OK/TIMEOUT/ERROR text envelope.
   * @param {string} body - the raw HTTP response body.
   * @returns {{status:string, replies?:string[], message?:string}} the decoded envelope.
   */
  function parseEnvelope(body) {
    var lines = (body || '').replace(/\r\n/g, '\n').split('\n');       // normalise line endings and split into lines
    while (lines.length && lines[lines.length - 1] === '') lines.pop(); // drop trailing blank lines from the split
    var status = lines[0] || '';                                        // first line is always the status keyword
    if (status === 'OK') {                                              // success envelope
      var count = parseInt(lines[1], 10);                              // declared reply count
      if (isNaN(count)) count = 0;                                     // tolerate a malformed count
      var replies = [];                                                 // decoded reply payloads
      for (var i = 0; i < count; i++) replies.push(hexToStr(lines[2 + i] || '')); // decode each reply's hex line
      return { status: 'OK', replies: replies };                       // report success with every decoded reply
    }
    if (status === 'TIMEOUT' || status === 'ERROR') {                  // failure envelope
      return { status: status, message: lines[1] || '', replies: [] }; // report the failure with its message
    }
    return { status: 'ERROR', message: 'unrecognised relay response: ' + (body || '').slice(0, 200), replies: [] }; // unexpected format - report as an error
  }

  // Relay-unavailable is reported the same shape as a device TIMEOUT/ERROR
  // so callers (protocol.js, ui.js) never need a separate code path for it.
  /**
   * Builds a synthetic ERROR result for when the relay itself can't be reached.
   * @returns {{status:string, message:string, replies:Array}} an ERROR-shaped result.
   */
  function relayUnavailable() {
    return { status: 'ERROR', message: 'HTTP relay unavailable - start "ledstools_console.py --serve" and try again.', replies: [] }; // consistent shape with a real device error
  }

  /**
   * Sends a UDP payload via the relay.
   * @param {string} ip - target device IP.
   * @param {number} port - target device port.
   * @param {string} payload - the raw byte-string payload (already framed if needed).
   * @param {number} timeoutMs - reply-collection timeout.
   * @param {Function} cb - called with the {status, replies} result.
   * @returns {void}
   */
  function sendUdp(ip, port, payload, timeoutMs, cb) {
    var result = relayPost('/udp', strToHex(payload), timeoutMs, ip, port); // hex-encode and POST to the relay's UDP endpoint
    cb(result || relayUnavailable());                                  // fall back to a synthetic error if the relay call itself failed
  }

  /**
   * Sends a TCP payload via the relay.
   * @param {string} ip - target device IP (bound into the relay's persistent Telnet link).
   * @param {number} port - target device port.
   * @param {string} payload - the raw byte-string payload (a line of console text).
   * @param {number} timeoutMs - reply-collection timeout.
   * @param {Function} cb - called with the {status, replies} result.
   * @returns {void}
   */
  function sendTcp(ip, port, payload, timeoutMs, cb) {
    var result = relayPost('/tcp', strToHex(payload), timeoutMs, ip, port); // hex-encode and POST to the relay's TCP endpoint, targeting this device
    cb(result || relayUnavailable());                                  // fall back to a synthetic error if the relay call itself failed
  }

  // --------------------------------------------------- compile/flash jobs
  // /op/compile, /op/flash, /op/stop and /op/output are a THIRD envelope
  // (see ledstools_console.py's RelayHandler docstring) - short OK/ERR +
  // hex message for the three POST control calls, and a purpose-built
  // multi-field layout for the GET /op/output poll (running state, kind,
  // device, progress %, final result, then N new {kind, message} lines,
  // then the lastSeq cursor for the caller's next poll). Same hex-encoding
  // convention as everywhere else in this file, still not JSON.
  /**
   * POSTs a compile/flash/monitor control call.
   * @param {string} path - the relay control endpoint path (e.g. '/op/compile?device=...').
   * @param {Function} cb - called with {ok, message}, or null on transport failure.
   * @returns {void}
   */
  function opControlPost(path, cb) {
    debugLog('opControlPost -> ' + path);                              // trace the outgoing call
    var xhr = newXhr();                                                 // acquire a usable XHR object
    if (!xhr) { debugLog('opControlPost: newXhr() failed'); cb(null); return; } // no XHR available - report failure
    try {                                                                // the request itself can throw
      xhr.open('POST', RELAY_BASE + path, false);                      // synchronous POST request
      xhr.send();                                                        // fire it, no body needed for these control calls
      debugLog('opControlPost <- ' + path + ' status=' + xhr.status);  // trace the response status
      if (xhr.status !== 200 && xhr.status !== 400) { cb(null); return; } // 400 is a valid "rejected" response too, anything else is a transport problem
      var lines = (xhr.responseText || '').replace(/\r\n/g, '\n').split('\n'); // normalise and split the short OK/ERR envelope
      while (lines.length && lines[lines.length - 1] === '') lines.pop(); // drop trailing blank lines
      cb({ ok: lines[0] === 'OK', message: hexToStr(lines[1] || '') }); // decode the status line and hex-encoded message
    } catch (e) { debugLog('opControlPost: exception ' + e.message); cb(null); } // report any transport exception as failure
  }
  /**
   * Starts a compile job via relay.
   * @param {string} device - the device key to compile for.
   * @param {Function} cb - called with {ok, message}, or null on failure.
   * @returns {void}
   */
  function opCompile(device, cb) { opControlPost('/op/compile?device=' + encodeURIComponent(device), cb); } // delegate to the shared control-POST helper
  /**
   * Starts a flash job via relay.
   * @param {string} device - the device key to compile+flash.
   * @param {Function} cb - called with {ok, message}, or null on failure.
   * @returns {void}
   */
  function opFlash(device, cb) { opControlPost('/op/flash?device=' + encodeURIComponent(device), cb); } // delegate to the shared control-POST helper
  /**
   * Requests stop of running compile/flash job.
   * @param {Function} cb - called with {ok, message}, or null on failure.
   * @returns {void}
   */
  function opStop(cb) { opControlPost('/op/stop', cb); }                // delegate to the shared control-POST helper

  // Direct, click-triggered - safe as a plain XHR the same way opCompile/
  // opFlash/opStop are (see opControlPost's own comment); only the ongoing
  // *poll* of what's arrived since needs the file-based route below.
  /**
   * Connects a live serial/telnet monitor.
   * @param {string} kind - 'serial' or 'telnet'.
   * @param {Function} cb - called with {ok, message}, or null on failure.
   * @returns {void}
   */
  function monitorConnect(kind, cb) { opControlPost('/monitor/' + kind + '/connect', cb); } // delegate to the shared control-POST helper
  /**
   * Disconnects a live monitor.
   * @param {string} kind - 'serial' or 'telnet'.
   * @param {Function} cb - called with {ok, message}, or null on failure.
   * @returns {void}
   */
  function monitorDisconnect(kind, cb) { opControlPost('/monitor/' + kind + '/disconnect', cb); } // delegate to the shared control-POST helper

  /**
   * Polls compile job output via XHR (unused in timers - see opStatusFromFile()).
   * @param {number} since - sequence cursor; only lines newer than this are returned.
   * @param {Function} cb - called with the parsed status object, or null on failure.
   * @returns {void}
   */
  function opOutput(since, cb) {
    var xhr = newXhr();                                                 // acquire a usable XHR object
    if (!xhr) { cb(null); return; }                                    // no XHR available - report failure
    try {                                                                // the request itself can throw
      xhr.open('GET', RELAY_BASE + '/op/output?since=' + parseInt(since, 10), false); // synchronous GET with the cursor query param
      xhr.send();                                                        // fire it
      if (xhr.status !== 200) { cb(null); return; }                    // non-200 means something's wrong
      cb(parseOpOutput(xhr.responseText));                             // decode and hand back the status
    } catch (e) { cb(null); }                                           // report any transport exception as failure
  }
  /**
   * Parses the /op/output response envelope.
   * @param {string} body - the raw HTTP response body.
   * @returns {Object} the decoded job status (running/opKind/phase/device/progress/final/lines/lastSeq).
   */
  function parseOpOutput(body) {
    var lines = (body || '').replace(/\r\n/g, '\n').split('\n');       // normalise line endings and split into lines
    while (lines.length && lines[lines.length - 1] === '') lines.pop(); // drop trailing blank lines
    var i = 0;                                                          // running read cursor into `lines`
    var running = lines[i++] === 'RUNNING';                            // whether a job is currently in progress
    var opKind = lines[i++]; if (opKind === '-') opKind = null;        // which button started it ('compile'/'flash'), or none
    // What's ACTUALLY executing right now, not just which button started
    // it - "flash" runs compile first (see ledstools_console.py's
    // _compile_then_flash_serial/_ota()), so phase is "compile" during
    // that sub-phase even though opKind is "flash". This is what
    // buildHeroCompilerColumn() uses to decide whether Stop applies right
    // now, matching FuZzAPP_FlashConsole.pyw's own
    // compiler.current_operation check.
    var phase = lines[i++]; if (phase === '-') phase = null;           // the actual sub-operation currently running
    var device = lines[i++]; if (device === '-') device = null;        // which device this job targets
    var progress = parseInt(lines[i++], 10); if (isNaN(progress)) progress = -1; // 0-100 progress estimate, or -1 if unavailable
    var finalStatus = lines[i++];                                       // 'OK'/'ERR'/'-' (no result yet)
    var finalMsgHex = lines[i++] || '';                                 // hex-encoded final message, if any
    var final = finalStatus === '-' ? null : { ok: finalStatus === 'OK', message: hexToStr(finalMsgHex) }; // decoded final result, or null while still running
    var count = parseInt(lines[i++], 10); if (isNaN(count)) count = 0; // number of new output lines in this response
    var opLines = [];                                                   // decoded {kind, message} output lines
    for (var n = 0; n < count; n++) {                                   // walk every new output line
      var kind = lines[i++];                                            // this line's kind tag (e.g. 'output', 'error')
      var hex = lines[i++] || '';                                       // this line's hex-encoded text
      opLines.push({ kind: kind, message: hexToStr(hex) });            // decode and record it
    }
    var lastSeq = parseInt(lines[i++], 10); if (isNaN(lastSeq)) lastSeq = 0; // cursor to pass as `since` on the next poll
    return { running: running, opKind: opKind, phase: phase, device: device, progress: progress, final: final, lines: opLines, lastSeq: lastSeq }; // assemble the full status object
  }

  // Polled from a window.setInterval tick (ui.js's compilerPollTick()) via
  // FileSystemObject instead of the XHR-based opOutput() above - confirmed
  // live, repeatedly: an XMLHTTP request made from inside a
  // setInterval/setTimeout callback never completes in this specific
  // mshta/JScript hosting (the identical request made directly from a
  // button's click handler works every time), while FileSystemObject calls
  // from inside setInterval already had a proven track record in this
  // codebase (the old pre-relay udp_send.ps1/tcp_send.ps1 path polled a
  // result file from a timer this same way for as long as this tool
  // existed). ledstools_console.py's CompileJob._write_status_file() keeps
  // COMPILER_STATUS_PATH updated on every state change; this just reads
  // whatever's there right now. Unlike opOutput()'s `since` query param, a
  // plain file has nowhere to take a request parameter, so every line ever
  // produced is in there with its own seq number - the caller (ui.js) does
  // its own "only what's new" filtering locally against that.
  //
  // %TEMP%, not RES_DIR - confirmed live: this machine runs Resilio Sync/
  // Syncthing/Google Drive, all watching folders under this project tree,
  // and rewriting a file every ~300ms while a sync client is actively
  // watching/hashing/locking it caused real, whole-app blocking, not just
  // a missed poll. This file is transient session-local state with no
  // reason to live inside a synced project folder at all - matches
  // ledstools_console.py's own COMPILER_STATUS_PATH.
  /**
   * Reads compiler status from the %TEMP% status file (timer-safe).
   * @returns {Object|null} the parsed status, or null if the file doesn't exist yet or couldn't be read this tick.
   */
  function opStatusFromFile() {
    var path = shell.ExpandEnvironmentStrings('%TEMP%') + '\\ledstools_compiler_status.txt'; // fixed status-file path under %TEMP%
    if (!fso.FileExists(path)) { debugLog('opStatusFromFile: no file yet'); return null; } // nothing written yet - no job has ever run
    var text;                                                            // holds the file's full contents
    try {                                                                // reading can race the writer's own atomic rename
      var stream = fso.OpenTextFile(path, 1, false, 0); // ForReading, ASCII # open the status file for reading
      text = stream.ReadAll();                                          // read the entire file
      stream.Close();                                                    // release the file handle
    } catch (e) {
      debugLog('opStatusFromFile: read exception ' + e.message);       // trace the read failure
      return null;   // caught mid-write despite the writer's own atomic rename - next tick tries again # transient - just retry next poll
    }
    var parsed = parseCompilerStatusFile(text);                        // decode the on-disk status text
    debugLog('opStatusFromFile: running=' + parsed.running + ' phase=' + parsed.phase + ' progress=' + parsed.progress + ' lines=' + parsed.lines.length); // trace the decoded state
    return parsed;                                                      // hand back the decoded status
  }
  /**
   * Parses on-disk compiler status text.
   * @param {string} body - the raw file contents.
   * @returns {Object} the decoded status (running/opKind/phase/device/progress/final/lines).
   */
  function parseCompilerStatusFile(body) {
    var lines = (body || '').replace(/\r\n/g, '\n').split('\n');       // normalise line endings and split into lines
    while (lines.length && lines[lines.length - 1] === '') lines.pop(); // drop trailing blank lines
    var i = 0;                                                          // running read cursor into `lines`
    var running = lines[i++] === 'RUNNING';                            // whether a job is currently in progress
    var opKind = lines[i++]; if (opKind === '-') opKind = null;        // which button started it, or none
    var phase = lines[i++]; if (phase === '-') phase = null;           // the actual sub-operation currently running
    var device = lines[i++]; if (device === '-') device = null;        // which device this job targets
    var progress = parseInt(lines[i++], 10); if (isNaN(progress)) progress = -1; // 0-100 progress estimate, or -1 if unavailable
    var finalStatus = lines[i++];                                       // 'OK'/'ERR'/'-' (no result yet)
    var finalMsgHex = lines[i++] || '';                                 // hex-encoded final message, if any
    var final = finalStatus === '-' ? null : { ok: finalStatus === 'OK', message: hexToStr(finalMsgHex) }; // decoded final result, or null while still running
    var count = parseInt(lines[i++], 10); if (isNaN(count)) count = 0; // number of output lines recorded so far
    var opLines = [];                                                   // decoded {seq, kind, message} output lines
    for (var n = 0; n < count; n++) {                                   // walk every recorded output line
      var seq = parseInt(lines[i++], 10);                              // this line's sequence number, for the caller's own filtering
      var kind = lines[i++];                                            // this line's kind tag
      var hex = lines[i++] || '';                                       // this line's hex-encoded text
      opLines.push({ seq: seq, kind: kind, message: hexToStr(hex) }); // decode and record it
    }
    return { running: running, opKind: opKind, phase: phase, device: device, progress: progress, final: final, lines: opLines }; // assemble the full status object
  }

  // Same FileSystemObject-polling reasoning as opStatusFromFile() just
  // above (XHR-in-a-timer never completes here, confirmed live) - reads
  // ledstools_console.py's MonitorManager status dump: Serial (SmartTV) and
  // Telnet (Diffuser) live console monitor connect state + buffered lines,
  // one file covering both so ui.js's poll tick only needs one FSO read
  // regardless of which (if either) is currently connected.
  /**
   * Reads monitor status from the %TEMP% status file.
   * @returns {{serial:Object, telnet:Object}|null} the decoded status, or null if the file doesn't exist yet or couldn't be read this tick.
   */
  function monitorStatusFromFile() {
    var path = shell.ExpandEnvironmentStrings('%TEMP%') + '\\ledstools_monitor_status.txt'; // fixed status-file path under %TEMP%
    if (!fso.FileExists(path)) return null;                            // nothing written yet
    var text;                                                            // holds the file's full contents
    try {                                                                // reading can race the writer's own atomic rename
      var stream = fso.OpenTextFile(path, 1, false, 0); // ForReading, ASCII # open the status file for reading
      text = stream.ReadAll();                                          // read the entire file
      stream.Close();                                                    // release the file handle
    } catch (e) {
      return null;   // caught mid-write despite the writer's own atomic rename - next tick tries again # transient - just retry next poll
    }
    return parseMonitorStatusFile(text);                               // decode the on-disk status text
  }
  /**
   * Reads the SmartTV's last supply reading from the %TEMP% status file.
   * @returns {{seen:number, mv:number|null, ma:number|null, status:number|null}|null} seen = when the board last spoke (epoch ms); nulls until a reading arrived; null if there is no file or it couldn't be read this tick.
   */
  function powerStatusFromFile() {
    var path = shell.ExpandEnvironmentStrings('%TEMP%') + '\\ledstools_power_status.txt'; // fixed status-file path under %TEMP%
    if (!fso.FileExists(path)) return null;                            // the board has not spoken yet
    var text;                                                            // holds the file's full contents
    try {                                                                // reading can race the writer's own atomic rename
      var stream = fso.OpenTextFile(path, 1, false, 0);                // ForReading, ASCII
      text = stream.ReadAll();                                          // read the entire file
      stream.Close();                                                    // release the file handle
    } catch (e) { return null; }                                         // transient - just retry next poll
    var lines = text.replace(/\r\n/g, '\n').split('\n');               // epoch ms, mV, mA, status
    var seen = parseInt(lines[0], 10), mv = parseInt(lines[1], 10), ma = parseInt(lines[2], 10), st = parseInt(lines[3], 10); // '-' parses to NaN
    if (isNaN(seen)) return null;                                       // unusable file
    var has = !isNaN(mv) && !isNaN(ma) && !isNaN(st);                  // whether a reading is in there
    return { seen: seen, mv: has ? mv : null, ma: has ? ma : null, status: has ? st : null }; // hand back the decoded values
  }
  /**
   * Reads the last samples of the supply stability test from the %TEMP% status file.
   * @returns {Object[]} {stamp (epoch ms), state, level, reason, dif, mv, ma, status}, oldest first; empty if there are none or the file couldn't be read this tick.
   */
  function powerTestSamples() {
    var path = shell.ExpandEnvironmentStrings('%TEMP%') + '\\ledstools_power_test.txt', text; // fixed status-file path under %TEMP%
    if (!fso.FileExists(path)) return [];                              // no test since the relay started
    try {                                                                // reading can race the writer's own atomic rename
      var stream = fso.OpenTextFile(path, 1, false, 0);                // ForReading, ASCII
      text = stream.ReadAll();                                          // read the entire file
      stream.Close();                                                    // release the file handle
    } catch (e) { return []; }                                           // transient - just retry next poll
    var out = [];                                                       // decoded samples
    text.replace(/\r\n/g, '\n').split('\n').forEach(function (l) {     // one sample per line
      var f = l.split(' '); if (f.length !== 8) return;                // blank last line
      for (var i = 0; i < 8; i++) f[i] = parseInt(f[i], 10);           // all fields are whole numbers
      out.push({ stamp: f[0], state: f[1], level: f[2], reason: f[3], dif: f[4], mv: f[5], ma: f[6], status: f[7] });
    });
    return out;
  }
  /**
   * Parses on-disk monitor status text.
   * @param {string} body - the raw file contents.
   * @returns {{serial:Object, telnet:Object}} decoded status for each monitor kind.
   */
  function parseMonitorStatusFile(body) {
    var lines = (body || '').replace(/\r\n/g, '\n').split('\n');       // normalise line endings and split into lines
    while (lines.length && lines[lines.length - 1] === '') lines.pop(); // drop trailing blank lines
    var i = 0;                                                          // running read cursor into `lines`, shared across both readBlock() calls
    /**
     * Parses one serial/telnet block from the shared status file.
     * @param {string} connectedFlag - the literal token ('S1' or 'T1') meaning "connected" for this block.
     * @returns {{connected:boolean, lines:{seq:number,message:string}[]}} this block's decoded state.
     */
    function readBlock(connectedFlag) {
      var connected = lines[i++] === connectedFlag;                    // this block's connection flag line
      var count = parseInt(lines[i++], 10); if (isNaN(count)) count = 0; // number of buffered lines in this block
      var out = [];                                                     // decoded {seq, message} lines for this block
      for (var n = 0; n < count; n++) {                                 // walk every buffered line
        var seq = parseInt(lines[i++], 10);                            // this line's sequence number
        var hex = lines[i++] || '';                                     // this line's hex-encoded text
        out.push({ seq: seq, message: hexToStr(hex) });                // decode and record it
      }
      return { connected: connected, lines: out };                     // hand back this block's decoded state
    }
    return { serial: readBlock('S1'), telnet: readBlock('T1') };       // decode both blocks, in fixed file order
  }

  // ------------------------------------------------------- log file I/O
  /**
   * Writes a Unicode text file.
   * @param {string} path - destination file path.
   * @param {string} text - the full text content to write.
   * @returns {void}
   */
  function writeTextFile(path, text) {
    // TristateTrue (-1) = Unicode - matches what Notepad/most editors
    // expect so the saved log opens cleanly if double-clicked.
    var stream = fso.CreateTextFile(path, true, -1);                   // create/overwrite as a Unicode text file
    stream.Write(text);                                                 // write the full content
    stream.Close();                                                     // release the file handle
  }
  /**
   * Creates folder if missing.
   * @param {string} path - the folder path to ensure exists.
   * @returns {void}
   */
  function ensureFolder(path) {
    if (!fso.FolderExists(path)) fso.CreateFolder(path);               // only create it if it isn't already there
  }

  // ---------------------------------------------------------- auto-log
  // Durable, zero-effort record of every activity-log line (protocol.js's
  // logAppend() calls this on every SENT/RECV/error line) - one file per
  // calendar day, next to the HTA under .\logs\, append-only. Exists so a
  // session's full command/reply trail survives even if nobody ever clicks
  // "Save Log" - the exact gap that lost the diffuser history entry: the
  // in-memory logLines[] (and the console UI built from it) both die with
  // the window, this doesn't. Same "must never itself break anything"
  // reasoning as debugLog() above - best-effort, swallow every failure.
  /**
   * Appends a timestamped line to today's auto-log file.
   * @param {string} line - the fully-formatted "[ts] [tag] text" line to append.
   * @returns {void}
   */
  function appendAutoLog(line) {
    try {                                                                // must never itself be the thing that breaks
      var dir = BASE_DIR + '\\logs';                                     // logs live next to the HTA, not buried in %TEMP%
      ensureFolder(dir);                                                  // create the folder on first use
      var d = new Date();                                                 // today's date, for the daily filename
      var mm = (d.getMonth() + 1 < 10 ? '0' : '') + (d.getMonth() + 1); // zero-padded month
      var dd = (d.getDate() < 10 ? '0' : '') + d.getDate();              // zero-padded day
      var path = dir + '\\LEDsTools-rmk-' + d.getFullYear() + '-' + mm + '-' + dd + '.log'; // one file per calendar day
      var stream = fso.OpenTextFile(path, 8, true, 0); // 8 = ForAppending, create if missing, ASCII # open (or create) today's auto-log
      stream.WriteLine(line);                                             // append this line
      stream.Close();                                                     // release the file handle
    } catch (e) { /* must never be the thing that breaks - best effort only */ } // swallow any failure - logging is best-effort only
  }
  /**
   * Opens a file in Notepad.
   * @param {string} path - the file path to open.
   * @returns {void}
   */
  function openInNotepad(path) {
    try { shell.Run('notepad.exe ' + q(path), 1, false); } catch (e) { /* best effort, non-fatal */ } // launch Notepad visibly (windowStyle 1), don't wait
  }

  return {                                                              // public module surface
    baseDir: BASE_DIR, resDir: RES_DIR,
    sendUdp: sendUdp, sendTcp: sendTcp,
    opCompile: opCompile, opFlash: opFlash, opStop: opStop, opOutput: opOutput, opStatusFromFile: opStatusFromFile,
    monitorConnect: monitorConnect, monitorDisconnect: monitorDisconnect, monitorStatusFromFile: monitorStatusFromFile, powerStatusFromFile: powerStatusFromFile, powerTestSamples: powerTestSamples,
    writeTextFile: writeTextFile, ensureFolder: ensureFolder, openInNotepad: openInNotepad, debugLog: debugLog,
    appendAutoLog: appendAutoLog
  };
})();
