/* result-view.js - "what came back" renderer for LEDsTools.hta (00_PLAN.md
 * Phase 6 follow-up). Rewritten against decoded binary TELEM_* frames
 * instead of ASCII reply strings - entries[i] is now
 * {raw, parsed:{opcode,opcodeName,flags,seq,payload}, desc}, decoded via
 * Engine.decodePayload()/Proto.unpackXxx(). Category colours are plain CSS
 * classes (mshta's Trident engine has zero support for CSS custom
 * properties, so a var() reference set from script would silently fail).
 * Call ResultView.render(container, spec, sendResult, sentVals).
 *
 * File: result-view.js
 * Description: Renders whatever came back from a command send: the
 *              ACK-result banner, opcode-specific views (colour-sync
 *              swatches, EEPROM settings table, diffuser status/history),
 *              generic decoded-field cards, and a dedicated LOG-dump view
 *              with per-level colouring. render() is the single entry
 *              point ui.js calls after every send.
 * Author: FuzzBC
 * Date: 2026-08-27
 */

var ResultView = (function () {                                         // IIFE module exposing the result renderer on window.ResultView
  'use strict';

  /**
   * Creates a DOM element with an optional class and text content.
   * @param {string} tag - element tag name.
   * @param {string} [cls] - CSS class name to assign.
   * @param {string} [text] - text content to set.
   * @returns {HTMLElement} the created element.
   */
  function el(tag, cls, text) { var e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; } // create, class, text, return
  /**
   * Removes all children of a node.
   * @param {Node} node - the node to clear.
   * @returns {void}
   */
  function clear(node) { while (node.firstChild) node.removeChild(node.firstChild); } // repeatedly remove the first child until none remain

  var ACK_INFO = {                                                      // ack-kind -> [icon, headline, meaning] shown in the banner
    ok: ['✓', 'OK', 'Command accepted.'],
    clamped: ['△', 'CLAMPED', 'Accepted, but the value was out of range and got clamped.'],
    rejected: ['✕', 'REJECTED', 'Command was rejected - nothing changed.'],
    blocked: ['⛔', 'BLOCKED', "Blocked by the device's current state."],
    locked: ['⚿', 'LOCKED', 'That setting is locked.'],
    unreachable: ['⚠', 'UNREACHABLE', 'Target device (e.g. relayed Diffuser) did not answer.'],
    unsupported: ['–', 'UNSUPPORTED', 'Not supported by this firmware build.'],
    unauthorized: ['⚿', 'UNAUTHORIZED', 'Not authorized.'],
    version_mismatch: ['≠', 'VERSION MISMATCH', 'Protocol version not supported by this firmware.'],
    timeout: ['…', 'TIMEOUT', 'No reply within the timeout window.'],
    error: ['✕', 'ERROR', 'The send itself failed.'],
    sent: ['➤', 'SENT', 'Sent - this opcode has ack=NONE, no ack envelope expected.'],
    unknown: ['?', 'NO ACK', 'No matching ACK frame came back.']
  };

  /**
   * Renders the ack-result banner.
   * @param {HTMLElement} container - where to append the banner.
   * @param {string} kind - key into ACK_INFO (falls back to 'unknown').
   * @returns {string} the kind that was actually rendered.
   */
  function ackBanner(container, kind) {
    var info = ACK_INFO[kind] || ACK_INFO.unknown;                     // fall back to the generic "no ack" info if unrecognised
    var banner = el('div', 'res-ack'); banner.setAttribute('data-kind', kind); // banner element, tagged with its kind for CSS/debugging
    banner.appendChild(el('span', 'res-ack-icon', info[0]));           // icon glyph
    var col = el('div', 'res-ack-col');                                 // holds the headline + meaning text
    col.appendChild(el('div', 'res-ack-head', info[1]));               // headline (e.g. "OK", "BLOCKED")
    if (info[2]) col.appendChild(el('div', 'res-ack-meaning', info[2])); // optional meaning/explanation text
    banner.appendChild(col);
    container.appendChild(banner);
    return kind;                                                        // hand back the kind actually rendered
  }

  /**
   * Renders a row of color swatches.
   * @param {HTMLElement} container - where to append the row.
   * @param {Array<[string,string]>} pairs - [label, hexColor] pairs.
   * @returns {void}
   */
  function swatches(container, pairs) {
    var row = el('div', 'res-swatches');                                // holds every swatch item
    pairs.forEach(function (pair) {                                     // walk every [label, hex] pair
      var item = el('div', 'res-swatch');                               // one swatch's container
      var box = el('div', 'res-swatch-box'); box.style.background = '#' + (pair[1] || 'FFFFFF'); // the colour block itself, defaulting to white
      item.appendChild(box);
      item.appendChild(el('div', 'res-swatch-cap', pair[0] + '  #' + (pair[1] || 'FFFFFF'))); // caption: label + hex value
      row.appendChild(item);
    });
    container.appendChild(row);
  }

  var _eeByIdx = null;                                                  // lazily-built cache, populated on first use
  /**
   * Builds/caches EE_SETTINGS_TABLE lookup by index.
   * @returns {Object.<number, Array>} setting id -> its EE_SETTINGS_TABLE row.
   */
  function eeByIdx() {
    if (!_eeByIdx) { _eeByIdx = {}; EE_SETTINGS_TABLE.forEach(function (row) { _eeByIdx[row[0]] = row; }); } // build the index once, on first call
    return _eeByIdx;                                                    // return the (possibly just-built) cache
  }
  /**
   * Formats a settings value's display tag.
   * @param {number} idx - the setting id.
   * @param {number} val - the setting's current raw value.
   * @returns {string|null} a human-readable tag (ON/OFF, option label, or unit suffix), or null if none applies.
   */
  function formatSettingTag(idx, val) {
    var row = eeByIdx()[idx];                                          // this setting's metadata row
    if (!row) return null;                                              // unrecognised setting id - nothing to tag with
    var kind = row[2], label = row[6], options = row[7];               // this row's kind/label/options fields
    if (kind === 'switch') return val ? 'ON' : 'OFF';                  // a boolean switch setting
    if (kind === 'select') return (options && options[val] != null) ? options[val] : null; // an enum setting - look up its option label
    var m = /\(([a-zA-Z]+)\)\s*$/.exec(label || '');                   // a bar/number setting with a trailing "(unit)" in its label
    return m ? (val + ' ' + m[1]) : null;                               // append the extracted unit, if any
  }

  var CAT_CLASS = { TV: 'cat-tv', MOTION: 'cat-motion', OTHER: 'cat-other', HB: 'cat-hb', // settings-table category -> CSS class
    DIFFUSER: 'cat-dif', AMBILIGHT: 'cat-udpraw' };

  // TELEM_SETTINGS_FULL.values is a 50-byte string, array index = setting id.
  /**
   * Renders full EEPROM settings table.
   * @param {HTMLElement} container - where to append the table.
   * @param {string} valuesByteStr - the 50-byte TELEM_SETTINGS_FULL.values byte-string.
   * @returns {void}
   */
  function settingsTable(container, valuesByteStr) {
    var wrap = el('div', 'res-table');                                  // holds the whole table
    wrap.appendChild(el('div', 'res-table-head', 'SMARTTV EEPROM SETTINGS · ' + EE_SETTINGS_TABLE.length + ' RECEIVED')); // table header line
    var byCat = {}, order = [];                                         // group rows by category, preserving first-seen order
    EE_SETTINGS_TABLE.forEach(function (row) {                          // walk every known setting
      var idx = row[0], cat = row[1], val = valuesByteStr.charCodeAt(idx) & 0xFF; // this setting's id, category, and received value
      if (!byCat[cat]) { byCat[cat] = []; order.push(cat); }           // first time seeing this category - start its bucket
      byCat[cat].push([idx, row[6], val]);                             // record [id, label, value] under this category
    });
    order.forEach(function (cat) {                                     // render each category in first-seen order
      var catClass = CAT_CLASS[cat] || 'cat-other';                    // this category's CSS class, defaulting to 'other'
      wrap.appendChild(el('div', 'res-table-cat ' + catClass, cat));   // category header row
      byCat[cat].forEach(function (r) {                                 // render every setting in this category
        var row = el('div', 'res-table-row ' + catClass);              // one setting's row
        row.appendChild(el('div', 'res-table-name', hexb(r[0], 2) + '  ' + r[1])); // "0xNN  Label" name column
        var tag = formatSettingTag(r[0], r[2]);                         // optional human-readable tag for the raw value
        row.appendChild(el('div', 'res-table-val', tag ? (r[2] + '  [' + tag + ']') : String(r[2]))); // value column, with tag if available
        wrap.appendChild(row);
      });
    });
    container.appendChild(wrap);
  }

  // TELEM_COLOR_SYNC's "raw" payload: repeated FILL(0xF0,start,count,r,g,b)
  // or SETN(0xF1,count,{idx,r,g,b}xN) records - matches AppLink.cpp's
  // LK_OP_FILL/LK_OP_SETN (0x01/0x02 was this project's protocol_table.json
  // documentation, stale relative to what the firmware actually sends -
  // see its "unknown op 0x01" style failures before this fix).
  /**
   * Parses TELEM_COLOR_SYNC FILL/SETN records.
   * @param {string} payload - the raw TELEM_COLOR_SYNC payload byte-string.
   * @returns {{pixels:number, fills:number, records:Array}} the decoded record list plus summary counts.
   */
  function parseColorSync(payload) {
    var pos = 0, fills = 0, pixels = 0, records = [];                  // running parse position, fill count, pixel count, decoded records
    /**
     * Reads byte at index.
     * @param {number} i - byte index into payload.
     * @returns {number} the byte value, masked to [0,255].
     */
    function b(i) { return payload.charCodeAt(i) & 0xFF; }             // convenience masked byte-read helper
    while (pos < payload.length) {                                     // walk the payload one record at a time
      var op = b(pos);                                                  // this record's opcode byte
      if (op === 0xF0) {                                                // FILL record: start, count, r, g, b
        if (pos + 6 > payload.length) { records.push({ kind: 'error', text: 'truncated FILL' }); break; } // not enough bytes left for a full FILL
        var start = b(pos + 1), count = b(pos + 2), rr = b(pos + 3), gg = b(pos + 4), bb = b(pos + 5); // decode the fixed FILL fields
        fills++; pixels += count;                                        // tally this fill
        records.push({ kind: 'fill', start: start, end: start + count - 1, count: count, hex: hexb(rr, 2) + hexb(gg, 2) + hexb(bb, 2) }); // record the decoded fill
        pos += 6;                                                        // advance past this fixed-size record
      } else if (op === 0xF1) {                                         // SETN record: count, then count x (idx, r, g, b)
        if (pos + 2 > payload.length) { records.push({ kind: 'error', text: 'truncated SETN' }); break; } // not enough bytes left for even the count byte
        var cnt = b(pos + 1), end = pos + 2 + cnt * 4;                 // declared entry count, and where this record ends
        if (end > payload.length) { records.push({ kind: 'error', text: 'truncated SETN (' + cnt + ' LEDs)' }); break; } // not enough bytes left for the declared entries
        var entries = [];                                                // decoded {idx, hex} entries for this SETN
        for (var k = 0; k < cnt; k++) {                                  // walk every entry
          var ep = pos + 2 + k * 4;                                      // this entry's start offset
          entries.push({ idx: b(ep), hex: hexb(b(ep + 1), 2) + hexb(b(ep + 2), 2) + hexb(b(ep + 3), 2) }); // decode idx + rgb
        }
        pixels += cnt;                                                   // tally these pixels
        records.push({ kind: 'set', count: cnt, entries: entries });   // record the decoded SETN
        pos = end;                                                       // advance past this variable-size record
      } else {                                                           // unrecognised record opcode
        records.push({ kind: 'error', text: 'unknown op 0x' + hexb(op, 2) }); // report the bad opcode
        break;                                                           // can't safely continue parsing past an unknown record shape
      }
    }
    return { pixels: pixels, fills: fills, records: records };         // hand back the full decoded result
  }

  // HB's real left/right colours ride the same SETN record format as any
  // other scattered LED (see AppLink.cpp's flushColorSync() wire-60/61
  // injection - always exactly a 2-entry SETN, never a real LED_TOTAL
  // slot on the app side), so labelling them by name here instead of a
  // bare index makes them recognisable at a glance among the rest. Kept
  // short (fits inside the swatch box itself, not a side caption).
  /**
   * Labels a SETN LED index (HB-L/HB-R/L#).
   * @param {number} idx - the LED index.
   * @returns {string} "HB-L"/"HB-R" for the HB slots, or "L<idx>" otherwise.
   */
  function setnEntryLabel(idx) {
    if (idx === 60) return 'HB-L';                                     // HB's left injected slot
    if (idx === 61) return 'HB-R';                                     // HB's right injected slot
    return 'L' + idx;                                                   // any other LED, labelled by its plain index
  }

  // Which LED_ZONES entry (data.js) idx falls into, HB extended to cover
  // wire index 61 too (LED_ZONES' own HB entry is count=1, the old single-
  // fake-slot convention - see setnEntryLabel() above for why 60/61 are a
  // pair now). Falls back to '?' rather than throwing if LED_ZONES is ever
  // out of sync with the firmware's real zone layout.
  /**
   * Maps LED index to its zone name.
   * @param {number} idx - the LED index.
   * @returns {string} the zone name from LED_ZONES, 'HB' for indices >= 60, or '?' if unmapped.
   */
  function zoneForIndex(idx) {
    if (idx >= 60) return 'HB';                                         // HB's real pixel range extends past LED_ZONES' single logical slot
    for (var i = 0; i < LED_ZONES.length; i++) {                        // walk every declared zone
      var z = LED_ZONES[i];                                             // this zone's [name, start, count, color]
      if (idx >= z[1] && idx < z[1] + z[2]) return z[0];               // idx falls within this zone's range
    }
    return '?';                                                         // no matching zone found - defensive fallback
  }

  /**
   * Renders color-sync swatches grouped by zone.
   * @param {HTMLElement} container - where to append the view.
   * @param {string} payload - the raw TELEM_COLOR_SYNC payload byte-string.
   * @returns {void}
   */
  function colorSyncView(container, payload) {
    if (!payload.length) { container.appendChild(el('div', 'res-line', 'colour sync (empty packet)')); return; } // nothing to show for an empty packet
    var p = parseColorSync(payload);                                    // decode every FILL/SETN record
    container.appendChild(el('div', 'res-list-head', p.pixels + ' LED' + (p.pixels === 1 ? '' : 's') + ' · ' + p.fills + ' fill record' + (p.fills === 1 ? '' : 's'))); // summary line

    // Flatten every record into one {zone, node} swatch list first (a FILL
    // that spans a zone boundary - e.g. COM's tail merged with UCOM(0) into
    // one run - is grouped under its start zone rather than split), then
    // walk it inserting a centred divider each time the zone changes.
    var items = [];                                                     // flattened {zone, node} list, in record order
    p.records.forEach(function (r) {                                    // walk every decoded record
      if (r.kind === 'fill') {                                           // a FILL run
        var item = el('div', 'res-swatch');                             // this fill's swatch item
        var box = el('div', 'res-swatch-box'); box.style.background = '#' + r.hex; // the colour block
        box.appendChild(el('div', 'res-swatch-box-label', 'L' + r.start + '-' + r.end)); // range label overlaid on the box
        item.appendChild(box);
        item.appendChild(el('div', 'res-swatch-cap', '#' + r.hex));    // hex caption below the box
        items.push({ zone: zoneForIndex(r.start), node: item });       // group by the fill's starting zone
      } else if (r.kind === 'set') {                                    // a SETN batch - one item per entry
        r.entries.forEach(function (en) {                               // walk every scattered LED in this batch
          var item = el('div', 'res-swatch');                           // this entry's swatch item
          var box = el('div', 'res-swatch-box'); box.style.background = '#' + en.hex; // the colour block
          box.appendChild(el('div', 'res-swatch-box-label', setnEntryLabel(en.idx))); // HB-L/HB-R/L# label overlaid on the box
          item.appendChild(box);
          item.appendChild(el('div', 'res-swatch-cap', '#' + en.hex)); // hex caption below the box
          items.push({ zone: zoneForIndex(en.idx), node: item });      // group by this entry's zone
        });
      } else {                                                           // a parse error record
        var item = el('div', 'res-swatch');                             // still occupies a slot in the flattened list
        var chip = el('div', 'chip-status', r.text); chip.style.color = '#ff6b6b'; // red error chip instead of a colour swatch
        item.appendChild(chip);
        items.push({ zone: null, node: item });                        // no zone grouping for an error entry
      }
    });

    var row = el('div', 'res-swatches');                               // the final rendered row
    var lastZone;                                                       // tracks the previously-rendered zone, to detect boundaries
    items.forEach(function (it) {                                       // walk the flattened, zone-tagged item list
      if (it.zone !== null && it.zone !== lastZone) {                  // entering a new zone
        row.appendChild(el('div', 'res-swatch-cat', it.zone));         // insert a zone-label divider
        lastZone = it.zone;                                             // remember the new current zone
      }
      row.appendChild(it.node);                                         // append this item's swatch/chip
    });
    container.appendChild(row);
  }

  // TELEM_DIFFUSER_HISTORY's "raw" payload: count(u8) + up to 10x minutes(u16).
  /**
   * Parses refill history minutes array.
   * @param {string} payload - the raw TELEM_DIFFUSER_HISTORY payload byte-string.
   * @returns {number[]} the decoded minutes-per-cycle values, in payload order.
   */
  function parseDiffuserHistory(payload) {
    if (!payload.length) return [];                                    // empty payload - no history entries at all
    var count = payload.charCodeAt(0) & 0xFF, minutes = [], pos = 1;   // declared entry count, decoded values, read position
    while (pos + 2 <= payload.length && minutes.length < count) {      // stop at either the payload's end or the declared count
      minutes.push(((payload.charCodeAt(pos) & 0xFF) << 8) | (payload.charCodeAt(pos + 1) & 0xFF)); // decode one big-endian u16 entry
      pos += 2;                                                          // advance to the next entry
    }
    return minutes;                                                     // hand back every decoded minutes value
  }

  /**
   * Renders refill history list.
   * @param {HTMLElement} container - where to append the view.
   * @param {string} payload - the raw TELEM_DIFFUSER_HISTORY payload byte-string.
   * @returns {void}
   */
  function diffuserHistoryView(container, payload) {
    var minutes = parseDiffuserHistory(payload);                       // decode every recorded cycle's duration
    if (!minutes.length) { container.appendChild(el('div', 'result-empty', 'No refill cycles recorded yet.')); return; } // nothing recorded yet
    var wrap = el('div', 'res-list');                                   // holds the whole list
    wrap.appendChild(el('div', 'res-list-head', minutes.length + ' of 10 cycles')); // summary header line
    var box = el('div', 'res-list-box');                                // holds every history row
    minutes.forEach(function (m, i) { box.appendChild(el('div', 'res-list-line', '#' + (i + 1) + '  ' + Engine.fmtDurationMin(m))); }); // one row per cycle, numbered and formatted
    wrap.appendChild(box);
    container.appendChild(wrap);
  }

  /**
   * Renders diffuser status grid.
   * @param {HTMLElement} container - where to append the view.
   * @param {Object} fields - the decoded TELEM_DIFFUSER_STATUS fields.
   * @returns {void}
   */
  function diffuserStatusView(container, fields) {
    var modeName = DIF_MODE_NAMES[fields.mode] || ('M' + fields.mode); // human-readable mode name, or a raw fallback
    var stripName = DIF_STRIP_NAMES[fields.strip] || ('#' + fields.strip); // human-readable strip-status name, or a raw fallback
    var grid = el('div', 'res-grid');                                   // holds every status cell
    [['mode', 'M' + fields.mode + ' (' + modeName + ')'],               // one [label, value] pair per status field
     ['strip', stripName],
     ['parfum', fields.parfum_min ? fields.parfum_min + ' min' : 'off'],
     ['usage', Engine.fmtDurationMin(fields.usage_min)],
     ['avg cycle', Engine.fmtDurationMin(fields.avg_min)],
     ['refills', fields.refill_count + '/10 (lifetime ' + fields.lifetime_refills + ')']].forEach(function (c) {
      var cell = el('div', 'res-cell');                                 // this field's cell
      cell.appendChild(el('div', 'res-cell-label', c[0]));             // small caps label
      cell.appendChild(el('div', 'res-cell-value', c[1]));             // bold value
      grid.appendChild(cell);
    });
    container.appendChild(grid);
  }

  // Raw Telnet console text (e.g. the connect banner - see Telnet.cpp's
  // dbgPrintf() calls) isn't a structured protocol reply, just free-form
  // lines - this gives it basic terminal-like structure instead of one
  // flat uncolored blob: box-drawing rule lines (----...) get a section-
  // header look, "%-10s: %s"-style "label     : value" lines (IP/MAC/
  // Signal/Uptime/Mode/Strip in the banner, "COMMANDS" entries) get their
  // label/value tinted separately, everything else prints as plain text.
  /**
   * Renders raw console text with basic structure.
   * @param {HTMLElement} container - where to append the view.
   * @param {string} text - the raw console reply text.
   * @returns {void}
   */
  function consoleView(container, text) {
    var box = el('div', 'res-console-box');                            // holds every rendered line
    var lines = String(text || '(empty)').split('\n');                // split into lines, defaulting to a placeholder for empty text
    lines.forEach(function (line) {                                     // walk every line, classifying it as it goes
      if (/─{3,}/.test(line)) {                                         // a box-drawing rule line
        box.appendChild(el('div', 'res-console-rule', line));          // render as a section-header-style rule
        return;
      }
      // "%-10s: %s"-style banner lines only (IP/MAC/Signal/Uptime/Mode/
      // Strip): a single leading token, then the FIRST colon. Deliberately
      // NOT a general "anything : anything" match - cmdHelp()'s command
      // list has lines like "P<min>     Parfum mode: P30 = insist..." where
      // the colon is mid-sentence, not a label separator; requiring the
      // part before it to be one token (no spaces) keeps those as plain text.
      var m = /^(\s*\S+)\s*:\s(.*)$/.exec(line);                       // try to match the "label : value" pattern
      if (m) {                                                          // matched a label/value line
        var row = el('div', 'res-console-line');                        // this line's row
        row.appendChild(el('span', 'res-console-key', m[1] + ' : ')); // tinted label span
        row.appendChild(el('span', 'res-console-val', m[2]));         // tinted value span
        box.appendChild(row);
        return;
      }
      box.appendChild(el('div', 'res-console-line', line));           // plain text line, no special structure
    });
    container.appendChild(box);
  }

  // Curated "OPCODE.field" -> real on/off switch, not just a 0/1-valued
  // enum or count that happens to overlap. There's no bool type in
  // protocol_table.json (everything's u8/u16/i8/bytes/raw) to drive this
  // from schema, so this list is hand-picked from the fields actually
  // known to be plain switches - same reasoning as EE_SETTINGS_TABLE's
  // kind:'switch' rows (data.js) for settings. Deliberately short: an
  // enum like TELEM_STATUS.motion or TELEM_STATUS.ambient reads 0-3, and
  // mislabelling one of those "OFF" would be actively wrong, not just
  // unstyled.
  var ONOFF_FIELDS = {                                                  // "OPCODE.field" -> 1, marking known plain on/off fields
    'TELEM_ENABLE.value': 1, 'TELEM_STATUS.tv': 1, 'TELEM_STATUS.udpraw': 1
  };
  // Same curated idea as ONOFF_FIELDS, for fields with a real name/unit
  // instead of a switch - same lookup tables diffuserStatusView() ("Check
  // status") already uses, so a diffuser status bundled into some OTHER
  // command's reply (e.g. DIFFUSER_PARFUM_START's TELEM_DIFFUSER_STATUS
  // push) reads the same way as when it comes from a dedicated status
  // query, instead of falling back to bare numbers just because it's
  // going through the generic card path.
  // TELEM_LINK.rssi_bucket is actually |RSSI| in dBm (not a small 0-4
  // bucket, despite the field name - see AppLink.cpp::pushLink(): "bucket"
  // describes the internal dirty-check threshold, the wire value is the
  // raw magnitude). Same 4 thresholds pushLink() uses to decide the local
  // "bar" level, reused here purely for display.
  /**
   * Converts RSSI magnitude to bar count.
   * @param {number} mag - |RSSI| in dBm.
   * @returns {number} a 0-4 signal-bar count.
   */
  function wifiBarCount(mag) {
    if (mag === 0) return 0;                                            // no signal at all
    if (mag <= 55) return 4;                                            // strong signal
    if (mag <= 65) return 3;                                            // good signal
    if (mag <= 75) return 2;                                            // weak signal
    return 1;                                                           // very weak signal
  }
  /**
   * Formats RSSI as dBm + bar glyphs.
   * @param {number} mag - |RSSI| in dBm.
   * @returns {string} a human-readable "-NN dBm  ●●○○"-style string.
   */
  function wifiBarsText(mag) {
    if (mag === 0) return 'no signal';                                 // special-case zero as plain text
    var bars = wifiBarCount(mag), s = '';                              // bar count and the glyph string being built
    for (var i = 0; i < 4; i++) s += (i < bars) ? '●' : '○';         // filled dot for each active bar, hollow for the rest
    return '-' + mag + ' dBm  ' + s;                                   // combine the numeric reading with the bar glyphs
  }

  // Bit order matches Globals.h's APP_FAULT_* layout (also DataReceive.
  // FAULT_* on the Android side) - 0x0001..0x0080, low bit first.
  var FAULT_BIT_NAMES = ['WIFI', 'NTP', 'EEPROM', 'BME', 'DIF_NORESP', 'DIF_NOWATER', 'EEPROM_BOOT', 'MQTT']; // bit index -> fault name, matching the firmware's bit layout
  /**
   * Formats fault bitmask as names.
   * @param {number} mask - the TELEM_FAULTS.mask bitmask.
   * @returns {string} "0xNNNN (NAME1, NAME2, ...)" or "0x0000 (none)" for a clear mask.
   */
  function faultMaskText(mask) {
    if (!mask) return '0x0000 (none)';                                 // no faults set at all
    var names = [];                                                     // active fault names, in bit order
    for (var b = 0; b < FAULT_BIT_NAMES.length; b++) {                  // walk every known fault bit
      if (mask & (1 << b)) names.push(FAULT_BIT_NAMES[b]);            // record this bit's name if it's set
    }
    return '0x' + hexb(mask, 4) + ' (' + names.join(', ') + ')';       // combine the raw hex mask with the named list
  }

  var FIELD_FORMATTERS = {                                              // "OPCODE.field" -> formatter function, for fields needing special display
    'TELEM_FAULTS.mask': faultMaskText,
    'TELEM_DIFFUSER_STATUS.mode': function (v) { return 'M' + v + ' (' + (DIF_MODE_NAMES[v] || '?') + ')'; },
    'TELEM_DIFFUSER_STATUS.strip': function (v) { return DIF_STRIP_NAMES[v] || ('#' + v); },
    'TELEM_DIFFUSER_STATUS.usage_min': function (v) { return Engine.fmtDurationMin(v); },
    'TELEM_DIFFUSER_STATUS.avg_min': function (v) { return Engine.fmtDurationMin(v); },
    // TELEM_DIFFUSER_USAGE - same accum/avg-in-minutes shape as
    // TELEM_DIFFUSER_STATUS's usage_min/avg_min, different opcode.
    'TELEM_DIFFUSER_USAGE.accum_min': function (v) { return Engine.fmtDurationMin(v); },
    'TELEM_DIFFUSER_USAGE.avg_min': function (v) { return Engine.fmtDurationMin(v); },
    // TELEM_STATUS - same MOTION_LABEL/AMBIENT_LABEL/DIF_SUMMARY_LABEL
    // tables the hero card uses (data.js), matched to AppLink.cpp's
    // updStatus() field encoding.
    'TELEM_STATUS.motion': function (v) { return v + ' (' + (MOTION_LABEL[v] || '?') + ')'; },
    'TELEM_STATUS.ambient': function (v) { return v + ' (' + (AMBIENT_LABEL[v] || '?') + ')'; },
    'TELEM_STATUS.diffuser_summary': function (v) { return v + ' (' + (DIF_SUMMARY_LABEL[v] || '?') + ')'; },
    'TELEM_LINK.rssi_bucket': function (v) { return wifiBarsText(v); },
    'TELEM_LINK.wifi_state': function (v) { return v + ' (' + (WIFI_STATE_LABEL[v] || '?') + ')'; },
    'TELEM_TEST_MODE.mode': function (v) { return v + ' (' + (TEST_MODE_LABEL[v] || '?') + ')'; }
  };

  /**
   * Formats a generic decoded field for display.
   * @param {string} opcodeName - the opcode this field belongs to.
   * @param {string} key - the field name.
   * @param {*} val - the field's decoded value.
   * @returns {{text:string, cls:string}} the display text and a CSS class hint.
   */
  function formatFieldValue(opcodeName, key, val) {
    var fmt = FIELD_FORMATTERS[opcodeName + '.' + key];                // check for a curated formatter first
    if (fmt) return { text: fmt(val), cls: 'res-entry-val' };          // use it if one exists for this field
    if (ONOFF_FIELDS[opcodeName + '.' + key] && (val === 0 || val === 1)) { // a known on/off field with a 0/1 value
      return { text: val ? 'ON' : 'OFF', cls: val ? 'res-entry-on' : 'res-entry-off' }; // render as a coloured ON/OFF tag
    }
    if (typeof val === 'string') {                                      // a byte-string field (fixed array/bytes type)
      // Long or non-printable byte strings (TELEM_SETTINGS_FULL's 50-byte
      // blob, TELEM_COLOR_SYNC's packed frame, TELEM_DEVICE_ID's NUL-
      // padded id, ...) get a size summary instead of a wall of hex - the
      // opcode-specific views (settingsTable/colorSyncView) already exist
      // for actually reading those; this generic card just needs to not
      // be unreadable when one shows up inside a mixed burst.
      if (val.length > 16 || /[^\x20-\x7e]/.test(val)) return { text: val.length + ' bytes', cls: 'res-entry-val' }; // long/non-printable - just show its size
      return { text: "'" + val + "'", cls: 'res-entry-val' };          // short printable string - quote it
    }
    return { text: String(val), cls: 'res-entry-val' };                // numbers (and anything else) - plain stringified value
  }

  /**
   * Renders one decoded reply entry as a card.
   * @param {Object} entry - {raw, parsed, desc} - one entry from send()'s result.entries.
   * @returns {HTMLElement} the rendered card element.
   */
  function entryCard(entry) {
    var parsed = entry.parsed;                                          // this entry's parsed-frame info
    // Malformed frames (bad CRC, truncated, ...) have parsed.ok === false
    // and none of the decoded fields (opcode/opcodeName/payload) - see
    // Engine.parseFrame()/describeFrame(). Must not reach decodePayload()
    // with those missing, or toHex(undefined) throws. entry.desc already
    // holds describeFrame()'s safe "MALFORMED (...)" text for this case.
    var ok = parsed && parsed.ok;                                       // whether this frame parsed successfully
    var opcodeName = ok ? parsed.opcodeName : null;                    // this frame's opcode name, if valid
    var d = ok ? Engine.decodePayload(parsed.opcode, parsed.payload) : null; // decoded payload, if the frame was valid
    var kind = opcodeName === 'ACK' ? 'ack' : (opcodeName === 'LOG' ? 'log' : 'telem'); // classify for styling purposes

    // A LOG mixed in among other opcodes (e.g. DIAG_HEALTH's 8 LOG lines +
    // 1 trailing TELEM_LINK, which fails isAllLog()'s "every entry is LOG"
    // check) still gets the same colored dbg-row treatment as the
    // dedicated all-LOG view, not this function's generic card - its own
    // level tag already carries the "what is this" context a card header
    // would just repeat.
    if (kind === 'log' && d && d.fields) return logEntryRow(d.fields); // delegate LOG entries to the shared dbg-row renderer

    var isFailedAck = kind === 'ack' && d && d.resultCode != null && d.resultCode !== Proto.AckResult.OK; // whether this is a non-OK ACK

    var card = el('div', 'res-entry cat-' + kind + (isFailedAck ? ' res-entry-fail' : '')); // the card element, styled by kind (and failure)
    var head = el('div', 'res-entry-head');                            // card header row
    head.appendChild(el('span', 'res-entry-name', ok ? opcodeName : 'MALFORMED')); // opcode name, or MALFORMED for a bad frame
    if (ok) head.appendChild(el('span', 'res-entry-seq', 'seq ' + parsed.seq)); // sequence number, only meaningful for a valid frame
    card.appendChild(head);

    if (kind === 'ack' && d) {                                          // an ACK reply - show its result as a coloured chip
      var resultName = Proto.ACK_RESULT_NAMES[d.resultCode] || ('code ' + d.resultCode); // human-readable result name, or a raw fallback
      var chip = el('div', 'res-entry-chip ' + (isFailedAck ? 'res-entry-off' : 'res-entry-on'), resultName); // green for OK, red for anything else
      card.appendChild(chip);
    } else if (opcodeName === 'TELEM_DUAL_COLOR' && d && d.fields) {   // dual-colour telemetry - show as swatches, not bare numbers
      // r1/g1/b1/r2/g2/b2 as bare numbers doesn't show what the color
      // actually IS - swatches() (already used for color_params/
      // colorSyncView) gives the same "see the color" treatment here.
      var f = d.fields;                                                 // decoded r1/g1/b1/r2/g2/b2 fields
      swatches(card, [                                                  // two labelled colour swatches
        ['Colour 1', hexb(f.r1, 2) + hexb(f.g1, 2) + hexb(f.b1, 2)],
        ['Colour 2', hexb(f.r2, 2) + hexb(f.g2, 2) + hexb(f.b2, 2)]
      ]);
    } else if (d && d.fields && typeof d.fields === 'object') {        // any other opcode with structured decoded fields
      // Same box style as diffuserStatusView()'s "Check status" cells
      // (.res-grid/.res-cell: bordered box, small caps label on top, bold
      // value below) instead of a bespoke inline "key: value" row layout -
      // one consistent look for every field grid in the app.
      var grid = el('div', 'res-grid');                                 // holds every field's cell
      for (var k in d.fields) {                                         // walk every decoded field
        if (!d.fields.hasOwnProperty(k)) continue;                     // skip inherited properties (defensive)
        var fv = formatFieldValue(opcodeName, k, d.fields[k]);        // format this field's value for display
        var cell = el('div', 'res-cell');                               // this field's cell
        cell.appendChild(el('div', 'res-cell-label', k));              // field name label
        cell.appendChild(el('div', 'res-cell-value ' + fv.cls, fv.text)); // formatted value
        grid.appendChild(cell);
      }
      card.appendChild(grid);
    } else {                                                             // no structured fields - fall back to raw/summary text
      card.appendChild(el('div', 'res-entry-raw', (d && d.text) || entry.desc || entry.raw || '(unrecognised packet)')); // best available text, in priority order
    }
    return card;                                                        // hand back the fully-built card
  }

  /**
   * Renders a list of entry cards.
   * @param {HTMLElement} container - where to append the list.
   * @param {Array} entries - every reply entry to render.
   * @returns {void}
   */
  function entryCards(container, entries) {
    var wrap = el('div', 'res-entries');                                // holds every card
    wrap.appendChild(el('div', 'res-list-head', entries.length + ' PACKET' + (entries.length === 1 ? '' : 'S') + ' RECEIVED')); // summary header line
    entries.forEach(function (e) { wrap.appendChild(entryCard(e)); }); // render one card per entry
    container.appendChild(wrap);
  }

  // LOG_LEVEL_NAMES (Engine.decodePayload's `fields.level`) -> .dbg-* CSS
  // class/short tag - mirrors the firmware's APP_LogLevel enum (Globals.h):
  // ERROR/WARN/INFO/DEBUG are per-line rows, SECTION is a plain header line
  // (no level tag), GAP is just a blank spacer - matches app.css's .dbg-*
  // rules, which existed but were never wired to anything until now (a
  // multi-line LOG dump - e.g. DIAG_HEALTH - used to fall through to the
  // plain, uncolored entryCards() below instead).
  var DBG_LEVEL_INFO = {                                                // LOG level name -> [CSS class, short tag]
    ERROR: ['dbg-error', 'ERR'], WARN: ['dbg-warn', 'WRN'],
    INFO: ['dbg-info', 'INF'], DEBUG: ['dbg-debug', 'DBG']
  };
  // Every DiagHealth-style dump line is the same LOG level (INFO), so the
  // per-level border/label colour above can't tell them apart - what
  // actually needed colour was the bracketed status word each line
  // carries ("WiFi [OK]", "TV [off]", "LEDs [enabled]"). Same green/muted
  // convention formatFieldValue()'s ONOFF_FIELDS already uses elsewhere,
  // applied here to free-text LOG lines instead of a structured field.
  var LOG_GOOD_WORD = /^(ok|enabled|on|connected|up to date|yes|true)$/i; // bracketed words treated as "good" (green)
  var LOG_BAD_WORD = /^(off|disabled|error|failed|no|none|no response|out of water)$/i; // bracketed words treated as "bad" (red)
  /**
   * Highlights bracketed status words in LOG text.
   * @param {string} text - the raw LOG line text.
   * @returns {DocumentFragment} the text with every "[word]" span coloured by whether it matched a good/bad word.
   */
  function formatLogText(text) {
    var frag = document.createDocumentFragment();                     // accumulates the highlighted output
    var re = /\[([^\]]*)\]/g;                                          // matches every bracketed segment
    var last = 0, m;                                                    // position after the last match, and the current match
    while ((m = re.exec(text)) !== null) {                              // walk every bracketed segment
      if (m.index > last) frag.appendChild(document.createTextNode(text.substring(last, m.index))); // plain text before this bracket
      var inner = m[1];                                                 // the bracketed word itself
      var cls = 'res-entry-val';                                        // default (neutral) styling
      var trimmed = inner.replace(/^\s+|\s+$/g, '');                  // trim whitespace before matching against the good/bad word lists
      if (LOG_GOOD_WORD.test(trimmed)) cls = 'res-entry-on';          // matched a "good" word - green
      else if (LOG_BAD_WORD.test(trimmed)) cls = 'res-entry-off';     // matched a "bad" word - red
      frag.appendChild(el('span', cls, '[' + inner + ']'));           // append the coloured bracketed span
      last = re.lastIndex;                                              // advance past this match
    }
    if (last < text.length) frag.appendChild(document.createTextNode(text.substring(last))); // trailing plain text after the last bracket
    return frag;                                                        // hand back the assembled fragment
  }
  /**
   * Checks if every entry is a LOG opcode.
   * @param {Array} entries - the reply entries to check.
   * @returns {boolean} true only if every entry parsed successfully as LOG and at least one entry exists.
   */
  function isAllLog(entries) {
    for (var i = 0; i < entries.length; i++) {                          // walk every entry
      if (!entries[i].parsed || entries[i].parsed.opcodeName !== 'LOG') return false; // any non-LOG (or malformed) entry disqualifies the whole set
    }
    return entries.length > 0;                                         // an empty list doesn't count as "all LOG"
  }
  // One LOG entry's decoded {level,source,text} -> its dbg-row/-section/-gap
  // element. Shared by logDumpView() (the all-LOG fast path) and
  // entryCard() (a LOG mixed in with other opcodes, e.g. DIAG_HEALTH's 8
  // LOG lines + 1 trailing TELEM_LINK - isAllLog() correctly says "no",
  // but a LOG entry deserves this treatment either way, not the generic
  // field-grid a TELEM_* opcode gets).
  /**
   * Renders one LOG entry's row/section/gap.
   * @param {{level:string, source:string, text:string}} f - the decoded LOG fields.
   * @returns {HTMLElement} the rendered element (a section header, a blank gap, or a full log row).
   */
  function logEntryRow(f) {
    if (f.level === 'SECTION') return el('div', 'dbg-section', f.text); // section headers are plain, no level tag
    if (f.level === 'GAP') return el('div', 'dbg-gap');                // gap lines are just a blank spacer
    var info = DBG_LEVEL_INFO[f.level] || DBG_LEVEL_INFO.INFO;         // per-level styling, defaulting to INFO
    var row = el('div', 'dbg-row ' + info[0]);                         // the log row, coloured by level
    row.appendChild(el('div', 'dbg-level', info[1]));                  // short level tag (ERR/WRN/INF/DBG)
    var textEl = el('div', 'dbg-text');                                 // holds the highlighted message text
    textEl.appendChild(formatLogText(f.text));                        // apply bracketed-word highlighting
    row.appendChild(textEl);
    return row;                                                         // hand back the fully-built row
  }
  /**
   * Renders a full LOG dump.
   * @param {HTMLElement} container - where to append the view.
   * @param {Array} entries - every LOG entry to render, in order.
   * @returns {void}
   */
  function logDumpView(container, entries) {
    var wrap = el('div', 'dbg-list');                                   // holds every log row
    entries.forEach(function (e) {                                      // walk every LOG entry
      var d = Engine.decodePayload(e.parsed.opcode, e.parsed.payload); // decode this entry's LOG fields
      if (!d.fields) { wrap.appendChild(el('div', 'res-list-line', e.desc || '(malformed LOG)')); return; } // fall back to plain text for a malformed LOG
      wrap.appendChild(logEntryRow(d.fields));                        // render via the shared row renderer
    });
    container.appendChild(wrap);
  }

  // sendResult: whatever Engine.send()'s callback received.
  /**
   * Top-level result renderer dispatch.
   * @param {HTMLElement} container - where to render the result.
   * @param {Object} spec - the command spec that was sent (for its `render` hint).
   * @param {Object} sendResult - whatever Engine.send()'s callback received.
   * @param {Object} sentVals - the raw form values used to build the sent payload.
   * @returns {void}
   */
  function render(container, spec, sendResult, sentVals) {
    clear(container);                                                  // start from an empty result panel

    if (sendResult.transport === 'console') {                          // a Telnet console command
      ackBanner(container, sendResult.ackKind);                        // still show an ack-style banner (ok/timeout/error)
      consoleView(container, sendResult.text);                        // render the raw console reply text
      return;                                                          // console path is fully handled above
    }

    var ackKind = sendResult.ackKind;                                  // the classified UDP ACK outcome
    ackBanner(container, ackKind);                                     // show the ack-result banner
    var entries = sendResult.entries || [];                            // every non-ACK reply entry
    var render_ = spec.render || {};                                   // this command's rendering hint, if any

    if (entries.length > 1) {                                          // multiple replies arrived - use a list-style view
      if (isAllLog(entries)) logDumpView(container, entries);         // every entry is LOG - use the dedicated dbg-row view
      else entryCards(container, entries);                            // mixed opcodes - use generic entry cards
    }

    var first = entries.length ? entries[0] : null;                   // the first reply, if any (used by every opcode-specific view below)
    var payload = first ? first.parsed.payload : '';                  // that reply's raw payload

    if (render_.type === 'color_params') {                             // this command's own sent colour(s), not a reply - show what was sent
      var keys = (render_.always || []).slice();                      // always-shown param keys
      if (render_.conditional && sentVals[render_.conditional[0]]) keys.push(render_.conditional[1]); // conditionally-shown key, only if its gate was truthy
      swatches(container, keys.filter(function (k) { return sentVals[k] != null; }).map(function (k) { return [k, sentVals[k]]; })); // render every present key as a swatch
      return;                                                          // color_params doesn't also show the generic entry list
    }
    if (render_.type === 'settings_table' && first) {                 // full EEPROM settings dump
      var d = Proto.unpackTelemSettingsFull(payload);                 // decode the 50-byte values blob
      settingsTable(container, d.values); return;                     // render the categorised table
    }
    if (render_.type === 'color_sync' && first) { colorSyncView(container, payload); return; } // colour-sync FILL/SETN swatches
    if (render_.type === 'diffuser_status' && first) {                 // diffuser status fields
      var s = Proto.unpackTelemDiffuserStatus(payload);               // decode the status payload
      diffuserStatusView(container, s); return;                       // render the status grid
    }
    if (render_.type === 'diffuser_history' && first) { diffuserHistoryView(container, payload); return; } // refill history list

    if (entries.length > 1) return;                                    // already rendered as a list/log-dump above - nothing more to add
    if (first) { container.appendChild(entryCard(first)); return; }   // exactly one reply and no special view - show it as a single generic card
    container.appendChild(el('div', 'res-line', '-'));                // no replies at all - show a placeholder dash
  }

  return { render: render, ackBanner: ackBanner, ACK_INFO: ACK_INFO, parseColorSync: parseColorSync, parseDiffuserHistory: parseDiffuserHistory }; // public module surface
})();
