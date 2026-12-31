/**
 * File: power-test.js
 * Description: The Supply graph: a click on the Supply tile (ui.js) opens it
 *              in place of the category tiles and the console. It shows the
 *              12 V supply voltage and current for 2 minutes, one sample
 *              every 0.5 s, with the limits and the extremes marked, and can
 *              ask the board to drive everything to its maximum ("All to
 *              max"). The board itself checks the limits and drops the load
 *              (PowerTest.cpp in the SmartTV sketch); this file only shows it.
 *              Three sliders change the MAX BRIGHTNESS settings meanwhile;
 *              these are the normal settings, so they stay after the test.
 *              Samples arrive outside any request's reply window, so the
 *              relay leaves them in a file (Net.powerTestSamples()).
 * Author: FuzzBC
 * Date: 2026-12-31
 */
var PowerTest = (function () {
  var DURATION_S = 120, RENEW_MS = 2000, SILENT_MS = 5000, GAP_S = 1.6, ROWS = 6;  // graph length; "still here" interval; board counts as silent; line breaks after; grid rows
  var MODE = { END: 0, MEASURE: 1, MAXIMUM: 2, RENEW: 3 };              // SET_POWER_TEST's mode field
  var SPEC = { opcode: 'SET_POWER_TEST', transport: 'udp' };            // what Engine.send() needs to know
  var REASON = { 1: 'current above the limit', 2: 'voltage below the limit', 3: 'current above the 3.2 A the sensor can measure', 4: 'the sensor stopped answering' }; // TELEM_POWER_TEST's reason field
  var C = { volt: '#3987e5', amp: '#d95926', limit: '#e66767', grid: '#2c2d33', axis: '#4a4b52', text: '#f0eee9', dim: '#9a978f', back: '#1b1c20' }; // line, limit, grid, text and background colours

  var TOPS = [{ id: 46, name: 'HeartBeat', def: 80 }, { id: 47, name: 'TV strips', def: 100 }, { id: 48, name: 'Diffuser', def: 255 }]; // the MAX BRIGHTNESS settings
  var TOP_LOW = 20, TOP_HIGH = 255, SEND_MS = 200;                      // their range; pause between two values while dragging

  var ui = null, isOpen = false, running = false, maxRun = false;       // elements; panel shown; samples expected; this run asked for the maximum
  var t0 = 0, lastSeen = 0, lastStamp = 0, nextRenew = 0;               // run start; last sample; newest sample taken; next renewal, all epoch ms
  var samples = [], trip = null, hover = null;                          // [{t, v, a, st, level, state}]; {t, reason, level} once the board dropped the load; hovered time or null
  var limits = { a: 2.5, v: 11 };                                       // limits of the current run

  function el(tag, cls, text) { var e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; } // builds one element
  function byId(id) { return document.getElementById(id); }             // short lookup
  function now() { return new Date().getTime(); }                       // epoch ms

  /**
   * Builds the panel once.
   * @returns {void}
   */
  function build() {
    var host = byId('power-test');                                      // empty container from LEDsTools.hta
    var head = el('div', 'console-head');                               // title and buttons
    head.appendChild(el('div', 'section-title', 'Supply test'));
    var act = el('div', 'console-head-actions');
    ui = { host: host, stats: {} };
    ui.a = limitBox(act, 'Max current', 'A', '2.50');                   // both limits can be changed before a run
    ui.v = limitBox(act, 'Min voltage', 'V', '11.00');
    ui.max = button(act, 'All to max', 'pill-btn small pt-max', startMax);
    ui.run = button(act, 'Stop', 'pill-btn small', function () { if (running) finish(true); else start(MODE.MEASURE); });
    button(act, 'Close', 'pill-btn small', close);
    head.appendChild(act); host.appendChild(head);

    ui.banner = el('div', 'pt-banner'); host.appendChild(ui.banner);    // one line saying what is going on
    var row = el('div', 'pt-stats');                                    // number tiles
    [['vNow', 'Voltage now'], ['vMin', 'Lowest'], ['vMax', 'Highest'], ['aNow', 'Current now'], ['aMax', 'Highest'], ['aAvg', 'Average'], ['wMax', 'Peak power'], ['led', 'LED load']].forEach(function (s) {
      var b = el('div', 'pt-stat'); b.appendChild(el('div', 'lab', s[1]));
      ui.stats[s[0]] = el('div', 'val', '--'); b.appendChild(ui.stats[s[0]]); row.appendChild(b);
    });
    host.appendChild(row);

    row = el('div', 'pt-tops');                                         // maximum brightness of each part
    row.appendChild(el('span', 'pt-tops-title', 'Max brightness'));
    TOPS.forEach(function (o) { topSlider(row, o); });
    host.appendChild(row);

    ui.canvas = el('canvas', 'pt-canvas'); host.appendChild(ui.canvas); // the graph is drawn here
    ui.canvas.addEventListener('mousemove', function (e) { hover = e.clientX - ui.canvas.getBoundingClientRect().left; draw(); });
    ui.canvas.addEventListener('mouseleave', function () { hover = null; draw(); });
  }
  function button(host, text, cls, fn) { var b = el('button', cls, text); b.addEventListener('click', fn); host.appendChild(b); return b; } // one button
  function limitBox(host, label, unit, value) {                         // label + small number field
    var w = el('label', 'pt-limit', label + ' '), i = el('input', ''); i.type = 'text'; i.value = value;
    w.appendChild(i); w.appendChild(document.createTextNode(' ' + unit)); host.appendChild(w); return i;
  }

  /**
   * Adds the slider of one MAX BRIGHTNESS setting. It stays disabled until
   * the board has told its value.
   * @param {Element} host - row to add it to.
   * @param {Object} o - entry of TOPS; gets slider, shown, busy, timer and wanted.
   * @returns {void}
   */
  function topSlider(host, o) {
    var w = el('label', 'pt-top', o.name + ' '); w.title = 'Default ' + o.def + '. Kept by the board, also after the test.';
    o.slider = el('input', ''); o.slider.type = 'range'; o.slider.min = TOP_LOW; o.slider.max = TOP_HIGH; o.slider.step = 1; o.slider.disabled = true;
    o.shown = el('span', 'pt-top-val', '--');
    w.appendChild(o.slider); w.appendChild(o.shown); host.appendChild(w);
    function moved() {                                                  // Trident fires 'change' while dragging, others 'input'
      var v = parseInt(o.slider.value, 10);
      if (v === o.wanted) return;
      o.wanted = v; o.shown.textContent = v;
      if (!o.timer) o.timer = window.setTimeout(function () { o.timer = null; sendTop(o); }, SEND_MS);
    }
    o.slider.addEventListener('input', moved); o.slider.addEventListener('change', moved);
  }
  function sendTop(o) {                                                 // sends the newest value, one at a time
    if (o.busy) return;                                                 // the answer to the previous one sends it
    var v = o.wanted; o.busy = true;
    Engine.send('smarttv', { opcode: 'SETTINGS_WRITE', transport: 'udp' }, String.fromCharCode(o.id, v), {}, function (r) {
      o.busy = false;
      if (o.wanted !== v) { sendTop(o); return; }                       // moved on meanwhile
      if (r.ackKind !== 'ok') { say('bad', o.name + ' maximum was not set (' + r.ackKind + ').'); readTops([o]); } // show what the board really has
    });
  }
  /**
   * Reads the settings from the board, one after the other.
   * @param {Object[]} list - entries of TOPS still to read.
   * @returns {void}
   */
  function readTops(list) {
    if (!list.length || !isOpen) return;
    var o = list[0], before = o.wanted;
    Engine.send('smarttv', { opcode: 'SETTINGS_READ_ONE', transport: 'udp', ack: false }, Proto.packSettingsReadOne(o.id), {}, function (r) {
      var e = (r.entries || []).filter(function (x) { return x.parsed.ok && x.parsed.opcodeName === 'TELEM_SETTINGS_ONE'; })[0];
      var d = e && Proto.unpackTelemSettingsOne(e.parsed.payload);
      if (d && d.id === o.id && o.wanted === before && !o.busy) {       // not moved by the user meanwhile
        o.slider.disabled = d.value < TOP_LOW;                          // an older sketch does not know it
        if (!o.slider.disabled) { o.wanted = d.value; o.slider.value = d.value; o.shown.textContent = d.value; }
      }
      readTops(list.slice(1));
    });
  }
  function say(kind, text) { ui.banner.className = 'pt-banner ' + kind; ui.banner.textContent = text; } // kind: '', 'ok', 'bad' or 'warn'

  /**
   * Reads both limit fields.
   * @returns {boolean} false if one makes no sense, with the reason shown.
   */
  function readLimits() {
    var a = parseFloat(ui.a.value.replace(',', '.')), v = parseFloat(ui.v.value.replace(',', '.')); // a comma works too
    if (!(a >= 0.1 && a <= 3.2)) { say('bad', 'Max current must be between 0.10 and 3.20 A, the most the sensor can measure.'); return false; }
    if (!(v >= 5 && v <= 15)) { say('bad', 'Min voltage must be between 5 and 15 V.'); return false; }
    limits = { a: a, v: v };
    return true;
  }

  function startMax() {                                                 // the "All to max" button
    if (!readLimits()) return;
    var last = samples[samples.length - 1], blind = !last || last.st === 0; // no sensor, as far as we know
    if (!window.confirm('This drives the real hardware for 2 minutes:\n\n- all LEDs white, in steps up to the maximums set with the sliders\n- diffuser on, continuous, white light\n\n' +
      (blind ? 'WARNING: NO SENSOR. The board cannot see the current, so it will NOT stop on too much current or a voltage drop. ' +
        'Watch the 5 V output with a multimeter and press Stop if it drops below about 4.75 V. The test still ends after 2 minutes, or 6 s after the link to this PC is lost.\n'
        : 'The board stops it above ' + limits.a.toFixed(2) + ' A or below ' + limits.v.toFixed(2) + ' V, and then puts everything back.\n') +
      'The 5 V converter itself is not measured, so check that it does not get hot.\n\nStart?')) return;
    start(MODE.MAXIMUM);
  }

  /**
   * Starts a new 2 minute graph.
   * @param {number} mode - MODE.MEASURE or MODE.MAXIMUM.
   * @returns {void}
   */
  function start(mode) {
    if (!readLimits()) return;
    samples = []; trip = null; running = false; maxRun = false;         // forget the previous run
    say('', 'Connecting to the board...');
    var from = now();                                                   // samples from before this belong to an older run
    Engine.send('smarttv', SPEC, Proto.packSetPowerTest(mode, Math.round(limits.a * 1000), Math.round(limits.v * 1000)), {}, function (r) {
      var k = r.ackKind;
      if (k === 'ok' || (k === 'blocked' && mode === MODE.MAXIMUM)) {   // a refused maximum still measures
        running = true; maxRun = k === 'ok' && mode === MODE.MAXIMUM;
        t0 = lastStamp = from; lastSeen = now(); nextRenew = now() + RENEW_MS;
        if (k === 'blocked') say('bad', 'All to max was refused: the supply is already outside the limits. Measuring only.');
        else say('', maxRun ? 'Raising the load...' : 'Measuring...');
      } else if (k === 'unsupported') say('bad', 'The sketch on the board does not have this test yet. Flash the new one.');
      else if (k === 'timeout' || k === 'unknown' || k === 'error') say('bad', 'No answer from the board.');
      else say('bad', 'The board refused the test (' + k + ').');
      ui.run.textContent = running ? 'Stop' : 'Start 2 min';
      paint();
      if (running) readTops(TOPS);                                      // the app may have changed them
    });
  }

  /**
   * Ends the run and says how it went.
   * @param {boolean} byUser - true for Stop, false when the 2 minutes are over.
   * @returns {void}
   */
  function finish(byUser) {
    running = false; ui.run.textContent = 'Start 2 min';
    Engine.send('smarttv', SPEC, Proto.packSetPowerTest(MODE.END, 0, 0), {}, function () {}); // the board also ends by itself after 6 s
    var s = stats();
    if (trip) { /* the red line that says why stays */ }
    else if (!s) say('warn', samples.length && maxRun ? (byUser ? 'Stopped. ' : 'Finished 2 minutes at maximum. ') + 'Everything was put back. Without a sensor nothing was measured, so this does not say if the supply is stable.' : samples.length ? 'Finished without a sensor: the board answers, but there is nothing to measure.' : 'No samples received.');
    else {
      var out = s.vMin.v < limits.v || s.aMax.a > limits.a || s.over;   // a limit was crossed while only measuring
      var txt = 'Voltage moved ' + (s.vMax.v - s.vMin.v).toFixed(2) + ' V (' + s.vMin.v.toFixed(2) + ' to ' + s.vMax.v.toFixed(2) + ' V), highest current ' + (s.over ? 'over 3.20' : s.aMax.a.toFixed(2)) + ' A.';
      say(out ? 'bad' : byUser ? '' : 'ok', (out ? 'Outside the limits. ' : byUser ? 'Stopped early. ' : 'Stable: stayed within the limits for 2 minutes. ') + txt);
    }
    paint();
  }

  /**
   * Computes the extremes over all real readings.
   * @returns {Object|null} null without a single real reading.
   */
  function stats() {
    var r = null, sum = 0, n = 0;
    samples.forEach(function (s) {
      if (s.st === 0) return;                                           // no sensor, zeros are not a reading
      if (!r) r = { vMin: s, vMax: s, aMax: s, w: 0, over: false };
      if (s.v < r.vMin.v) r.vMin = s;
      if (s.v > r.vMax.v) r.vMax = s;
      if (s.a > r.aMax.a) r.aMax = s;
      if (s.st === 2) r.over = true;
      r.w = Math.max(r.w, s.v * s.a); sum += s.a; n++;
    });
    if (r) r.avg = sum / n;
    return r;
  }

  /**
   * Periodic work: takes new samples, tells the board we are still here and
   * ends the run in time. Called by ui.js's always-on timer.
   * @returns {void}
   */
  function tick() {
    if (!isOpen) return;
    resize();
    if (!running) return;
    var got = false;
    Net.powerTestSamples().forEach(function (f) {                       // the relay keeps the last 20 s
      if (f.stamp <= lastStamp) return;                                 // already taken, or from an older run
      lastStamp = f.stamp; got = true;
      var s = { t: (f.stamp - t0) / 1000, v: f.mv / 1000, a: f.ma / 1000, st: f.status, level: f.level, state: f.state };
      if (s.state === 0 || s.t > DURATION_S) return;                    // ended, or past the right edge
      samples.push(s);
      if (maxRun && !trip && REASON[f.reason]) {                        // the board has dropped the load
        trip = { t: s.t, reason: REASON[f.reason] };
        say('bad', 'Not stable. The board took the load off after ' + s.t.toFixed(0) + ' s: ' + trip.reason + '. Everything was put back.');
      } else if (maxRun && !trip && s.state === 2) {
        say(s.st === 0 ? 'bad' : 'warn', (s.st === 0 ? 'NO SENSOR: no stop on too much current. ' : '') + 'All LEDs white at ' + s.level + ' %, diffuser ' + (f.dif ? 'continuous, white.' : 'left alone (empty, locked, not answering or in a timed run).'));
      }
    });
    if (got) lastSeen = now();
    else if (now() - lastSeen > SILENT_MS) say('bad', 'No answer from the board.'); // the tiles show dashes, see paint()
    if (now() - t0 >= DURATION_S * 1000) { finish(false); return; }
    if (now() >= nextRenew) renew();
    paint();
  }

  /**
   * Keeps the test alive on the board. Not logged, it runs every 2 s.
   * @returns {void}
   */
  function renew() {
    var d = Engine.devices.smarttv, seq = Engine.nextSeq();
    nextRenew = now() + RENEW_MS;
    Net.sendUdp(d.ip, d.udpPort, Engine.buildFrame(Proto.Opcode.SET_POWER_TEST, seq, Proto.Flag.ACK_REQ, Proto.packSetPowerTest(MODE.RENEW, 0, 0)), 400, function (r) {
      (r.replies || []).forEach(function (raw) {
        var p = Engine.parseFrame(raw);
        if (!p.ok || !(p.flags & Proto.Flag.IS_ACK) || p.seq !== seq) return; // not the answer to this one
        if (Proto.ACK_RESULT_NAMES[Engine.decodePayload(p.opcode, p.payload).resultCode] !== 'BLOCKED' || !running) return; // all is well
        running = false; trip = { t: (now() - t0) / 1000, reason: 'the board restarted' }; // it no longer knows about the test
        ui.run.textContent = 'Start 2 min';
        say('bad', 'Not stable. The board lost the test, it probably restarted. The load was not switched on again.');
      });
    });
  }

  /* ------------------------------------------------------------ drawing */
  /**
   * Writes the number tiles and redraws the graph.
   * @returns {void}
   */
  function paint() {
    var s = stats(), last = samples[samples.length - 1], S = ui.stats;
    var silent = !running || !last || now() - lastSeen > SILENT_MS;     // dashes, never the last value
    S.vNow.textContent = silent ? '--.-- V' : last.v.toFixed(2) + ' V';
    S.aNow.textContent = silent ? '-.-- A' : (last.st === 2 ? '>' : '') + last.a.toFixed(2) + ' A';
    S.led.textContent = silent ? '--' : last.state === 2 ? last.level + ' %' : 'normal';
    var noV = last ? '0.00 V' : '--.-- V', noA = last ? '0.00 A' : '-.-- A'; // zeros without a sensor, dashes without an answer
    S.vMin.textContent = s ? s.vMin.v.toFixed(2) + ' V' : noV;
    S.vMax.textContent = s ? s.vMax.v.toFixed(2) + ' V' : noV;
    S.aMax.textContent = s ? (s.over ? '>' : '') + s.aMax.a.toFixed(2) + ' A' : noA;
    S.aAvg.textContent = s ? s.avg.toFixed(2) + ' A' : noA;
    S.wMax.textContent = s ? s.w.toFixed(1) + ' W' : last ? '0.0 W' : '--.- W';
    draw(s);
  }

  /**
   * Fits the canvas to the free space below it.
   * @returns {void}
   */
  function resize() {
    var c = ui.canvas, r = window.devicePixelRatio || 1;
    var w = c.parentNode.clientWidth, h = Math.max(300, document.documentElement.clientHeight - c.getBoundingClientRect().top - 24);
    if (c.w === w && c.h === h) return;                                 // nothing moved
    c.w = w; c.h = h; c.style.width = w + 'px'; c.style.height = h + 'px'; c.width = w * r; c.height = h * r;
    draw();
  }

  /**
   * Draws the graph: voltage on the left scale, current on the right one.
   * @param {Object} [s] - result of stats(), computed here if left out.
   * @returns {void}
   */
  function draw(s) {
    var c = ui.canvas, g = c.getContext('2d'), r = window.devicePixelRatio || 1;
    if (!c.w) return;                                                   // not sized yet
    if (s === undefined) s = stats();
    g.setTransform(r, 0, 0, r, 0, 0); g.clearRect(0, 0, c.w, c.h);
    g.fillStyle = C.back; g.fillRect(0, 0, c.w, c.h);
    g.font = '12px "Segoe UI", sans-serif'; g.textBaseline = 'middle';
    var box = { x: 56, y: 34, w: c.w - 112, h: c.h - 62 };              // plot area
    var lo = limits.v, hi = 12.5, top = limits.a;                       // scales always contain the limits
    samples.forEach(function (p) { lo = Math.min(lo, p.v); hi = Math.max(hi, p.v); top = Math.max(top, p.a); });
    var volt = scale(lo - 0.15, hi + 0.15), amp = scale(0, top * 1.08);
    for (var i = 0; i <= ROWS; i++) {                                   // both scales share the grid lines
      var gy = box.y + box.h - box.h * i / ROWS;
      line(g, [[box.x, gy], [box.x + box.w, gy]], i ? C.grid : C.axis, 1);
      g.fillStyle = C.volt; g.textAlign = 'right'; g.fillText((volt.lo + volt.step * i).toFixed(volt.step < 0.5 ? 2 : 1), box.x - 8, gy);
      g.fillStyle = C.amp; g.textAlign = 'left'; g.fillText((amp.lo + amp.step * i).toFixed(amp.step < 0.1 ? 2 : 1), box.x + box.w + 8, gy);
    }
    g.fillStyle = C.dim; g.textAlign = 'center';                        // time axis
    for (var t = 0; t <= DURATION_S; t += 15) g.fillText(Math.floor(t / 60) + ':' + ('0' + t % 60).slice(-2), box.x + box.w * t / DURATION_S, c.h - 12);
    legend(g, box.x, 'Voltage, V (left)', C.volt); legend(g, box.x + 160, 'Current, A (right)', C.amp);
    var V = series(g, box, volt, 'v', C.volt, limits.v), A = series(g, box, amp, 'a', C.amp, limits.a); // lines first, texts on top of both
    label(g, 'min ' + limits.v.toFixed(2) + ' V', box.x + 6, V(limits.v) - 11, 'left');
    label(g, 'max ' + limits.a.toFixed(2) + ' A', box.x + box.w - 6, A(limits.a) - 11, 'right');
    if (s) {
      mark(g, box, s.vMax, V(s.vMax.v), C.volt, 'highest ' + s.vMax.v.toFixed(2) + ' V', -1);
      mark(g, box, s.vMin, V(s.vMin.v), C.volt, 'lowest ' + s.vMin.v.toFixed(2) + ' V', 1);
      mark(g, box, s.aMax, A(s.aMax.a), C.amp, 'highest ' + (s.over ? '>' : '') + s.aMax.a.toFixed(2) + ' A', -1);
    }
    if (trip) {                                                         // where the board dropped the load
      var tx = box.x + box.w * Math.min(trip.t, DURATION_S) / DURATION_S, left = tx > c.w / 2;
      line(g, [[tx, box.y], [tx, box.y + box.h]], C.limit, 1.5, [2, 3]);
      label(g, 'load off: ' + trip.reason, tx + (left ? -8 : 8), box.y + box.h - 12, left ? 'right' : 'left');
    }
    if (hover != null) crosshair(g, box, c);
  }
  function scale(lo, hi) {                                              // round steps, exactly ROWS of them
    var steps = [0.05, 0.1, 0.25, 0.5, 1, 2.5, 5];
    for (var i = 0; i < steps.length; i++) {
      var from = Math.max(0, Math.floor(lo / steps[i] + 1e-9) * steps[i]);
      if (from + steps[i] * ROWS >= hi) break;
    }
    return { lo: from, step: steps[Math.min(i, steps.length - 1)] };
  }
  function legend(g, x, text, color) { line(g, [[x, 15], [x + 18, 15]], color, 3); g.fillStyle = C.text; g.textAlign = 'left'; g.fillText(text, x + 24, 15); }
  function line(g, pts, color, width, dash) {                           // one polyline
    g.save(); g.strokeStyle = color; g.lineWidth = width; g.lineJoin = 'round'; if (dash) g.setLineDash(dash);
    g.beginPath(); pts.forEach(function (p, i) { if (i) g.lineTo(p[0], p[1]); else g.moveTo(p[0], p[1]); }); g.stroke(); g.restore();
  }

  /**
   * Draws one line and its dashed limit, both in the same colour.
   * @returns {function(number): number} turns a value into its y position.
   */
  function series(g, box, sc, key, color, limit) {
    function Y(v) { return box.y + box.h - box.h * (v - sc.lo) / (sc.step * ROWS); }
    line(g, [[box.x, Y(limit)], [box.x + box.w, Y(limit)]], color, 1.5, [7, 5]);
    var part = [];                                                      // the readings, broken where samples are missing
    samples.forEach(function (p, i) {
      if (i && p.t - samples[i - 1].t > GAP_S) { line(g, part, color, 2); part = []; }
      part.push([box.x + box.w * p.t / DURATION_S, Y(p[key])]);
    });
    if (part.length > 1) line(g, part, color, 2);
    return Y;
  }
  function mark(g, box, s, y, color, text, side) {                      // dot and value of one extreme; side: -1 above, 1 below
    var x = box.x + box.w * s.t / DURATION_S, right = x > box.x + box.w - 120;
    g.beginPath(); g.arc(x, y, 6, 0, 7); g.fillStyle = C.back; g.fill();
    g.beginPath(); g.arc(x, y, 4, 0, 7); g.fillStyle = color; g.fill();
    label(g, text, x + (right ? -8 : 8), Math.max(box.y + 8, Math.min(box.y + box.h - 8, y + side * 14)), right ? 'right' : 'left');
  }
  function label(g, text, x, y, align) {                                // text on a small patch of background
    var w = g.measureText(text).width; g.fillStyle = C.back; g.fillRect(align === 'right' ? x - w - 2 : x - 2, y - 7, w + 4, 14);
    g.fillStyle = C.text; g.textAlign = align; g.fillText(text, x, y);
  }
  function crosshair(g, box, c) {                                   // the sample under the mouse
    var t = (hover - box.x) / box.w * DURATION_S, best = null;
    samples.forEach(function (p) { if (!best || Math.abs(p.t - t) < Math.abs(best.t - t)) best = p; });
    if (!best || Math.abs(best.t - t) > 2) return;
    var x = box.x + box.w * best.t / DURATION_S, text = best.t.toFixed(1) + ' s   ' + best.v.toFixed(2) + ' V   ' + (best.st === 2 ? '>' : '') + best.a.toFixed(2) + ' A   ' + (best.v * best.a).toFixed(1) + ' W' + (best.state === 2 ? '   LEDs ' + best.level + ' %' : '');
    line(g, [[x, box.y], [x, box.y + box.h]], C.dim, 1);
    var right = x > c.w / 2; label(g, text, x + (right ? -8 : 8), box.y + 10, right ? 'right' : 'left');
  }

  /* --------------------------------------------------------- open / close */
  function setOpen(on) {                                                // swaps the tiles and the console for the graph
    isOpen = on; byId('dashboard-main').style.display = on ? 'none' : ''; ui.host.style.display = on ? 'block' : 'none';
  }
  function open() { if (!ui) build(); if (isOpen) return; setOpen(true); resize(); start(MODE.MEASURE); } // the Supply tile was clicked
  function close() { if (!isOpen) return; if (running) finish(true); setOpen(false); } // back to the tiles and the console

  return { open: open, close: close, tick: tick };                      // used by ui.js
})();
