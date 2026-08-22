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
 */

var Net = (function () {
  'use strict';

  var shell = new ActiveXObject('WScript.Shell');
  var fso = new ActiveXObject('Scripting.FileSystemObject');

  // Client-side half of a debug trail for diagnosing exactly this class of
  // "something's stuck and nobody can tell why" bug without needing screen
  // access to reproduce it live - ledstools_console.py writes the server
  // side to its own DEBUG_LOG_PATH (same %TEMP% folder, "ledstools_debug.
  // log"), so between the two, what the HTA did and what the relay did can
  // both be read back after the fact from plain text files. Append-only,
  // one line per call, wrapped in try/catch - this must never itself be a
  // new way for something to hang or throw.
  function debugLog(msg) {
    try {
      var path = shell.ExpandEnvironmentStrings('%TEMP%') + '\\ledstools_client_debug.log';
      var stream = fso.OpenTextFile(path, 8, true, 0); // 8 = ForAppending, create if missing, ASCII
      var d = new Date();
      var hh = d.getHours(), mm = d.getMinutes(), ss = d.getSeconds(), ms = d.getMilliseconds();
      var ts = (hh < 10 ? '0' : '') + hh + ':' + (mm < 10 ? '0' : '') + mm + ':' + (ss < 10 ? '0' : '') + ss +
        '.' + (ms < 100 ? (ms < 10 ? '00' : '0') : '') + ms;
      stream.WriteLine(ts + ' ' + msg);
      stream.Close();
    } catch (e) { /* must never be the thing that breaks - best effort only */ }
  }

  // This .hta's own folder, so script paths work no matter what the
  // process's current directory happens to be (double-click, shortcut,
  // "Run as administrator", ...). Computed up front, before probeRelay()/
  // tryLaunchRelay() run below - they need RES_DIR immediately, not after
  // the rest of this IIFE has finished executing.
  function computeBaseDir() {
    var p = location.href;
    p = p.replace(/^file:\/\/\//, '');
    try { p = decodeURIComponent(p); } catch (e) { /* leave as-is */ }
    p = p.replace(/\//g, '\\');
    var i = p.lastIndexOf('\\');
    return i === -1 ? p : p.substring(0, i);
  }
  var BASE_DIR = computeBaseDir();
  var RES_DIR = BASE_DIR + '\\.res';

  function q(s) {
    // Win32/CreateProcess argument quoting (what WshShell.Run's command
    // line expects) - wrap in quotes, escape any embedded quote as \" .
    // Only ever used on file paths here (the relay script, a saved log),
    // which shouldn't legitimately contain a quote, but this covers the
    // (unlikely) case a folder got renamed to something containing one.
    return '"' + String(s).replace(/"/g, '\\"') + '"';
  }

  // ---------------------------------------------------------- HTTP relay
  // ledstools_console.py --serve runs a tiny local HTTP server that owns one
  // already-open, persistent UDP socket (and a persistent Telnet link) to
  // the device. mshta/JScript can't open a raw socket itself, but it CAN do
  // a plain HTTP request to localhost (no console-window flash, no process
  // spawn) - this is the only way a send reaches the wire. Callers
  // (protocol.js, ui.js) just get back a {status, replies} result either
  // way, whether the relay answered or the call failed outright.
  var RELAY_HOST = '127.0.0.1';
  var RELAY_PORT = 8765;
  var RELAY_BASE = 'http://' + RELAY_HOST + ':' + RELAY_PORT;
  // 'unknown' until the startup probe resolves (or times out) - treated the
  // same as 'unavailable' so nothing blocks waiting on it.
  var relayState = 'unknown';

  function newXhr() {
    try { return new ActiveXObject('Msxml2.XMLHTTP.6.0'); } catch (e) { /* try next */ }
    try { return new XMLHttpRequest(); } catch (e2) { return null; }
  }

  // Set once the auto-launch has been attempted this session, so a still-
  // starting relay (or one that genuinely isn't installed) doesn't get a
  // fresh `python ... --serve` spawned on every single failed probe/send.
  var relayLaunchAttempted = false;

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
  function probeRelay() {
    var xhr = newXhr();
    if (!xhr) { relayState = 'unavailable'; return; }
    try {
      xhr.open('GET', RELAY_BASE + '/health', false);
      xhr.send();
      relayState = (xhr.status === 200) ? 'available' : 'unavailable';
    } catch (e) {
      relayState = 'unavailable';
    }
    if (relayState === 'unavailable') tryLaunchRelay();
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
  function findPythonExe() {
    try {
      var pyRoot = shell.ExpandEnvironmentStrings('%LOCALAPPDATA%') + '\\Python';
      if (fso.FolderExists(pyRoot)) {
        var folders = new Enumerator(fso.GetFolder(pyRoot).SubFolders);
        for (; !folders.atEnd(); folders.moveNext()) {
          var f = folders.item();
          if (/^pythoncore-/i.test(f.Name)) {
            var exe = f.Path + '\\python.exe';
            if (fso.FileExists(exe)) return exe;
          }
        }
      }
    } catch (e) { /* fall through to the bare command below */ }
    return 'python.exe';
  }

  // The relay (ledstools_console.py --serve) is a separate process nobody
  // starts automatically. Auto-launching it here, hidden (WshShell.Run,
  // windowStyle 0 - no console flash), means it's available by default with
  // no separate manual step, while still degrading gracefully (a clear
  // ERROR per send, see sendUdp/sendTcp) if python isn't on PATH or the
  // script has been moved/deleted.
  function tryLaunchRelay() {
    if (relayLaunchAttempted) return;
    relayLaunchAttempted = true;
    var script = RES_DIR + '\\ledstools_console.py';
    if (!fso.FileExists(script)) return;
    try {
      shell.Run(q(findPythonExe()) + ' ' + q(script) + ' --serve --no-hello', 0, false);
    } catch (e) {
      return;   // python not on PATH, or launch failed - sends will report ERROR
    }
    // Give it a moment to bind its sockets and start listening before the
    // next probe - a UDP socket + HTTP server start in well under a
    // second, but this errs generous since a failed retry just means sends
    // keep reporting ERROR a little longer until the relay actually comes
    // up. window.setTimeout itself is a plain DOM timer (not a COM async
    // event), so this part isn't the same unverified risk as async XHR.
    window.setTimeout(probeRelay, 1800);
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
  function shutdownRelay() {
    var xhr = newXhr();
    if (!xhr) return;
    try {
      xhr.open('POST', RELAY_BASE + '/shutdown', false);
      xhr.send();
    } catch (e) { /* relay wasn't running - nothing to do */ }
  }
  window.addEventListener('beforeunload', shutdownRelay);

  probeRelay();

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
  function relayPost(path, hex, timeoutMs, ip, port) {
    // Returns {status, replies} on success, or null on any transport
    // failure - null means the caller should report the relay as unavailable.
    var xhr = newXhr();
    if (!xhr) { relayState = 'unavailable'; return null; }
    try {
      var url = RELAY_BASE + path + '?timeout_ms=' + parseInt(timeoutMs, 10);
      if (ip) url += '&ip=' + encodeURIComponent(ip);
      if (port) url += '&port=' + parseInt(port, 10);
      xhr.open('POST', url, false);
      xhr.send(hex);
      if (xhr.status !== 200) { relayState = 'unavailable'; return null; }
      return parseEnvelope(xhr.responseText);
    } catch (e) {
      relayState = 'unavailable';
      return null;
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
  function hexToStr(hex) {
    var bytes = [];
    for (var i = 0; i + 1 < hex.length; i += 2) bytes.push(parseInt(hex.substr(i, 2), 16));
    var out = '', n = bytes.length;
    for (i = 0; i < n; i++) {
      var b0 = bytes[i];
      if (b0 < 0x80) {
        out += String.fromCharCode(b0);
      } else if ((b0 & 0xE0) === 0xC0 && i + 1 < n && (bytes[i + 1] & 0xC0) === 0x80) {
        out += String.fromCharCode(((b0 & 0x1F) << 6) | (bytes[i + 1] & 0x3F));
        i += 1;
      } else if ((b0 & 0xF0) === 0xE0 && i + 2 < n && (bytes[i + 1] & 0xC0) === 0x80 && (bytes[i + 2] & 0xC0) === 0x80) {
        out += String.fromCharCode(((b0 & 0x0F) << 12) | ((bytes[i + 1] & 0x3F) << 6) | (bytes[i + 2] & 0x3F));
        i += 2;
      } else if ((b0 & 0xF8) === 0xF0 && i + 3 < n && (bytes[i + 1] & 0xC0) === 0x80 && (bytes[i + 2] & 0xC0) === 0x80 && (bytes[i + 3] & 0xC0) === 0x80) {
        // Surrogate pair - codepoint > 0xFFFF, never actually emitted by
        // this console's text but handled for completeness.
        var cp = ((b0 & 0x07) << 18) | ((bytes[i + 1] & 0x3F) << 12) | ((bytes[i + 2] & 0x3F) << 6) | (bytes[i + 3] & 0x3F);
        cp -= 0x10000;
        out += String.fromCharCode(0xD800 + (cp >> 10), 0xDC00 + (cp & 0x3FF));
        i += 3;
      } else {
        out += String.fromCharCode(b0);
      }
    }
    return out;
  }
  function hex2(b) { var s = (b & 0xFF).toString(16); return s.length < 2 ? '0' + s : s; }
  // Payload bytes are sent to the relay hex-encoded, not raw - keeps the
  // HTTP request body plain ASCII (matching the hex envelope this file's
  // header describes) no matter what's actually in the payload, and the
  // relay decodes it right back with bytes.fromhex() (see
  // ledstools_console.py).
  function strToHex(s) {
    var out = '';
    for (var i = 0; i < s.length; i++) out += hex2(s.charCodeAt(i));
    return out;
  }

  function parseEnvelope(body) {
    var lines = (body || '').replace(/\r\n/g, '\n').split('\n');
    while (lines.length && lines[lines.length - 1] === '') lines.pop();
    var status = lines[0] || '';
    if (status === 'OK') {
      var count = parseInt(lines[1], 10);
      if (isNaN(count)) count = 0;
      var replies = [];
      for (var i = 0; i < count; i++) replies.push(hexToStr(lines[2 + i] || ''));
      return { status: 'OK', replies: replies };
    }
    if (status === 'TIMEOUT' || status === 'ERROR') {
      return { status: status, message: lines[1] || '', replies: [] };
    }
    return { status: 'ERROR', message: 'unrecognised relay response: ' + (body || '').slice(0, 200), replies: [] };
  }

  // Relay-unavailable is reported the same shape as a device TIMEOUT/ERROR
  // so callers (protocol.js, ui.js) never need a separate code path for it.
  function relayUnavailable() {
    return { status: 'ERROR', message: 'HTTP relay unavailable - start "ledstools_console.py --serve" and try again.', replies: [] };
  }

  function sendUdp(ip, port, payload, timeoutMs, cb) {
    var result = relayPost('/udp', strToHex(payload), timeoutMs, ip, port);
    cb(result || relayUnavailable());
  }

  function sendTcp(ip, port, payload, timeoutMs, cb) {
    var result = relayPost('/tcp', strToHex(payload), timeoutMs);
    cb(result || relayUnavailable());
  }

  // --------------------------------------------------- compile/flash jobs
  // /op/compile, /op/flash, /op/stop and /op/output are a THIRD envelope
  // (see ledstools_console.py's RelayHandler docstring) - short OK/ERR +
  // hex message for the three POST control calls, and a purpose-built
  // multi-field layout for the GET /op/output poll (running state, kind,
  // device, progress %, final result, then N new {kind, message} lines,
  // then the lastSeq cursor for the caller's next poll). Same hex-encoding
  // convention as everywhere else in this file, still not JSON.
  function opControlPost(path, cb) {
    debugLog('opControlPost -> ' + path);
    var xhr = newXhr();
    if (!xhr) { debugLog('opControlPost: newXhr() failed'); cb(null); return; }
    try {
      xhr.open('POST', RELAY_BASE + path, false);
      xhr.send();
      debugLog('opControlPost <- ' + path + ' status=' + xhr.status);
      if (xhr.status !== 200 && xhr.status !== 400) { cb(null); return; }
      var lines = (xhr.responseText || '').replace(/\r\n/g, '\n').split('\n');
      while (lines.length && lines[lines.length - 1] === '') lines.pop();
      cb({ ok: lines[0] === 'OK', message: hexToStr(lines[1] || '') });
    } catch (e) { debugLog('opControlPost: exception ' + e.message); cb(null); }
  }
  function opCompile(device, cb) { opControlPost('/op/compile?device=' + encodeURIComponent(device), cb); }
  function opFlash(device, cb) { opControlPost('/op/flash?device=' + encodeURIComponent(device), cb); }
  function opStop(cb) { opControlPost('/op/stop', cb); }

  // Direct, click-triggered - safe as a plain XHR the same way opCompile/
  // opFlash/opStop are (see opControlPost's own comment); only the ongoing
  // *poll* of what's arrived since needs the file-based route below.
  function monitorConnect(kind, cb) { opControlPost('/monitor/' + kind + '/connect', cb); }
  function monitorDisconnect(kind, cb) { opControlPost('/monitor/' + kind + '/disconnect', cb); }

  function opOutput(since, cb) {
    var xhr = newXhr();
    if (!xhr) { cb(null); return; }
    try {
      xhr.open('GET', RELAY_BASE + '/op/output?since=' + parseInt(since, 10), false);
      xhr.send();
      if (xhr.status !== 200) { cb(null); return; }
      cb(parseOpOutput(xhr.responseText));
    } catch (e) { cb(null); }
  }
  function parseOpOutput(body) {
    var lines = (body || '').replace(/\r\n/g, '\n').split('\n');
    while (lines.length && lines[lines.length - 1] === '') lines.pop();
    var i = 0;
    var running = lines[i++] === 'RUNNING';
    var opKind = lines[i++]; if (opKind === '-') opKind = null;
    // What's ACTUALLY executing right now, not just which button started
    // it - "flash" runs compile first (see ledstools_console.py's
    // _compile_then_flash_serial/_ota()), so phase is "compile" during
    // that sub-phase even though opKind is "flash". This is what
    // buildHeroCompilerColumn() uses to decide whether Stop applies right
    // now, matching FuZzAPP_FlashConsole.pyw's own
    // compiler.current_operation check.
    var phase = lines[i++]; if (phase === '-') phase = null;
    var device = lines[i++]; if (device === '-') device = null;
    var progress = parseInt(lines[i++], 10); if (isNaN(progress)) progress = -1;
    var finalStatus = lines[i++];
    var finalMsgHex = lines[i++] || '';
    var final = finalStatus === '-' ? null : { ok: finalStatus === 'OK', message: hexToStr(finalMsgHex) };
    var count = parseInt(lines[i++], 10); if (isNaN(count)) count = 0;
    var opLines = [];
    for (var n = 0; n < count; n++) {
      var kind = lines[i++];
      var hex = lines[i++] || '';
      opLines.push({ kind: kind, message: hexToStr(hex) });
    }
    var lastSeq = parseInt(lines[i++], 10); if (isNaN(lastSeq)) lastSeq = 0;
    return { running: running, opKind: opKind, phase: phase, device: device, progress: progress, final: final, lines: opLines, lastSeq: lastSeq };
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
  function opStatusFromFile() {
    var path = shell.ExpandEnvironmentStrings('%TEMP%') + '\\ledstools_compiler_status.txt';
    if (!fso.FileExists(path)) { debugLog('opStatusFromFile: no file yet'); return null; }
    var text;
    try {
      var stream = fso.OpenTextFile(path, 1, false, 0); // ForReading, ASCII
      text = stream.ReadAll();
      stream.Close();
    } catch (e) {
      debugLog('opStatusFromFile: read exception ' + e.message);
      return null;   // caught mid-write despite the writer's own atomic rename - next tick tries again
    }
    var parsed = parseCompilerStatusFile(text);
    debugLog('opStatusFromFile: running=' + parsed.running + ' phase=' + parsed.phase + ' progress=' + parsed.progress + ' lines=' + parsed.lines.length);
    return parsed;
  }
  function parseCompilerStatusFile(body) {
    var lines = (body || '').replace(/\r\n/g, '\n').split('\n');
    while (lines.length && lines[lines.length - 1] === '') lines.pop();
    var i = 0;
    var running = lines[i++] === 'RUNNING';
    var opKind = lines[i++]; if (opKind === '-') opKind = null;
    var phase = lines[i++]; if (phase === '-') phase = null;
    var device = lines[i++]; if (device === '-') device = null;
    var progress = parseInt(lines[i++], 10); if (isNaN(progress)) progress = -1;
    var finalStatus = lines[i++];
    var finalMsgHex = lines[i++] || '';
    var final = finalStatus === '-' ? null : { ok: finalStatus === 'OK', message: hexToStr(finalMsgHex) };
    var count = parseInt(lines[i++], 10); if (isNaN(count)) count = 0;
    var opLines = [];
    for (var n = 0; n < count; n++) {
      var seq = parseInt(lines[i++], 10);
      var kind = lines[i++];
      var hex = lines[i++] || '';
      opLines.push({ seq: seq, kind: kind, message: hexToStr(hex) });
    }
    return { running: running, opKind: opKind, phase: phase, device: device, progress: progress, final: final, lines: opLines };
  }

  // Same FileSystemObject-polling reasoning as opStatusFromFile() just
  // above (XHR-in-a-timer never completes here, confirmed live) - reads
  // ledstools_console.py's MonitorManager status dump: Serial (SmartTV) and
  // Telnet (Diffuser) live console monitor connect state + buffered lines,
  // one file covering both so ui.js's poll tick only needs one FSO read
  // regardless of which (if either) is currently connected.
  function monitorStatusFromFile() {
    var path = shell.ExpandEnvironmentStrings('%TEMP%') + '\\ledstools_monitor_status.txt';
    if (!fso.FileExists(path)) return null;
    var text;
    try {
      var stream = fso.OpenTextFile(path, 1, false, 0); // ForReading, ASCII
      text = stream.ReadAll();
      stream.Close();
    } catch (e) {
      return null;   // caught mid-write despite the writer's own atomic rename - next tick tries again
    }
    return parseMonitorStatusFile(text);
  }
  function parseMonitorStatusFile(body) {
    var lines = (body || '').replace(/\r\n/g, '\n').split('\n');
    while (lines.length && lines[lines.length - 1] === '') lines.pop();
    var i = 0;
    function readBlock(connectedFlag) {
      var connected = lines[i++] === connectedFlag;
      var count = parseInt(lines[i++], 10); if (isNaN(count)) count = 0;
      var out = [];
      for (var n = 0; n < count; n++) {
        var seq = parseInt(lines[i++], 10);
        var hex = lines[i++] || '';
        out.push({ seq: seq, message: hexToStr(hex) });
      }
      return { connected: connected, lines: out };
    }
    return { serial: readBlock('S1'), telnet: readBlock('T1') };
  }

  // ------------------------------------------------------- log file I/O
  function writeTextFile(path, text) {
    // TristateTrue (-1) = Unicode - matches what Notepad/most editors
    // expect so the saved log opens cleanly if double-clicked.
    var stream = fso.CreateTextFile(path, true, -1);
    stream.Write(text);
    stream.Close();
  }
  function ensureFolder(path) {
    if (!fso.FolderExists(path)) fso.CreateFolder(path);
  }
  function openInNotepad(path) {
    try { shell.Run('notepad.exe ' + q(path), 1, false); } catch (e) { /* best effort, non-fatal */ }
  }

  return {
    baseDir: BASE_DIR, resDir: RES_DIR,
    sendUdp: sendUdp, sendTcp: sendTcp,
    opCompile: opCompile, opFlash: opFlash, opStop: opStop, opOutput: opOutput, opStatusFromFile: opStatusFromFile,
    monitorConnect: monitorConnect, monitorDisconnect: monitorDisconnect, monitorStatusFromFile: monitorStatusFromFile,
    writeTextFile: writeTextFile, ensureFolder: ensureFolder, openInNotepad: openInNotepad, debugLog: debugLog
  };
})();
