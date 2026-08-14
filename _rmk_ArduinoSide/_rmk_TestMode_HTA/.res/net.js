/* net.js - real UDP/TCP sends for TestMode.hta.
 *
 * mshta.exe hosts JScript inside Trident/MSHTML - there is no socket API
 * available to script at all (no WebSocket, no raw UDP/TCP, nothing). Two
 * paths exist to actually put a packet on the wire from here:
 *
 * FAST PATH - HTTP relay (sendUdp/sendTcp's first branch, relayPost()):
 * if `python testmode_console.py --serve` is running, it owns one
 * already-open UDP socket (and a persistent Telnet link) to the device.
 * mshta CAN'T open a socket, but it CAN make a plain HTTP request to
 * localhost - Msxml2.XMLHTTP/XMLHttpRequest, no window flash, no process
 * spawn per command. A startup probe (probeRelay()) checks once whether
 * the relay is up; every send after that goes straight there if so.
 *
 * LEGACY PATH - sendUdpLegacy/sendTcpLegacy, used whenever the relay isn't
 * running (probe failed, or a relay call itself fails/times out - falls
 * back automatically either way, so this file works with zero
 * configuration exactly as before if the Python side is never started).
 * Every send launches udp_send.ps1 or tcp_send.ps1 (in this same .res
 * folder) as a fresh process.
 *
 * Launched via WshShell.Run(cmd, 0, false) - windowStyle 0 = hidden, the
 * documented way to keep the child window from ever flashing on screen -
 * NOT WshShell.Exec(), which always briefly shows a console window
 * because it needs one to attach StdOut/StdErr pipes to. Since Run()
 * doesn't hand back a way to read the child's output, each .ps1 script
 * instead writes its result to a file (-OutFile) and this side polls the
 * filesystem for it to appear. To avoid ever reading a half-written file,
 * the script writes to "<OutFile>.part" and renames it to "<OutFile>"
 * only once it's completely done - so "the file exists" and "the file is
 * complete" are the same moment.
 *
 * The result file holds a small, deliberately hex-encoded protocol
 * instead of raw text:
 *   OK\r\n<replyCount>\r\n<hex bytes of reply 1>\r\n<hex bytes of reply 2>\r\n...
 *   TIMEOUT\r\n<message>
 *   ERROR\r\n<message>
 * Hex-encoding every reply (rather than writing it as text, or joining
 * replies with a delimiter character) means the file only ever holds
 * plain ASCII, regardless of what's actually in the reply - which matters
 * because the LED colour-sync 'LK' reply is a raw BINARY packet (arbitrary
 * byte values, not text), and any text-based encoding/delimiter risks
 * corrupting or mis-splitting it. relayPost() reuses this EXACT same
 * envelope as its HTTP response body (parsed by the same parseEnvelope()
 * below) rather than JSON - the classic JScript engine behind
 * cscript.exe/mshta.exe (jscript.dll, not a modern V8/Chakra-class engine)
 * has no native JSON object at all, confirmed live: JSON.parse/
 * JSON.stringify throw "'JSON' is undefined" rather than just being slow
 * or quirky. An earlier version of relayPost() used JSON.stringify/
 * JSON.parse and every relay call silently threw and fell back to the
 * legacy path - "the fast path never actually engages" with no visible
 * error, exactly the kind of bug this hex-envelope convention exists to
 * avoid elsewhere in this file.
 */

var Net = (function () {
  'use strict';

  var shell = new ActiveXObject('WScript.Shell');
  var fso = new ActiveXObject('Scripting.FileSystemObject');

  // ---------------------------------------------------- HTTP relay (fast path)
  // testmode_console.py --serve runs a tiny local HTTP server that owns one
  // already-open, persistent UDP socket (and a persistent Telnet link) to
  // the device instead of this file spawning a fresh powershell.exe per
  // command. mshta/JScript still can't open a raw socket itself, but it CAN
  // do a plain HTTP request to localhost (no console-window flash, no
  // process spawn) - so this is a straight speed upgrade over the
  // Run()+poll-for-a-file path below, with the exact same {status, replies}
  // result shape so callers (protocol.js, ui.js) never need to know which
  // path served them. If the relay isn't running, every relay call falls
  // straight back to the legacy path below, so this degrades to today's
  // behaviour with zero configuration.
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
  // falling back to the slow legacy path with no visible error, and it's
  // still unconfirmed whether Msxml2.XMLHTTP's async completion event even
  // fires reliably inside mshta's specific hosting of Trident (proven
  // working under cscript, but cscript has no message pump, so that only
  // validated the synchronous path). A blocking call here is a real
  // trade-off - it freezes the HTA's UI thread for the call's duration -
  // but every target is 127.0.0.1: a refused connection (relay not
  // running) fails near-instantly rather than hanging on a slow network
  // timeout, and a live relay answers in low tens of ms, both far faster
  // than the legacy path's own process-spawn-plus-file-poll blocking
  // (which the "Command" UI already waits on today regardless).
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

  // The relay (testmode_console.py --serve) is a separate process nobody
  // starts automatically - net.js used to just quietly fall back to the
  // slow per-command PowerShell-spawn path for the rest of the session
  // whenever it wasn't already running, which is invisible (no error, just
  // "still slow") and easy to forget to do manually. Auto-launching it here
  // the same way udp_send.ps1 already launches hidden (WshShell.Run,
  // windowStyle 0 - no console flash) means the fast path is available by
  // default with no separate step, while still degrading gracefully if
  // python isn't on PATH or the script has been moved/deleted.
  function tryLaunchRelay() {
    if (relayLaunchAttempted) return;
    relayLaunchAttempted = true;
    var script = RES_DIR + '\\testmode_console.py';
    if (!fso.FileExists(script)) return;
    try {
      shell.Run('python.exe ' + q(script) + ' --serve --no-hello', 0, false);
    } catch (e) {
      return;   // python not on PATH, or launch failed - legacy path still works
    }
    // Give it a moment to bind its sockets and start listening before the
    // next probe - a UDP socket + HTTP server start in well under a
    // second, but this errs generous since a failed retry just means one
    // more command goes through the (still fully functional) legacy path.
    // window.setTimeout itself is a plain DOM timer (not a COM async
    // event), the same mechanism the legacy path's own polling already
    // relies on, so this part isn't the same unverified risk as async XHR.
    window.setTimeout(probeRelay, 1800);
  }

  probeRelay();

  // hex = the payload as a hex string (already what strToHex(payload)
  // produces), timeoutMs goes on the query string - the request body is
  // JUST the hex text, nothing to parse structurally. The response is the
  // SAME OK/TIMEOUT/ERROR hex envelope udp_send.ps1/tcp_send.ps1 already
  // write (see this file's header) - not JSON (see probeRelay()'s comment
  // on why) - so parseEnvelope() below, already used for the legacy path,
  // parses this response completely unmodified.
  // ip/port (only meaningful for /udp) tell the relay WHICH device this
  // command targets - the SmartTV (192.168.1.202:8472) and the Diffuser
  // (192.168.1.203:8439) are different devices that each only reply to
  // the port they themselves listen on, so the relay keeps one persistent
  // socket per (ip, port) target (see testmode_console.py's ConsolePool)
  // rather than one fixed socket for everything. Omitting them targets
  // whatever the relay process itself was started against.
  function relayPost(path, hex, timeoutMs, ip, port) {
    // Returns {status, replies} on success, or null on any transport
    // failure - null means "caller should fall back to the legacy path".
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

  // This .hta's own folder, so script paths work no matter what the
  // process's current directory happens to be (double-click, shortcut,
  // "Run as administrator", ...).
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
    // Win32/CreateProcess argument quoting (what WshShell.Exec and
    // powershell.exe's own argv both expect) - wrap in quotes, escape any
    // embedded quote as \" . Our payloads are protocol strings (hex,
    // letters, #/@/!) that never legitimately contain a quote, but the
    // raw-command box is free text, so this is a real (if unlikely) input.
    return '"' + String(s).replace(/"/g, '\\"') + '"';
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
  // Payload bytes go on the command line hex-encoded, never raw - a raw
  // binary payload (any byte 0-255) embedded in a Win32 command line gets
  // silently truncated at the first embedded NUL byte (confirmed live:
  // WshShell.Run's child process invocation fails outright, no output
  // file, no visible error). Any opcode whose payload happens to contain
  // a zero byte anywhere - extremely common: a colour channel of 0, an
  // id/value of 0, a disabled flag, mode 0, etc. - silently never reached
  // the wire under the old raw-string param. Hex is command-line-safe by
  // construction (only 0-9a-f), so this sidesteps the whole bug class
  // instead of trying to escape around it (see udp_send.ps1/tcp_send.ps1's
  // matching -PayloadHex decode side).
  function strToHex(s) {
    var out = '';
    for (var i = 0; i < s.length; i++) out += hex2(s.charCodeAt(i));
    return out;
  }

  var seqCounter = 0;
  function uniqueName() {
    seqCounter++;
    return 'out_' + new Date().getTime().toString(36) + '_' + seqCounter + '_' + Math.floor(Math.random() * 46656).toString(36);
  }

  function readAndDelete(path) {
    var text = '';
    try {
      var stream = fso.OpenTextFile(path, 1, false, 0); // ForReading, ASCII
      text = stream.ReadAll();
      stream.Close();
    } catch (e) { /* best effort */ }
    try { fso.DeleteFile(path, true); } catch (e2) { /* best effort */ }
    return text;
  }

  // Runs one command line completely hidden (no console flash - see this
  // file's header) and polls the filesystem for its result file instead of
  // reading a stdout pipe. hardTimeoutMs is a last-resort ceiling
  // independent of whatever timeout the .ps1 script itself was told to
  // use, in case PowerShell never starts (missing install, AV
  // interference, policy prompt, ...) - Run() gives no process handle to
  // kill in that case, so this just stops waiting and reports an error;
  // the .ps1's own -TimeoutMs/-MaxTimeoutMs bound is what actually keeps
  // that from happening in practice.
  function runHiddenAsync(cmdLine, outFile, hardTimeoutMs, onDone) {
    try {
      shell.Run(cmdLine, 0, false);
    } catch (e) {
      onDone({ ok: false, message: 'launch failed: ' + e.message });
      return;
    }
    var startedAt = new Date().getTime();
    var timer = window.setInterval(function () {
      if (fso.FileExists(outFile)) {
        window.clearInterval(timer);
        onDone({ ok: true, stdout: readAndDelete(outFile) });
        return;
      }
      if (new Date().getTime() - startedAt > hardTimeoutMs) {
        window.clearInterval(timer);
        onDone({ ok: false, message: 'powershell did not finish within ' + hardTimeoutMs + 'ms (hard ceiling)' });
      }
    }, 50);
  }

  function parseEnvelope(stdout) {
    var lines = (stdout || '').replace(/\r\n/g, '\n').split('\n');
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
    return { status: 'ERROR', message: 'unrecognised script output: ' + (stdout || '').slice(0, 200), replies: [] };
  }

  function sendUdp(ip, port, payload, timeoutMs, cb) {
    if (relayState === 'available') {
      var result = relayPost('/udp', strToHex(payload), timeoutMs, ip, port);
      if (result) { cb(result); return; }
      // relay call itself failed (not a device TIMEOUT/ERROR, which still
      // comes back as a result above) - fall through to the legacy path.
    }
    sendUdpLegacy(ip, port, payload, timeoutMs, cb);
  }

  function sendUdpLegacy(ip, port, payload, timeoutMs, cb) {
    var script = RES_DIR + '\\udp_send.ps1';
    var outFile = RES_DIR + '\\' + uniqueName() + '.txt';
    var maxTimeout = Math.max(timeoutMs * 4, 6000);
    var cmd = 'powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -WindowStyle Hidden -File ' + q(script) +
      ' -IP ' + q(ip) + ' -Port ' + parseInt(port, 10) + ' -PayloadHex ' + q(strToHex(payload)) +
      ' -TimeoutMs ' + parseInt(timeoutMs, 10) + ' -MaxTimeoutMs ' + maxTimeout + ' -OutFile ' + q(outFile);
    runHiddenAsync(cmd, outFile, maxTimeout + 4000, function (res) {
      if (!res.ok) { cb({ status: 'ERROR', message: res.message, replies: [] }); return; }
      cb(parseEnvelope(res.stdout));
    });
  }

  function sendTcp(ip, port, payload, timeoutMs, cb) {
    if (relayState === 'available') {
      var result = relayPost('/tcp', strToHex(payload), timeoutMs);
      if (result) { cb(result); return; }
    }
    sendTcpLegacy(ip, port, payload, timeoutMs, cb);
  }

  function sendTcpLegacy(ip, port, payload, timeoutMs, cb) {
    var script = RES_DIR + '\\tcp_send.ps1';
    var outFile = RES_DIR + '\\' + uniqueName() + '.txt';
    // Same idle-timeout/hard-cap split as sendUdp() - see tcp_send.ps1's
    // header. maxTimeout must reach this watchdog too, or a genuinely long
    // multi-chunk console reply that the .ps1 is correctly still waiting
    // on would get reported as an error here before it ever finishes.
    var maxTimeout = Math.max(timeoutMs * 4, 6000);
    var cmd = 'powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -WindowStyle Hidden -File ' + q(script) +
      ' -IP ' + q(ip) + ' -Port ' + parseInt(port, 10) + ' -PayloadHex ' + q(strToHex(payload)) +
      ' -TimeoutMs ' + parseInt(timeoutMs, 10) + ' -MaxTimeoutMs ' + maxTimeout + ' -OutFile ' + q(outFile);
    runHiddenAsync(cmd, outFile, maxTimeout + 4000, function (res) {
      if (!res.ok) { cb({ status: 'ERROR', message: res.message, replies: [] }); return; }
      cb(parseEnvelope(res.stdout));
    });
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
    writeTextFile: writeTextFile, ensureFolder: ensureFolder, openInNotepad: openInNotepad
  };
})();
