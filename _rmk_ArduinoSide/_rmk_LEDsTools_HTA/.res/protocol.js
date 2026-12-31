/* protocol.js - binary v1 frame engine for LEDsTools.hta (00_PLAN.md Phase 6
 * follow-up work). Adapted from the frozen TestMode_APP_HTA's protocol.js:
 * same device registry / log bus / keep-alive / send() call shape (still
 * {transport, ackKind, entries:[{raw,desc}]}, so ui.js and the sheet/result
 * wiring barely change), but the actual wire format is now the binary v1
 * frame (MAGIC/FLAGS/SEQ/OPCODE/payload/CRC8, see 01_PROTOCOL.md) instead
 * of the old ASCII "#SS<cmd>" envelope. Byte payloads are plain JS strings
 * where charCodeAt(i) is wire byte i - matches Proto's own pack/unpack
 * contract (protocol_opcodes.js, generated) and Net.sendUdp()'s.
 *
 * ACK vs TELEM classification mirrors rmk_testmode.py's _print_received()
 * exactly: by the frame's own FLAGS bits (IS_ACK first, then IS_TELEMETRY,
 * else CMD/reply) - not by opcode number ranges or anything guessed.
 *
 * File: protocol.js
 * Description: The v1 binary frame engine - device registry, sequence
 *              numbering, the activity log bus, keep-alive, frame
 *              build/parse/CRC8, best-effort payload decoding via the
 *              generated Proto.unpackXxx() codec, and the single send()
 *              entry point every UI action goes through (UDP framed
 *              commands or a raw Telnet console line).
 * Author: FuzzBC
 * Date: 2026-08-27
 */

var Engine = (function () {                                             // IIFE module exposing the protocol engine on window.Engine
  'use strict';

  /**
   * Repeats a character n times.
   * @param {string} ch - the character (or string) to repeat.
   * @param {number} n - how many times to repeat it.
   * @returns {string} the repeated string.
   */
  function repeatChar(ch, n) { var s = ''; for (var i = 0; i < n; i++) s += ch; return s; } // build up the string one repetition at a time
  /**
   * Zero-pads a number to 2 digits.
   * @param {number|string} n - the value to pad.
   * @returns {string} the zero-padded 2-character string.
   */
  function pad2(n) { n = String(n); return n.length < 2 ? '0' + n : n; } // left-pad a single digit with a zero
  /**
   * Formats the current date/time as a string.
   * @returns {string} "YYYY-MM-DD HH:MM:SS" for the current local time.
   */
  function nowStamp() {
    var d = new Date();                                                 // current local time
    return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate()) + ' ' + // date portion, month is 0-based so +1
      pad2(d.getHours()) + ':' + pad2(d.getMinutes()) + ':' + pad2(d.getSeconds()); // time portion
  }
  /**
   * Formats minutes as "Xh Ym".
   * @param {number} total - total minutes.
   * @returns {string} the formatted duration string.
   */
  function fmtDurationMin(total) {
    var h = Math.floor(total / 60), m = total % 60;                    // split into whole hours and remaining minutes
    return h + 'h ' + m + 'm';                                          // format as "Xh Ym"
  }
  // Every console command opens a brand-new one-shot TCP connection
  // (tcp_send.ps1 connects, sends the line, reads the reply, closes) - and
  // the Diffuser's Telnet server sends its full connect banner (IP/MAC/
  // Signal/Uptime/Mode/Strip + a COMMANDS list via cmdHelp()) to any
  // freshly-accepted client before it even looks at what was sent. Sending
  // "?" (cmdHelp() again) on top of that reads back as the command list
  // twice - not a bug in the reply itself, just banner noise from every
  // single command going through a fresh session instead of one shared
  // one. Strips a leading banner block by finding the line that's PURELY
  // box-drawing dashes (cmdHelp()'s closing rule, dbgPrintln('---...---')
  // with nothing else on it - the only such pure-dash line anywhere in the
  // banner+help text, since the opening rule and the "COMMANDS" header rule
  // both have real text mixed into them) and dropping everything through
  // that line, keeping only the actual command's own reply.
  /**
   * Strips a Telnet connect banner from reply text.
   * @param {string} text - the raw reply text, possibly prefixed with a connect banner.
   * @returns {string} the text with any leading banner block removed.
   */
  function stripConnectBanner(text) {
    if (!text || text.charAt(0) !== '─') return text;                  // no banner present - nothing to strip
    var lines = text.split('\n');                                      // split into lines to search for the closing rule
    for (var i = 1; i < lines.length; i++) {                           // walk every line after the opening rule
      if (/^─+$/.test(lines[i])) {                                     // found the pure-dash closing rule line
        return lines.slice(i + 1).join('\n').replace(/^\n+/, '');     // keep only what follows it, trimming any leading blank lines
      }
    }
    return text;                                                        // no closing rule found - return unmodified (defensive)
  }
  /**
   * Formats a byte as 2-digit uppercase hex.
   * @param {number} b - the byte value (masked to [0,255]).
   * @returns {string} zero-padded 2-character uppercase hex string.
   */
  function hex2(b) { var s = (b & 0xFF).toString(16).toUpperCase(); return s.length < 2 ? '0' + s : s; } // pad a single hex digit with a leading zero
  /**
   * Converts a byte-string to a hex string.
   * @param {string} byteStr - a byte-string (charCodeAt(i) is byte i).
   * @returns {string} the hex-encoded representation.
   */
  function toHex(byteStr) {
    var out = '';                                                       // accumulates the hex string
    for (var i = 0; i < byteStr.length; i++) out += hex2(byteStr.charCodeAt(i)); // hex-encode each byte
    return out;                                                         // hand back the complete hex string
  }
  // GENERATED_NAME -> PascalCase, matches gen_protocol.py's pascal() exactly -
  // used to look up Proto['pack'+name]/Proto['unpack'+name] for any opcode.
  /**
   * Converts a GENERATED_NAME to PascalCase for Proto lookup.
   * @param {string} name - the opcode's UPPER_SNAKE_CASE name.
   * @returns {string} the PascalCase form (e.g. "LedSetColor").
   */
  function pascal(name) {
    var parts = name.split('_'), out = '';                             // split on underscores, accumulate the PascalCase result
    for (var i = 0; i < parts.length; i++) {                            // walk every underscore-separated part
      var p = parts[i];                                                 // this part's raw text
      out += p.length ? (p.charAt(0).toUpperCase() + p.slice(1).toLowerCase()) : ''; // capitalise first letter, lowercase the rest
    }
    return out;                                                         // hand back the assembled PascalCase name
  }

  /* ============================================================ state */
  var devices = {                                                       // device key -> connection defaults, consumed throughout this module
    diffuser: { name: 'Diffuser', ip: '192.168.1.203', udpPort: 8439, telnetPort: 23, timeoutMs: 1500, hasConsole: false },
    smarttv: { name: 'SmartTV', ip: '192.168.1.202', udpPort: 8472, telnetPort: 23, timeoutMs: 1500, hasConsole: true }
  };

  var seq = 0;                                                          // rolling sequence number, shared across every device/opcode
  /**
   * Returns the next wrapping sequence number.
   * @returns {number} the next sequence number, wrapping at 256.
   */
  function nextSeq() { seq = (seq + 1) % 256; return seq; }            // advance and wrap the shared sequence counter

  /* ============================================================ log bus */
  var logLines = [];                                                    // every logged line, in order, for saveLog()
  var logListeners = [];                                                // subscriber callbacks notified on every new log line
  /**
   * Registers a log line listener.
   * @param {Function} fn - called with {ts, tag, cls, text} for every new log line.
   * @returns {void}
   */
  function subscribeLog(fn) { logListeners.push(fn); }                 // add this listener to the notification list
  /**
   * Appends a timestamped log line, notifies listeners.
   * @param {string} tag - short source tag (e.g. 'DIF', 'TV', 'SYS').
   * @param {string} cls - CSS class hint for styling this line (e.g. 'send', 'recv', 'err').
   * @param {string} text - the log message text.
   * @returns {void}
   */
  function logAppend(tag, cls, text) {
    var ts = nowStamp();                                                // timestamp for this line
    var line = { ts: ts, tag: tag, cls: cls, text: text };             // structured line object, passed to listeners
    logLines.push('[' + ts + '] [' + tag + '] ' + text);               // flat text form, for saveLog()
    // NOTE: durable auto-logging (Net.appendAutoLog) is NOT hooked here -
    // this only ever sees device UDP/TCP command/reply traffic. It's hooked
    // once, in ui.js's recordActivityLine() instead, which is the one point
    // this feed (via subscribeLog below), compiler/flash output, and the
    // live Telnet/Serial monitor console all funnel through exactly once -
    // hooking both would double-log this feed's own lines.
    for (var i = 0; i < logListeners.length; i++) logListeners[i](line); // notify every subscriber
  }
  /**
   * Appends a SYS-tagged log line.
   * @param {string} text - the log message text.
   * @returns {void}
   */
  function logSys(text) { logAppend('SYS', 'sys', text); }             // convenience wrapper for internal/system messages

  /**
   * Writes the full log to a file and opens it.
   * @returns {string|null} the saved file's path on success, or null if there was nothing to save or the write failed.
   */
  function saveLog() {
    if (!logLines.length) { logSys('No log entries to save'); return null; } // nothing logged yet - nothing to save
    var header = repeatChar('=', 66) + '\r\nFuZz LEDs Tools (rmk) log - saved ' + nowStamp() + '\r\n' + // banner line + save timestamp
      'Diffuser default: ' + devices.diffuser.ip + ':' + devices.diffuser.udpPort + ' (udp, v1 binary) / :' + devices.diffuser.telnetPort + ' (telnet)\r\n' + // diffuser connection defaults
      'SmartTV  default: ' + devices.smarttv.ip + ':' + devices.smarttv.udpPort + ' (udp, v1 binary) / :' + devices.smarttv.telnetPort + ' (telnet)\r\n' + // smarttv connection defaults
      repeatChar('=', 66) + '\r\n';                                    // closing banner line
    var text = header + logLines.join('\r\n') + '\r\n';                // full file content: header + every logged line
    var fname = 'LEDsTools-rmk-' + nowStamp().replace(/[: ]/g, '-') + '.log'; // filesystem-safe filename from the current timestamp
    var path = Net.baseDir + '\\' + fname;                              // save next to the HTA itself
    try {                                                                // the write/open can fail (permissions, disk full)
      Net.writeTextFile(path, text);                                    // write the file
      logSys('Log saved to: ' + path);                                  // confirm in the log itself
      Net.openInNotepad(path);                                          // open it for immediate viewing
      return path;                                                      // report the saved path
    } catch (e) {
      logSys('Save failed: ' + e.message);                             // report the failure in the log
      return null;                                                      // report failure to the caller
    }
  }

  /* ---------------------------------------------------------- keep-alive */
  var keepAliveTimer = null;                                            // handle for the recurring keep-alive interval, or null when stopped
  /**
   * Starts periodic keep-alive sends.
   * @param {Function} activeDeviceKeyFn - called to get the currently-active device key ('diffuser'/'smarttv').
   * @param {Function} [onTick] - optional callback fired after each tick's send is dispatched.
   * @returns {void}
   */
  function startKeepAlive(activeDeviceKeyFn, onTick) {
    /**
     * Sends one keep-alive frame to the currently-active device.
     * @returns {void}
     */
    function tick() {
      var dk = activeDeviceKeyFn(), tag = dk === 'diffuser' ? 'DIF' : 'TV'; // resolve the active device and its log tag
      var device = devices[dk];                                         // that device's connection defaults
      var s = nextSeq();                                                 // sequence number for this keep-alive frame
      var frame = buildFrame(Proto.Opcode.KEEPALIVE, s, 0, '');        // KEEPALIVE has no payload and never requests an ACK
      Net.sendUdp(device.ip, device.udpPort, frame, 300, function (result) { // short timeout - keep-alive doesn't need to wait long
        logAppend(tag, 'send', 'keep-alive KEEPALIVE seq=' + s + ' -> ' + (result.status === 'ERROR' ? 'ERROR: ' + result.message : result.status)); // log the outcome
      });
      if (onTick) onTick();                                             // notify the caller this tick fired
    }
    tick();                                                              // fire immediately, don't wait for the first interval
    keepAliveTimer = window.setInterval(tick, 5000);                   // then repeat every 5 seconds
  }
  /**
   * Clears the keep-alive interval.
   * @returns {void}
   */
  function stopKeepAlive() { window.clearInterval(keepAliveTimer); }   // cancel the recurring timer

  /* ============================================================ framing */
  // See 01_PROTOCOL.md SS1: MAGIC(1) FLAGS(1) SEQ(1) OPCODE(1) payload(0-247) CRC8(1).
  /**
   * Builds a binary v1 frame with CRC8.
   * @param {number} opcode - the opcode byte.
   * @param {number} seqNum - sequence number for this frame.
   * @param {number} flags - frame flags byte.
   * @param {string} payload - the byte-string payload (may be empty).
   * @returns {string} the complete framed byte-string, including CRC8.
   */
  function buildFrame(opcode, seqNum, flags, payload) {
    payload = payload || '';                                            // default to no payload
    var body = String.fromCharCode(Proto.FRAME_MAGIC) + String.fromCharCode(flags & 0xFF) + // magic byte, flags byte
      String.fromCharCode(seqNum & 0xFF) + String.fromCharCode(opcode & 0xFF) + payload; // sequence byte, opcode byte, then the payload
    return body + String.fromCharCode(Proto.crc8(body));               // append the CRC8 checksum over the assembled body
  }

  /**
   * Validates and parses a received frame.
   * @param {string} data - the raw received byte-string.
   * @returns {Object} {ok:true, flags, seq, opcode, opcodeName, payload} on success, or {ok:false, reason} on failure.
   */
  function parseFrame(data) {
    if (!data || data.length < Proto.FRAME_OVERHEAD_BYTES) return { ok: false, reason: 'too short (' + (data ? data.length : 0) + ' bytes)' }; // reject anything shorter than the fixed overhead
    if ((data.charCodeAt(0) & 0xFF) !== Proto.FRAME_MAGIC) return { ok: false, reason: 'bad magic 0x' + hex2(data.charCodeAt(0)) }; // reject a wrong magic byte
    var bodyLen = data.length - 1;                                      // length of header+payload, excluding the trailing CRC byte
    var crcByte = data.charCodeAt(data.length - 1) & 0xFF;             // the received CRC byte
    var crcCalc = Proto.crc8(data.substr(0, bodyLen));                 // recompute the CRC over the header+payload
    if (crcCalc !== crcByte) return { ok: false, reason: 'CRC mismatch' }; // reject a checksum mismatch (corrupted frame)
    var flags = data.charCodeAt(1) & 0xFF, sq = data.charCodeAt(2) & 0xFF, opcode = data.charCodeAt(3) & 0xFF; // decode the fixed header fields
    var payload = data.substr(4, bodyLen - 4);                         // everything after the 4-byte header
    return { ok: true, flags: flags, seq: sq, opcode: opcode, opcodeName: Proto.OPCODE_NAMES[opcode] || ('0x' + hex2(opcode) + ' (unknown)'), payload: payload }; // decoded frame, with a human-readable opcode name
  }

  /* ==================================================== payload decode */
  // LOG's `text` field is type "str" in protocol_table.json (variable-
  // length, consumes the rest of the payload) - same as "raw" fields, the
  // generator deliberately skips codegen for it (see gen_protocol.py's
  // is_fixed()). Hand-decoded here the same way DeviceLink.handleLog()
  // does on the Android side: level(u8) + source(u8) + text(rest, UTF-8-
  // compatible byte-for-byte since payload is a Latin-1 byte-string).
  var LOG_LEVEL_NAMES = { 0: 'ERROR', 1: 'WARN', 2: 'INFO', 3: 'DEBUG', 4: 'SECTION', 5: 'GAP' }; // LOG payload's level(u8) -> display name
  var LOG_SOURCE_NAMES = { 0: 'SYS', 1: 'NET', 2: 'RTC', 3: 'EE', 4: 'APP', 5: 'LED', 6: 'TV', 7: 'MOTION', // LOG payload's source(u8) -> display name
    8: 'LUX', 9: 'DIF', 10: 'UDPRAW', 11: 'AMBIENT', 12: 'BME', 13: 'TASK', 14: 'HB', 15: 'TEST' };

  // Best-effort decode using the generated fixed-layout unpackXxx()
  // functions, falling back to raw hex for "raw"/variable opcodes - exact
  // same dispatch rmk_testmode.py's describe_payload() uses.
  /**
   * Decodes a payload via the generated unpack functions.
   * @param {number} opcode - the frame's opcode byte.
   * @param {string} payload - the raw payload byte-string.
   * @returns {{text:string, fields:Object|null, resultCode?:number}} a human-readable summary and, where decodable, the structured fields.
   */
  function decodePayload(opcode, payload) {
    var name = Proto.OPCODE_NAMES[opcode];                             // this opcode's name, if recognised
    if (name == null) return { text: toHex(payload) || '(empty)', fields: null }; // unrecognised opcode - just show raw hex
    if (opcode === Proto.Opcode.ACK) {                                  // ACK gets special-cased handling (result code + optional version-mismatch extra)
      if (!payload.length) return { text: '(empty)', fields: null };   // malformed ACK with no payload at all
      var result = payload.charCodeAt(0) & 0xFF;                       // the AckResult byte
      var extra = '';                                                   // extra detail text, only populated for VERSION_MISMATCH
      if (result === Proto.AckResult.VERSION_MISMATCH && payload.length >= 2) extra = ' max_supported_version=' + (payload.charCodeAt(1) & 0xFF); // VERSION_MISMATCH carries an extra byte
      return { text: 'result=' + (Proto.ACK_RESULT_NAMES[result] || '?') + '(' + result + ')' + extra, fields: { result: result }, resultCode: result }; // human-readable summary plus the raw result code
    }
    if (opcode === Proto.Opcode.LOG) {                                  // LOG gets special-cased handling (hand-decoded, variable-length text field)
      if (payload.length < 2) return { text: '(malformed - too short)', fields: null }; // need at least level+source bytes
      var level = payload.charCodeAt(0) & 0xFF, source = payload.charCodeAt(1) & 0xFF; // fixed leading fields
      var text = payload.substr(2);                                     // the rest of the payload is the log text
      var fields = { level: LOG_LEVEL_NAMES[level] || level, source: LOG_SOURCE_NAMES[source] || source, text: text }; // decoded structured fields
      return { text: '[' + fields.level + '] [' + fields.source + '] ' + text, fields: fields }; // human-readable summary
    }
    var fn = Proto['unpack' + pascal(name)];                           // look up the generated unpack function by opcode name
    if (!fn) return { text: payload.length ? toHex(payload) : '(no payload / raw codec - see protocol_table.json)', fields: null }; // no generated codec (raw/variable opcode) - fall back to hex
    try {                                                                // the generated unpack function could throw on malformed data
      var fields = fn(payload);                                         // decode via the generated codec
      var parts = [];                                                   // "key=value" fragments, assembled into the summary text
      for (var k in fields) if (fields.hasOwnProperty(k)) parts.push(k + '=' + fieldToStr(fields[k])); // format every decoded field
      return { text: '{' + parts.join(', ') + '}', fields: fields };   // human-readable summary plus the structured fields
    } catch (e) {
      return { text: 'decode error (' + e.message + ') raw=' + toHex(payload), fields: null }; // decode failed - report the error alongside the raw bytes
    }
  }
  /**
   * Formats a decoded field value for display.
   * @param {*} v - the field value (string or number).
   * @returns {string} a quoted string for short printable strings, hex-wrapped for others, or the plain string form for non-strings.
   */
  function fieldToStr(v) {
    if (typeof v === 'string') return v.length <= 16 && !/[^\x20-\x7e]/.test(v) ? "'" + v + "'" : '<' + toHex(v) + '>'; // short printable ASCII gets quoted, anything else gets hex-encoded
    return String(v);                                                   // numbers (and anything else) just stringify directly
  }

  /**
   * Builds a human-readable frame description.
   * @param {Object} parsed - the result of parseFrame().
   * @returns {string} a one-line description, or a MALFORMED note if parsing failed.
   */
  function describeFrame(parsed) {
    if (!parsed.ok) return 'MALFORMED (' + parsed.reason + ')';        // parseFrame() itself failed - report why
    var tag = (parsed.flags & Proto.Flag.IS_ACK) ? 'ACK' : ((parsed.flags & Proto.Flag.IS_TELEMETRY) ? 'TELEM' : 'CMD'); // classify by the frame's own flag bits
    var d = decodePayload(parsed.opcode, parsed.payload);              // decode the payload for display
    return '[' + tag + '] ' + parsed.opcodeName + ' seq=' + parsed.seq + '  ' + d.text; // assemble the full one-line description
  }

  /* ---------------------------------------------------------------- send */
  // The one entry point every UI action goes through. spec.opcode is an
  // OPCODE NAME (string, e.g. 'LED_SET_COLOR'); spec.build(vals) returns a
  // byte-string payload (or '' for no-payload opcodes). Callback shape kept
  // identical to the ASCII-era engine - {transport:'udp', ackKind,
  // entries:[{raw,desc}]} or {transport:'console', ackKind, text} - so
  // ui.js/result-view.js's wiring barely needed to change.
  /**
   * Sends a command over UDP/TCP and classifies the reply.
   * @param {string} deviceKey - 'diffuser' or 'smarttv'.
   * @param {Object} spec - the command spec (opcode/transport/ack/timeout_ms/...).
   * @param {string} payload - the byte-string payload to send (already built by the caller).
   * @param {Object} sentVals - the raw form values used to build the payload (currently unused here, passed through by callers for result rendering).
   * @param {Function} cb - called with the classified result ({transport, ackKind, entries} or {transport, ackKind, text}).
   * @returns {void}
   */
  function send(deviceKey, spec, payload, sentVals, cb) {
    var device = devices[deviceKey];                                    // target device's connection defaults
    var tag = deviceKey === 'diffuser' ? 'DIF' : 'TV';                 // short log tag for this device

    if (spec.transport === 'console') {                                 // this command goes over the Telnet console, not framed UDP
      logAppend(tag, 'send', 'TCP > ' + device.ip + ' ' + payload);    // log the outgoing line
      Net.sendTcp(device.ip, device.telnetPort, payload, (spec.timeout_ms || device.timeoutMs) + 300, function (result) { // small extra buffer over the base timeout
        if (result.status === 'OK') {                                   // got a reply
          var text = stripConnectBanner(result.replies[0] || '');      // strip any leading connect banner from the raw reply
          logAppend(tag, 'recv', 'TCP < ' + (text || '(empty)'));      // log the (possibly empty) reply
          cb({ transport: 'console', ackKind: text ? 'ok' : 'timeout', text: text }); // classify an empty reply as a timeout-like outcome
        } else {                                                        // TIMEOUT or ERROR from the relay
          logAppend(tag, 'err', 'TCP < ' + result.status + (result.message ? (': ' + result.message) : '')); // log the failure
          cb({ transport: 'console', ackKind: result.status === 'TIMEOUT' ? 'timeout' : 'error', text: result.message || '' }); // classify and report
        }
      });
      return;                                                           // console path is fully handled above
    }

    var opcode = Proto.Opcode[spec.opcode];                            // resolve the opcode constant from its name
    var wantAck = spec.ack !== false;                                  // ACK is requested unless the spec explicitly opts out
    var s = nextSeq();                                                  // sequence number for this frame
    var flags = wantAck ? Proto.Flag.ACK_REQ : 0;                      // set the ACK_REQ flag only if an ACK is expected
    var frame = buildFrame(opcode, s, flags, payload || '');           // assemble the complete frame
    var timeoutMs = spec.timeout_ms || device.timeoutMs;               // per-command override, or the device's default

    logAppend(tag, 'send', 'UDP > ' + device.ip + ' [' + spec.opcode + '] seq=' + s + (payload ? ('  ' + toHex(payload)) : '')); // log the outgoing frame
    Net.sendUdp(device.ip, device.udpPort, frame, timeoutMs, function (result) {
      if (result.status === 'TIMEOUT') {                                // no reply arrived in time
        logAppend(tag, 'err', 'UDP < timeout (' + timeoutMs + 'ms)');  // log the timeout
        cb({ transport: 'udp', ackKind: 'timeout', entries: [] });     // report timeout with no entries
        return;                                                         // done
      }
      if (result.status === 'ERROR') {                                  // transport-level failure (relay unavailable, etc.)
        logAppend(tag, 'err', 'UDP < ERROR: ' + result.message);       // log the error
        cb({ transport: 'udp', ackKind: 'error', entries: [] });       // report error with no entries
        return;                                                         // done
      }
      var replies = result.replies;                                    // every reply datagram the relay collected
      var entries = [], ackKind = wantAck ? 'unknown' : 'sent';        // decoded non-ACK replies, and the classified ACK outcome
      for (var i = 0; i < replies.length; i++) {                        // walk every reply datagram
        var parsed = parseFrame(replies[i]);                            // validate and decode this reply's frame
        logAppend(tag, 'recv', 'UDP < ' + describeFrame(parsed));      // log a human-readable description of it
        if (!parsed.ok) continue;                                       // malformed frame - already logged, skip further processing
        if ((parsed.flags & Proto.Flag.IS_ACK) && parsed.seq === s) {  // this is the ACK for the command we just sent
          var d = decodePayload(parsed.opcode, parsed.payload);        // decode the ACK payload for its result code
          ackKind = d.resultCode != null ? (Proto.ACK_RESULT_NAMES[d.resultCode] || 'unknown').toLowerCase() : 'ok'; // classify by the named result, or 'ok' if no result code
          continue; // the ack itself isn't a result entry, same as the ASCII-era engine # don't also add the ACK as a regular reply entry
        }
        entries.push({ raw: replies[i], parsed: parsed, desc: describeFrame(parsed) }); // record every other reply (telemetry/unsolicited) as a result entry
      }
      cb({ transport: 'udp', ackKind: ackKind, entries: entries });     // report the classified ACK outcome plus every non-ACK reply
    });
  }

  return {                                                              // public module surface
    devices: devices, nextSeq: nextSeq,
    logLines: logLines, subscribeLog: subscribeLog, logAppend: logAppend, logSys: logSys, saveLog: saveLog,
    startKeepAlive: startKeepAlive, stopKeepAlive: stopKeepAlive,
    buildFrame: buildFrame, parseFrame: parseFrame, decodePayload: decodePayload, describeFrame: describeFrame,
    toHex: toHex, pascal: pascal, fmtDurationMin: fmtDurationMin, send: send
  };
})();
