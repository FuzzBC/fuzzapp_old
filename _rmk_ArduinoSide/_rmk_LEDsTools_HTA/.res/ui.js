/* ui.js - Dashboard + Bottom Sheet UI for LEDsTools.hta (00_PLAN.md Phase 6
 * follow-up work). Layout/navigation code ported unchanged from the frozen
 * TestMode_APP_HTA; everything that touched the old ASCII protocol is
 * rewritten: `lastKnown` is filled from decoded TELEM_* frames instead of
 * ASCII status strings, hero actions send real opcodes (HELLO/
 * LED_SET_ENABLE/DIFFUSER_STATUS_QUERY/...) instead of 'Z'/'X'/'Ds' text
 * commands, and both custom panels (refill-history manager, write-one-
 * setting) now build binary frames (DIFFUSER_HISTORY_QUERY/_REMOVE,
 * SETTINGS_READ_ONE/_WRITE) instead of ASCII 'Dh'/'Dy'/'S' commands.
 */
(function () {
  'use strict';
  function $(id) { return document.getElementById(id); }
  function el(tag, cls, text) { var e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; }
  function clear(n) { while (n.firstChild) n.removeChild(n.firstChild); }
  function addClass(e, c) { if ((' ' + e.className + ' ').indexOf(' ' + c + ' ') === -1) e.className = (e.className + ' ' + c).replace(/^\s+/, ''); }
  function removeClass(e, c) { e.className = (' ' + e.className + ' ').replace(' ' + c + ' ', ' ').replace(/^\s+|\s+$/g, ''); }
  function hasClass(e, c) { return (' ' + e.className + ' ').indexOf(' ' + c + ' ') !== -1; }
  function hexToRgba(hex, alpha) {
    var h = (hex || '').replace('#', '');
    var r = parseInt(h.substr(0, 2), 16) || 0, g = parseInt(h.substr(2, 2), 16) || 0, b = parseInt(h.substr(4, 2), 16) || 0;
    return 'rgba(' + r + ',' + g + ',' + b + ',' + alpha + ')';
  }

  var state = { activeDevice: 'diffuser', keepAliveOn: false, unread: 0 };
  var activityLines = [];

  // Global, not per-device - a real compile/flash job (like arduino-cli
  // itself, see compiler.py's ArduinoCompiler.running) can only ever be
  // doing one thing at a time regardless of which device it's building
  // for, so switching devices mid-run leaves this as-is rather than
  // resetting it.
  // running: null | 'compile' | 'flash' - which button/action was pressed.
  // phase: null | 'core_install' | 'compile' | 'flash' | 'flash_ota' -
  // what's ACTUALLY executing on the relay right now, since "flash" always
  // compiles first (see ledstools_console.py's _compile_then_flash_serial/
  // _ota()) - phase is what buildHeroCompilerColumn() uses to decide
  // whether Stop applies, matching FuZzAPP_FlashConsole.pyw's own
  // compiler.current_operation check (Stop only ever interrupts the
  // compile phase, never mid-flash/upload - can't safely interrupt a
  // write to the board without risking a bricked device).
  // stopping: true while a Stop click is waiting on the relay to actually
  // confirm the job is gone - visual-only (see buildHeroCompilerColumn's
  // "Stopping…" button), does NOT stop polling; see pollCompiler()'s own
  // comment on why the poll loop staying alive is what actually matters.
  // progress: -1 (no percentage known - compile/serial-flash never report
  // one) or 0-100 (WiFi OTA). sinceSeq: the relay's /op/output cursor -
  // see pollCompiler().
  var compilerState = { running: null, phase: null, stopping: false, device: null, progress: -1, sinceSeq: 0 };

  // Per-device, unlike compilerState above - "Last build" on each device's
  // own hero should keep showing THAT device's own last result even while
  // (or after) a job runs for the other one. Filled in by pollCompiler()
  // once a job's final result comes back.
  var lastBuildText = { smarttv: 'Not run yet', diffuser: 'Not run yet' };

  // Live Serial (SmartTV)/Telnet (Diffuser) console monitor toggle buttons,
  // left of the dashboard console's Clear button - matches
  // FuZzAPP_FlashConsole.pyw's own Serial/Telnet Connect/Disconnect
  // controls, including its disconnect-before-flash/reconnect-after-flash
  // behaviour (ledstools_console.py's MonitorManager.suspend_for_flash()/
  // resume_after_flash(), driven entirely from the relay side - this client
  // just reflects whatever connected state the status file reports, the
  // same "poll decides, click only requests" split compilerState uses).
  // connecting: true only while THIS client's own Connect/Disconnect click
  // is in flight - an automatic suspend/resume around a flash never touches
  // it, so the button free-runs (Connect <-> Disconnect) as the relay's own
  // state changes without looking "stuck" mid-flash.
  var monitorState = {
    serial: { connected: false, connecting: false, sinceSeq: 0 },
    telnet: { connected: false, connecting: false, sinceSeq: 0 }
  };

  /* Set while the Log flags sheet is open (openDebugFlagsSheet()) - re-renders
   * every row's segmented control from the latest lastKnown.smarttv masks.
   * Called by absorbEntries() whenever a fresh TELEM_DEBUG_FLAGS lands,
   * same "optimistic tap, then correct on the real reply" pattern as the
   * Android app's applyDebugFlags(). Null while the sheet is closed. */
  var debugFlagsRefresh = null;

  // What we actually know about each device right now, filled in only by
  // decoded TELEM_* frames as they arrive (nothing here is invented) - null
  // fields render as "—" until something tells us otherwise.
  var lastKnown = {
    diffuser: { mode: null, strip: null, parfumMin: null, usageMin: null, avgMin: null, refillCount: null, totalRefills: null },
    smarttv: { tvOn: null, motion: null, ledsOn: null, udpraw: null, ambient: null, dif: null, debugNormalMask: null, debugVerboseMask: null }
  };

  // Compile/flash targets shown in the hero's right column - not part of
  // Engine.devices (that's the live UDP/Telnet device model) since these
  // describe the *build*, not the running firmware: sketch path, FQBN and
  // upload transport. Matches the same two Device entries
  // _rmk_Compiler/FuZzAPP_FlashConsole.pyw already hardcodes, and the same
  // BUILD_TARGETS the relay's own ledstools_console.py keeps for actually
  // running arduino-cli - this copy is display-only (label/FQBN/target
  // text in the hero), the relay is what does the real work.
  var COMPILER_INFO = {
    smarttv: { sketch: '_rmk_SmartTV_R4/_rmk_SmartTV_R4.ino', fqbn: 'arduino:renesas_uno:unor4wifi', target: 'COM3 (serial)' },
    diffuser: { sketch: '_rmk_Diffuser/_rmk_Diffuser.ino', fqbn: 'esp8266:esp8266:d1_mini', target: '192.168.1.203:8266 (WiFi OTA)' }
  };

  function boot() {
    $('dev-diffuser').addEventListener('click', function () { switchDevice('diffuser'); });
    $('dev-smarttv').addEventListener('click', function () { switchDevice('smarttv'); });
    $('keepalive-btn').addEventListener('click', toggleKeepAlive);
    $('sheet-close').addEventListener('click', closeSheet);
    $('sheet-scrim').addEventListener('click', closeSheet);
    $('quicktest-fab').addEventListener('click', openQuickCommands);
    $('quicktest-close').addEventListener('click', closeQuickCommands);
    $('activity-fab').addEventListener('click', openActivity);
    $('activity-close').addEventListener('click', closeActivity);
    $('activity-savelog').addEventListener('click', function () { Engine.saveLog(); });
    $('raw-send-btn').addEventListener('click', sendRaw);
    $('console-clear-btn').addEventListener('click', renderDashboardConsole);
    $('monitor-telnet-btn').addEventListener('click', function () { toggleMonitor('telnet'); });
    $('monitor-serial-btn').addEventListener('click', function () { toggleMonitor('serial'); });

    Engine.subscribeLog(recordActivityLine);

    // window's 'resize' event covers a drag-border resize, but NOT clicking
    // the window's own Maximize button - confirmed live: mshta's HTA host
    // window doesn't dispatch it for that case, so this alone silently
    // missed the single most common way to resize the window. Polling
    // (below) is the actual fix; the listener stays as a same-tick response
    // for the cases that do fire it, so there's no visible lag then.
    window.addEventListener('resize', resizeDashboardConsole);
    window.setInterval(resizeDashboardConsole, 400);

    // ONE interval, set up once here at load time, same as
    // resizeDashboardConsole's above - not a fresh window.setTimeout
    // dynamically (re)created from inside pollCompiler()'s own XHR
    // callback each tick, which was the actual bug: confirmed live (see
    // pollCompiler()'s own comment) that a setTimeout registered from deep
    // inside a synchronous XHR completion handler - itself inside a click
    // handler - never fires in this specific mshta hosting, silently
    // killing the poll chain after exactly one hop every time. A no-op
    // most ticks (see compilerPollTick()), same "always running, cheap
    // when idle" shape as the resize-polling fix right above it.
    window.setInterval(compilerPollTick, 300);

    adoptStaleFileState();
    renderDashboardConsole();
    renderMonitorButtons();
    switchDevice('diffuser');
    Engine.logSys('LEDs Tools (rmk) started - binary v1 protocol.');
    Engine.logSys('Diffuser -> ' + Engine.devices.diffuser.ip + ':' + Engine.devices.diffuser.udpPort +
      '   SmartTV -> ' + Engine.devices.smarttv.ip + ':' + Engine.devices.smarttv.udpPort);
  }

  // A relay process that outlived a previous LEDsTools session (crashed,
  // force-killed, or the closing window's beforeunload -> POST /shutdown
  // just didn't land in time - see net.js's shutdownRelay() comment) keeps
  // its whole job/connection history in its status files.
  // ledstools_console.py's run_relay() deletes both at a FRESH process's
  // own startup, but nothing stops this client from reusing an OLDER,
  // still-alive relay it never launched (probeRelay() finds it already
  // responding and just uses it as-is) - in that case the files are real,
  // current, and full of everything that ever happened in the old session.
  // Silently adopting whatever's already there as the starting point
  // (instead of 0) is what stops that from replaying as a wall of "new"
  // console lines the instant this page loads - only activity from THIS
  // point forward counts as new, same idea as the "since" cursor
  // everywhere else in this file. No render call needed here: boot() calls
  // renderMonitorButtons() right after this, and pollCompiler() only ever
  // runs once compilerState.running is set by an actual click.
  function adoptStaleFileState() {
    var op = Net.opStatusFromFile();
    if (op && op.lines.length) compilerState.sinceSeq = op.lines[op.lines.length - 1].seq;
    var mon = Net.monitorStatusFromFile();
    if (mon) {
      if (mon.serial.lines.length) monitorState.serial.sinceSeq = mon.serial.lines[mon.serial.lines.length - 1].seq;
      if (mon.telnet.lines.length) monitorState.telnet.sinceSeq = mon.telnet.lines[mon.telnet.lines.length - 1].seq;
      monitorState.serial.connected = mon.serial.connected;
      monitorState.telnet.connected = mon.telnet.connected;
    }
  }

  // Shared by Engine.subscribeLog (device UDP/TCP traffic) and
  // appendCompilerLine (compiler/flash output, see its own comment) - both
  // land in the same Activity panel/badge/SaveLog history, so a build's
  // events are part of the session record exactly like a device command's
  // are, not a separate silo.
  function recordActivityLine(line) {
    activityLines.push(line);
    if (hasClass($('activity-panel'), 'open')) appendActivityLine(line);
    else { state.unread++; updateBadge(); }
  }

  // Fills whatever vertical space is actually left below the console down
  // to a small gap above the window's bottom edge, instead of a guessed
  // fixed height - recomputed from real layout so it stays correct however
  // tall the hero/tile-grid above it happen to be (they vary by device) and
  // however big the HTA window actually is (border="thick" lets it resize
  // or maximize, even though the app opens at a fixed 1180x860 - see
  // LEDsTools.hta). Skips the style write when the height hasn't actually
  // changed, since this also runs on a timer (see boot()) - no point
  // forcing a reflow every 400ms when nothing moved.
  var lastConsoleHeight = null;
  function resizeDashboardConsole() {
    var host = $('dashboard-console');
    var bottomGap = 24;
    var minHeight = 120;
    var h = document.documentElement.clientHeight - host.getBoundingClientRect().top - bottomGap;
    if (h < minHeight) h = minHeight;
    if (h === lastConsoleHeight) return;
    lastConsoleHeight = h;
    host.style.height = h + 'px';
  }

  function updateBadge() {
    var b = $('activity-badge');
    if (state.unread > 0) { b.textContent = String(state.unread); removeClass(b, 'hidden'); } else addClass(b, 'hidden');
  }

  function switchDevice(key) {
    state.activeDevice = key;
    if (key === 'diffuser') { addClass($('dev-diffuser'), 'on'); removeClass($('dev-smarttv'), 'on'); }
    else { addClass($('dev-smarttv'), 'on'); removeClass($('dev-diffuser'), 'on'); }
    $('conn-ip').textContent = Engine.devices[key].ip;
    renderHero();
    renderQuickTestRow();
    renderTileGrid();
    renderRawTransport();
    closeSheet();
    closeQuickCommands();
    resizeDashboardConsole();
    autoConnect(key);
  }

  // Eagerly refreshes the hero on every tab switch instead of waiting for a
  // manual "Connect"/"Check status" press - SmartTV's HELLO happens to
  // trigger a full telemetry burst so this looked automatic there already,
  // but Diffuser's HELLO only ACKs (no telemetry), so its hero silently sat
  // on "no data yet" until you noticed the differently-labelled "Check
  // status" button was the equivalent action. Firing the real status query
  // here removes that asymmetry instead of just documenting it.
  function autoConnect(key) {
    if (key === 'diffuser') {
      fire(findSpec('DifStatus'), Proto.packDiffuserStatusQuery(0), {});
    } else {
      fire(findSpec('Hello'), Proto.packHello(1), {});
    }
  }

  function toggleKeepAlive() {
    state.keepAliveOn = !state.keepAliveOn;
    if (state.keepAliveOn) addClass($('keepalive-btn'), 'on'); else removeClass($('keepalive-btn'), 'on');
    $('keepalive-btn').textContent = 'Keep-alive: ' + (state.keepAliveOn ? 'on' : 'off');
    if (state.keepAliveOn) Engine.startKeepAlive(function () { return state.activeDevice; });
    else Engine.stopKeepAlive();
  }

  /* ------------------------------------------------- absorb real state */
  // Scans whatever frames a send actually drew back and folds any
  // status-shaped TELEM_* ones into lastKnown, regardless of which command
  // triggered them - a HELLO handshake, a direct status query, or an async
  // push riding along with something else all update the same cache.
  function absorbEntries(deviceKey, entries) {
    var k = lastKnown[deviceKey];
    for (var i = 0; i < entries.length; i++) {
      var p = entries[i].parsed;
      if (!p || !p.ok) continue;
      var name = p.opcodeName;
      if (deviceKey === 'diffuser' && name === 'TELEM_DIFFUSER_STATUS') {
        var ds = Proto.unpackTelemDiffuserStatus(p.payload);
        k.mode = ds.mode; k.strip = ds.strip; k.parfumMin = ds.parfum_min; k.usageMin = ds.usage_min;
        k.avgMin = ds.avg_min; k.refillCount = ds.refill_count; k.totalRefills = ds.lifetime_refills;
      } else if (deviceKey === 'smarttv' && name === 'TELEM_STATUS') {
        var st = Proto.unpackTelemStatus(p.payload);
        k.tvOn = !!st.tv; k.motion = st.motion; k.udpraw = !!st.udpraw; k.ambient = st.ambient; k.dif = st.diffuser_summary;
      } else if (deviceKey === 'smarttv' && name === 'TELEM_ENABLE') {
        var en = Proto.unpackTelemEnable(p.payload);
        k.ledsOn = !!en.value;
      } else if (deviceKey === 'smarttv' && name === 'TELEM_DEBUG_FLAGS') {
        var df = Proto.unpackTelemDebugFlags(p.payload);
        k.debugNormalMask = df.normal_mask; k.debugVerboseMask = df.verbose_mask;
        if (debugFlagsRefresh) debugFlagsRefresh();
      }
    }
  }

  /* ------------------------------------------------------------- hero */
  // MOTION_LABEL/AMBIENT_LABEL/DIF_SUMMARY_LABEL now live in data.js,
  // shared with result-view.js's generic entry cards.
  var DIF_MODE_LABEL = ['OFF', 'CONT', '10 SEC', '2H AFTER SLEEP', '4H AFTER SLEEP'];
  // Not a 6th real mode - ProtoLink.cpp's cmdStatusQuery() substitutes this
  // sentinel for the real mode byte whenever g_outOfWater is set
  // (_rmk_Diffuser_DEF.h's STATUS_MODE_OUT_OF_WATER, "synthetic mode value
  // for status replies") - the real running mode isn't recoverable from
  // this particular reply once that's happened, only "out of water" is.
  // DIF_MODE_LABEL[5] was silently falling through to modeText's own '?'
  // fallback since the array only ever had indices 0-4.
  var DIF_STATUS_MODE_OUT_OF_WATER = 5;
  function dash(v) { return v == null ? '—' : v; }

  function renderHero() {
    var host = $('hero'); clear(host);
    var columns = el('div', 'hero-columns');

    var leftCol = el('div', 'hero-left');
    var top = el('div', 'hero-top');
    var topLeft = el('div', '');
    topLeft.appendChild(el('div', 'hero-label', state.activeDevice.toUpperCase()));
    var stats = el('div', 'hero-stats');
    var actions = el('div', 'hero-actions');

    if (state.activeDevice === 'diffuser') {
      var d = lastKnown.diffuser;
      var modeText = d.mode == null ? 'no data yet'
        : d.mode === DIF_STATUS_MODE_OUT_OF_WATER ? 'OUT OF WATER'
        : ('M' + d.mode + ' · ' + (DIF_MODE_LABEL[d.mode] || '?'));
      topLeft.appendChild(el('div', 'hero-title', modeText));
      topLeft.appendChild(el('div', 'hero-sub', d.mode == null ? 'Press "Check status" to read the device' : (d.parfumMin ? ('Parfum running — ' + d.parfumMin + ' min left') : 'Parfum idle')));
      [['Usage', d.usageMin != null ? d.usageMin + 'm' : '—'], ['Avg cycle', d.avgMin != null ? d.avgMin + 'm' : '—'],
       ['Refills', d.refillCount != null ? d.refillCount + '/10' : '—'], ['Total', dash(d.totalRefills)]].forEach(function (s) {
        var st = el('div', 'hero-stat'); st.appendChild(el('div', 'lab', s[0])); st.appendChild(el('div', 'val', String(s[1]))); stats.appendChild(st);
      });
      addAction(actions, 'Check status', function () { fire(findSpec('DifStatus'), Proto.packDiffuserStatusQuery(0), {}); });
      addAction(actions, 'Cancel parfum', function () { fire(findSpec('DifParfumCancel'), '', {}); });
      addAction(actions, 'Shut down', function () { fire(findSpec('DifShutdown'), '', {}); });
    } else {
      var t = lastKnown.smarttv;
      topLeft.appendChild(el('div', 'hero-title', t.tvOn == null ? 'no data yet' : (t.tvOn ? 'TV is on' : 'TV is off')));
      topLeft.appendChild(el('div', 'hero-sub', t.tvOn == null ? 'Press "Connect" to read the device' :
        ('Motion: ' + (MOTION_LABEL[t.motion] || t.motion) + ' · LEDs ' + (t.ledsOn == null ? '—' : (t.ledsOn ? 'on' : 'off')))));
      [['Ambilight', t.udpraw == null ? '—' : (t.udpraw ? 'on' : 'off')],
       ['Ambient mode', t.ambient == null ? '—' : (AMBIENT_LABEL[t.ambient] || t.ambient)],
       ['Diffuser', t.dif == null ? '—' : (DIF_SUMMARY_LABEL[t.dif] || t.dif)],
       ['LEDs', t.ledsOn == null ? '—' : (t.ledsOn ? 'on' : 'off')]].forEach(function (s) {
        var st = el('div', 'hero-stat'); st.appendChild(el('div', 'lab', s[0])); st.appendChild(el('div', 'val', String(s[1]))); stats.appendChild(st);
      });
      addAction(actions, 'Connect (HELLO)', function () { fire(findSpec('Hello'), Proto.packHello(1), {}); });
      addAction(actions, 'Toggle LEDs', function () { fire(findSpec('LedSetEnable'), '', {}); });
    }
    top.appendChild(topLeft);
    leftCol.appendChild(top); leftCol.appendChild(stats); leftCol.appendChild(actions);

    columns.appendChild(leftCol);
    columns.appendChild(buildHeroCompilerColumn(state.activeDevice));
    host.appendChild(columns);
  }

  // Right half of the hero - same COMPILER_INFO table for both devices, so
  // this doesn't branch per-device the way the left half does above; only
  // the values differ. "Last build" reflects THIS device's own last result
  // (lastBuildText), not whichever device a job happens to be running for
  // right now - see lastBuildText's own comment.
  function buildHeroCompilerColumn(deviceKey) {
    var info = COMPILER_INFO[deviceKey];
    var col = el('div', 'hero-right');
    col.appendChild(el('div', 'hero-label', 'COMPILER'));
    col.appendChild(el('div', 'hero-title', info.sketch.split('/').pop()));
    col.appendChild(el('div', 'hero-sub', info.fqbn + ' · ' + info.target));
    var stats = el('div', 'hero-stats');
    var st = el('div', 'hero-stat'); st.appendChild(el('div', 'lab', 'Last build')); st.appendChild(el('div', 'val', lastBuildText[deviceKey])); stats.appendChild(st);
    col.appendChild(stats);

    // Compile/Stop is one toggling slot; Flash is a second, separate one -
    // matches FuZzAPP_FlashConsole.pyw's own compile_btn/flash_btn split
    // exactly: Stop only ever replaces Compile, and only while the
    // stoppable phase (compile/core_install) is what's actually running
    // right now, regardless of whether a bare Compile or a Flash's own
    // compile-first sub-phase put it there. Flash is simply disabled for
    // the whole operation once anything is running, matching
    // _begin_operation()'s single flash_btn.state(['disabled']) that
    // doesn't get lifted until the whole thing (compile AND, for Flash,
    // the upload after it) is over.
    var actions = el('div', 'hero-actions');
    var canStopNow = compilerState.phase === 'compile' || compilerState.phase === 'core_install';
    if (compilerState.running && canStopNow) {
      if (compilerState.stopping) {
        var stoppingBtn = el('button', 'stop', 'Stopping…');
        stoppingBtn.disabled = true;
        actions.appendChild(stoppingBtn);
      } else {
        addAction(actions, 'Stop', stopCompiler, 'stop');
      }
    } else {
      var compileBtn = addAction(actions, 'Compile', function () { startCompiler('compile'); });
      // Busy but not in a stoppable phase - e.g. a Flash's own upload
      // sub-phase, where interrupting isn't offered at all (see this
      // block's own comment on why). Disabled rather than a silent no-op.
      if (compilerState.running) compileBtn.disabled = true;
    }
    var flashBtn = addAction(actions, 'Flash', function () { startCompiler('flash'); });
    if (compilerState.running) flashBtn.disabled = true;
    col.appendChild(actions);

    var progress = el('div', 'hero-progress' + (compilerState.running ? ' on' : ''));
    var fill = el('div', 'hero-progress-fill');
    fill.id = 'hero-progress-fill';   // pollCompiler() updates this element directly - see its own comment on why
    // WiFi OTA reports a real percentage (espota.py -r); compile/serial
    // flash get a continuously-updating elapsed-time ESTIMATE instead (see
    // CompileJob's own comment in ledstools_console.py) - either way, once
    // the relay has sent one at all, show it as a real width instead of
    // the indeterminate CSS sweep (.hero-progress-fill's own default
    // animation), which is only still used for the brief gap before the
    // first heartbeat lands.
    if (compilerState.progress !== -1) { addClass(fill, 'determinate'); fill.style.width = compilerState.progress + '%'; }
    progress.appendChild(fill);
    col.appendChild(progress);

    return col;
  }

  // op-endpoint driven now (see net.js's opCompile/opFlash/opStop/opOutput)
  // - compilerState.running flips to a real value only once the relay
  // confirms the job actually started, and back to null ONLY once polling
  // confirms the relay genuinely isn't running it anymore. An earlier
  // version had Stop revert this optimistically, client-side, the instant
  // Stop was clicked - that turned out to be actively wrong, not just
  // premature: confirmed live, CompileJob.stop() on the relay has its own
  // race (see its docstring in ledstools_console.py) where a job that was
  // JUST accepted can still be a moment away from actually spawning
  // arduino-cli, so a Stop landing in that gap correctly finds nothing to
  // kill YET but the compile then keeps running for real regardless. The
  // optimistic client revert told the UI that job was over while it
  // genuinely wasn't - which is why a *second* Compile click then got "a
  // compile/flash job is already running" (true! the first one, still
  // going), and why no further output ever appeared (polling had already
  // stopped watching a job that was still actively producing it). Stop
  // now only ever gives immediate VISUAL feedback (compilerState.stopping
  // -> the disabled "Stopping…" button) - the poll loop keeps running
  // exactly as if Stop had never been pressed, and finishCompilerJob() is
  // still the one place that actually reverts to idle, driven only by the
  // relay's own /op/output confirming running:false.
  //
  // pollCompiler() also deliberately does NOT call renderHero() for mid-run
  // updates (progress %, new lines) - rebuilding the whole hero from
  // scratch several times a second was tearing down and recreating the
  // Compile/Flash/Stop button constantly, which is suspect enough on its
  // own for a legacy engine like this; direct-by-id updates (the progress
  // fill's width; appended console lines) avoid that entirely. renderHero()
  // is reserved for the real state transitions (job starts, stop requested,
  // job ends).
  //
  // Polling itself is driven by the ONE always-on window.setInterval set
  // up in boot() (compilerPollTick(), same shape as resizeDashboardConsole's
  // own fix). Two things had to change to get here, both confirmed live:
  // (1) a fresh window.setTimeout dynamically (re)created from inside a
  // poll's own callback each tick never fired a second time in this
  // specific mshta hosting - only a timer registered once, up front, at
  // page load (not from inside another callback) turned out to be
  // reliable, hence the always-on interval instead of a self-rescheduling
  // chain. (2) even with that fixed, polling via XHR (Net.opOutput())
  // still silently failed to progress when called from the interval - the
  // identical XHR call made directly from a button's click handler worked
  // fine, so the request itself wasn't the problem, calling it from
  // *inside a timer callback* specifically was. pollCompiler() now reads
  // ledstools_console.py's on-disk status dump via FileSystemObject
  // instead (Net.opStatusFromFile(), see its own comment) - the same COM
  // mechanism the old pre-relay udp_send.ps1/tcp_send.ps1 path already
  // proved reliable from inside a timer, for as long as this tool existed.
  function compilerPollTick() {
    if (compilerState.running) pollCompiler();
    pollMonitor();
  }
  function startCompiler(kind) {
    if (compilerState.running) return;   // guard a double-click while the start request is in flight
    var device = state.activeDevice;
    Net.debugLog('startCompiler: kind=' + kind + ' device=' + device);
    var startFn = kind === 'compile' ? Net.opCompile : Net.opFlash;
    startFn(device, function (result) {
      if (!result || !result.ok) {
        var msg = (result && result.message) || ('Could not start ' + kind + ' - relay unavailable.');
        if (result && /already running/i.test(result.message) && !compilerState.running) {
          // The relay thinks a job is active that this client doesn't know
          // about - most likely a Stop's race (see this section's own
          // comment) left an earlier job genuinely still running after
          // this client had already moved on. Resume watching it (kind is
          // a guess - the relay doesn't say which - but /op/output's own
          // lines make clear soon enough what's actually happening)
          // instead of just erroring and leaving Compile/Flash both dead.
          appendCompilerLine('info', 'A job is already running on the relay - resuming...');
          compilerState.running = kind;
          compilerState.phase = null;   // unknown until the next poll - corrects itself within 300ms
          compilerState.device = device;
          compilerState.progress = -1;
          renderHero();   // compilerPollTick() (already running, see boot()) picks up polling on its next tick
          return;
        }
        appendCompilerLine('err', msg);
        return;
      }
      compilerState.running = kind;
      // Both Compile and Flash start with a compile phase (see
      // ledstools_console.py's _compile_then_flash_serial/_ota()) - set
      // optimistically so Stop is offered immediately rather than waiting
      // ~300ms for the first poll to confirm what's already certain.
      compilerState.phase = 'compile';
      compilerState.device = device;
      compilerState.progress = -1;
      compilerState.sinceSeq = 0;
      appendCompilerLine('info', (kind === 'compile' ? 'Compile' : 'Flash') + ' started for ' + Engine.devices[device].name + '...');
      renderHero();   // compilerPollTick() (already running, see boot()) picks up polling on its next tick
    });
  }
  function stopCompiler() {
    if (compilerState.stopping) return;
    compilerState.stopping = true;
    Net.debugLog('stopCompiler: requesting stop');
    renderHero();   // button becomes the disabled "Stopping…" state
    Net.opStop(function (result) {
      appendCompilerLine('info', (result && result.message) || 'Stop requested.');
      // Deliberately not reverting anything else here - see this
      // section's own comment on why only /op/output's running:false is
      // trusted to mean the job is actually over. The poll loop (already
      // running, untouched by this) is what will call finishCompilerJob()
      // once that's true; if the relay's retry can't kill it at all
      // within its own timeout, this stays "Stopping…" until it does,
      // which is an honest reflection of what's actually happening rather
      // than a UI that moved on without it.
    });
  }
  // File-based now (Net.opStatusFromFile(), synchronous, no callback) -
  // not the XHR-based Net.opOutput() net.js still keeps around for direct,
  // click-triggered use. See net.js's own comment on opStatusFromFile()
  // for why: this is the fix for the actual bug, confirmed live.
  function pollCompiler() {
    var result = Net.opStatusFromFile();
    if (!result) return;   // relay hasn't written a status yet, or compilerPollTick()'s next tick just tries again
    // The file has every line ever produced (it has nowhere to take a
    // "since" request parameter the way GET /op/output's query string
    // does) - filter locally against sinceSeq instead, same idea.
    var newLines = result.lines.filter(function (l) { return l.seq > compilerState.sinceSeq; });
    if (newLines.length) compilerState.sinceSeq = newLines[newLines.length - 1].seq;
    // Only re-render on an ACTUAL phase change (e.g. compile -> flash,
    // once a Flash's compile sub-phase hands off to the real upload) -
    // that's the one thing about mid-run polling that needs a real
    // renderHero() (Stop's availability depends on it, see
    // buildHeroCompilerColumn()), unlike progress/lines which update
    // directly by id/append without touching the button at all.
    //
    // A null/"-" reading is ignored rather than treated as a change -
    // confirmed live: ArduinoCompiler.current_operation genuinely IS
    // unset for a brief window before compile()/flash() get around to
    // setting it (still inside _ensure_core_installed()'s own core-list
    // check), and a fast compile (cached core, small sketch) can finish
    // within that same window on some polls - a null reading there isn't
    // "now unstoppable", it's "no new information yet", and blindly
    // overwriting the optimistic 'compile' startCompiler() already set
    // was hiding the Stop button for the entire run on exactly this kind
    // of fast job. Keep the last KNOWN phase until a real one replaces
    // it; finishCompilerJob() is still what clears it for good once the
    // job is confirmed over.
    var phaseChanged = false;
    if (result.phase && result.phase !== compilerState.phase) {
      phaseChanged = true;
      compilerState.phase = result.phase;
    }
    if (result.progress !== -1) {
      compilerState.progress = result.progress;
      var fill = $('hero-progress-fill');
      if (fill) { addClass(fill, 'determinate'); fill.style.width = result.progress + '%'; }
    }
    newLines.forEach(function (line) { appendCompilerLine(line.kind, line.message); });

    if (!result.running && compilerState.running) {
      finishCompilerJob(result.device || compilerState.device, result.final ? (result.final.ok ? 'OK' : 'Failed') : 'Stopped');
      return;
    }
    if (phaseChanged) renderHero();
  }
  // The one place compilerState actually reverts to idle - see this
  // section's own comment on why pollCompiler() (the only caller that
  // matters) and nothing else drives this. Setting running back to null
  // is what stops compilerPollTick()'s always-on interval from calling
  // pollCompiler() again - no timer of its own to tear down here.
  function finishCompilerJob(deviceKey, label) {
    Net.debugLog('finishCompilerJob: device=' + deviceKey + ' label=' + label);
    if (deviceKey) lastBuildText[deviceKey] = label + ' · ' + hhmmss();
    compilerState.running = null;
    compilerState.phase = null;
    compilerState.stopping = false;
    compilerState.device = null;
    compilerState.progress = -1;
    renderHero();
  }
  function pad2(n) { return n < 10 ? '0' + n : String(n); }
  function hhmmss() {
    var d = new Date();
    return pad2(d.getHours()) + ':' + pad2(d.getMinutes()) + ':' + pad2(d.getSeconds());
  }
  // Dual home: the dashboard console (see renderDashboardConsole()'s own
  // comment on why that one's scoped to compiler/serial-telnet, not the
  // general command log) AND the Activity panel/SaveLog history via
  // recordActivityLine() - a build's events are part of the session
  // record the same way a device command's are, not a separate silo.
  // 'ok'/'err' (a job's own final outcome, not a value within one line) stay
  // a whole-line green/red the way they always have - that's a different,
  // more important signal than any single token in the line. 'info' (the
  // bulk of build/flash chatter - core-install/compile/upload progress,
  // arduino-cli's memory-usage summary, elapsed-time heartbeats) gets the
  // same [TAG] + highlightTokens() treatment as appendMonitorLine(), so a
  // percentage/byte count/error word reads as itself instead of one flat
  // gray line.
  function appendCompilerLine(kind, message) {
    var host = $('dashboard-console');
    if (host.firstChild && hasClass(host.firstChild, 'result-empty')) clear(host);
    var ts = hhmmss();
    if (kind === 'info') {
      var stick = isNearBottom(host);
      var row = el('div', 'log-line');
      row.appendChild(el('span', 'log-ts', ts));
      row.appendChild(el('span', 'mon-tag build', '[BUILD] '));
      appendHighlighted(row, message);
      host.appendChild(row);
      if (stick) host.scrollTop = host.scrollHeight;
      recordActivityLine({ ts: ts, tag: 'BUILD', cls: 'recv', text: message });
    } else {
      var cls = kind === 'ok' ? 'send' : 'err';
      var line = { ts: ts, tag: 'BUILD', cls: cls, text: message };
      appendLogLineTo(host, line);
      recordActivityLine(line);
    }
  }
  function monitorButtonEl(kind) { return kind === 'telnet' ? $('monitor-telnet-btn') : $('monitor-serial-btn'); }
  function renderMonitorButtons() {
    ['serial', 'telnet'].forEach(function (kind) {
      var btn = monitorButtonEl(kind);
      var st = monitorState[kind];
      var label = kind === 'telnet' ? 'Telnet' : 'Serial';
      removeClass(btn, 'on');
      if (st.connecting) {
        btn.textContent = label + '…';
        btn.disabled = true;
      } else if (st.connected) {
        btn.textContent = 'Disconnect ' + label;
        btn.disabled = false;
        addClass(btn, 'on');
      } else {
        btn.textContent = 'Connect ' + label;
        btn.disabled = false;
      }
    });
  }
  // Manual toggle - the actual connected/disconnected truth still only ever
  // comes from pollMonitor() reading the relay's own status file (same
  // "click requests, poll decides" split as startCompiler()/stopCompiler()
  // vs pollCompiler(), see that section's own comment on why: a click's
  // result here just reports whether the REQUEST succeeded, not that the
  // state settled - pollMonitor() picks up the real state within one 300ms
  // tick either way, including the case where suspend_for_flash() drops
  // this same connection again moments later.
  function toggleMonitor(kind) {
    var st = monitorState[kind];
    if (st.connecting) return;
    st.connecting = true;
    renderMonitorButtons();
    if (st.connected) {
      Net.monitorDisconnect(kind, function (result) {
        st.connecting = false;
        appendMonitorLine(kind, (result && result.message) || 'Disconnect failed.');
        renderMonitorButtons();
      });
    } else {
      Net.monitorConnect(kind, function (result) {
        st.connecting = false;
        if (result && result.ok) { st.connected = true; st.sinceSeq = 0; }
        appendMonitorLine(kind, (result && result.message) || 'Connect failed.');
        renderMonitorButtons();
      });
    }
  }
  // Always polled (not gated on monitorState.*.connected the way
  // compilerPollTick gates pollCompiler on compilerState.running) - a flash
  // silently drops and later restores a connection entirely on the relay
  // side (see MonitorManager.suspend_for_flash()/resume_after_flash()), so
  // this is what notices either half of that without the user having
  // touched a button at all.
  function pollMonitor() {
    var result = Net.monitorStatusFromFile();
    if (!result) return;
    ['serial', 'telnet'].forEach(function (kind) {
      var data = result[kind];
      var st = monitorState[kind];
      if (data.connected && !st.connected) st.sinceSeq = 0;   // fresh connection - relay's own seq restarts from 1 too
      var newLines = data.lines.filter(function (l) { return l.seq > st.sinceSeq; });
      if (newLines.length) st.sinceSeq = newLines[newLines.length - 1].seq;
      newLines.forEach(function (line) { appendMonitorLine(kind, line.message); });
      if (data.connected !== st.connected && !st.connecting) {
        st.connected = data.connected;
        renderMonitorButtons();
      }
    });
  }
  // Splits `text` into an array of {text, cls?, color?} runs by repeatedly
  // slicing whatever's left over after each pattern below claims its
  // matches (see splitHighlight()) - a segment already claimed by an
  // earlier, more specific pattern (color: an IP, a hex/RGB triplet) is
  // never re-scanned by a later, broader one (a plain number), which is
  // why order matters here: most specific first. Patterns/formats are the
  // ones the firmware actually prints (see AppLink.cpp's termMsgLog()/Diag*
  // dumps, Led.cpp, Globals.cpp's EFFECT_NAMES/MODE_NAMES, and
  // _rmk_Diffuser's Log.cpp/Strip.cpp/_rmk_Diffuser_DEF.h - both boards'
  // on/off wording is inconsistent case (some "ON", some "on"), hence the
  // case-insensitive 'i' flag on those).
  var HIGHLIGHT_PATTERNS = [
    // IPv4 address, e.g. "192.168.1.202"
    { re: '\\b\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\b', flags: 'g', style: function (m) { return { cls: 'tok-ip' }; } },
    // "#RRGGBB" hex color (Diffuser's Log.cpp/Strip.cpp dumps, e.g. "dual ->
    // #AABBCC / #DDEEFF" - 'g' catches both in one line)
    { re: '#[0-9A-Fa-f]{6}\\b', flags: 'g', style: function (m) { return { color: m[0] }; } },
    // "[r,g,b]" bracketed triplet (AppLink.cpp's DiagLed dump / MOTION_SetColor)
    { re: '\\[\\s*(\\d{1,3})\\s*,\\s*(\\d{1,3})\\s*,\\s*(\\d{1,3})\\s*\\]', flags: 'g',
      style: function (m) {
        var r = parseInt(m[1], 10), g = parseInt(m[2], 10), b = parseInt(m[3], 10);
        if (r > 255 || g > 255 || b > 255) return null;
        return { color: 'rgb(' + r + ',' + g + ',' + b + ')' };
      } },
    // "r=[N(N)] g=[N(N)] b=[N(N)]" per-channel trace (Led.cpp) - commanded value first
    { re: 'r=\\[(\\d{1,3})(?:\\(\\d{1,3}\\))?\\]\\s*g=\\[(\\d{1,3})(?:\\(\\d{1,3}\\))?\\]\\s*b=\\[(\\d{1,3})(?:\\(\\d{1,3}\\))?\\]', flags: 'gi',
      style: function (m) { return { color: 'rgb(' + m[1] + ',' + m[2] + ',' + m[3] + ')' }; } },
    // "[ERR]"/"[WRN]" severity tag (SmartTV termMsgLog()'s LEVEL_NAMES,
    // Diffuser LOG::logMsg()'s "[ERR|INF] [TAG] message" wrapper) - the one
    // thing worth flagging on sight regardless of which device printed it.
    // INF/DBG/SEC/GAP left unstyled on purpose: everything is INF-ish most
    // of the time, coloring the common case would just be noise.
    { re: '\\[(ERR|WRN)\\]', flags: 'g', style: function (m) { return { cls: m[1] === 'ERR' ? 'tok-off' : 'tok-num' }; } },
    // Plain-English error/warning words - arduino-cli/gcc/linker output
    // (compiler.py's own quiet-mode passthrough only shows a raw build line
    // at all if it contains one of these) doesn't use bracketed tags.
    { re: '\\b(error|errors|failed|fail)\\b', flags: 'gi', style: function () { return { cls: 'tok-off' }; } },
    { re: '\\b(warning|warnings|warn)\\b', flags: 'gi', style: function () { return { cls: 'tok-num' }; } },
    // Strip effect/power-mode names (Globals.cpp EFFECT_NAMES/MODE_NAMES,
    // _rmk_Diffuser_DEF.h DIF_EFFECT_NAMES/MODE_NAMES), motion/test-mode
    // sources (MOTION_NAME, TestModeName), RTC state, + telnet verbosity
    { re: '\\b(STATIC|FADE|PULSE|RANDOM|RAINBOW|SPARKLE|FIRE|BOUNCE|CONFETTI|DUAL|CONT|AUTOOFF|DYNAMIC|SOLID|NORMAL|DEBUG|VERBOSE|COM|BED|UDPRAW|DIFFUSER|LUX|RETRY|RETRYING)\\b', flags: 'gi',
      style: function () { return { cls: 'tok-mode' }; } },
    { re: '\\b(ON|ENABLED|OK|UP)\\b', flags: 'gi', style: function () { return { cls: 'tok-on' }; } },
    { re: '\\b(OFF|DISABLED|DOWN)\\b', flags: 'gi', style: function () { return { cls: 'tok-off' }; } },
    // Plain numeric value (uptime figures, dBm, byte counts, brightness,
    // percentages, elapsed seconds, ...) - no trailing \b: a digit run
    // directly followed by a unit letter (uptime's "12d 03h 45m 06s",
    // "48s left", ...) has no word-boundary between the digit and the
    // letter (both count as \w), so requiring one there missed exactly the
    // most common case - confirmed live via a cscript test harness against
    // real firmware log lines before this shipped.
    { re: '\\b\\d+(\\.\\d+)?', flags: 'g', style: function () { return { cls: 'tok-num' }; } }
  ];
  function splitHighlight(segments, pattern) {
    var out = [];
    segments.forEach(function (seg) {
      if (seg.cls || seg.color) { out.push(seg); return; }   // already claimed by an earlier, more specific pattern
      var text = seg.text;
      var rx = new RegExp(pattern.re, pattern.flags);
      var last = 0, m;
      while ((m = rx.exec(text))) {
        var styled = pattern.style(m);
        if (styled) {
          if (m.index > last) out.push({ text: text.slice(last, m.index) });
          styled.text = m[0];
          out.push(styled);
          last = m.index + m[0].length;
        }
        if (m[0].length === 0) rx.lastIndex++;   // defensive - none of the patterns above can actually zero-match
      }
      if (last < text.length) out.push({ text: text.slice(last) });
      else if (last === 0 && text.length === 0) out.push({ text: '' });
    });
    return out;
  }
  function highlightTokens(text) {
    var segments = [{ text: text }];
    HIGHLIGHT_PATTERNS.forEach(function (p) { segments = splitHighlight(segments, p); });
    return segments;
  }
  function appendHighlighted(host, text) {
    highlightTokens(text).forEach(function (seg) {
      if (!seg.text) return;
      if (seg.cls) { host.appendChild(el('span', seg.cls, seg.text)); }
      else if (seg.color) { var span = el('span', 'tok-color', seg.text); span.style.color = seg.color; host.appendChild(span); }
      else { host.appendChild(document.createTextNode(seg.text)); }
    });
  }
  // Only the [TAG] itself carries the source color (orange/cyan, same as
  // FuZzAPP_FlashConsole.pyw's own tag_config()) - the message runs through
  // highlightTokens() instead of being tinted as one flat color, so a
  // status/value/color the firmware actually printed reads as itself.
  // Activity panel/SaveLog (recordActivityLine) stay plain text with the
  // old whole-line tint (.log-line.serial/.telnet in app.css) - that view
  // is a compact history, not meant to be read token-by-token the way the
  // live console is.
  function appendMonitorLine(kind, message) {
    var host = $('dashboard-console');
    if (host.firstChild && hasClass(host.firstChild, 'result-empty')) clear(host);
    var stick = isNearBottom(host);
    var ts = hhmmss();
    var row = el('div', 'log-line');
    row.appendChild(el('span', 'log-ts', ts));
    row.appendChild(el('span', 'mon-tag ' + kind, '[' + (kind === 'telnet' ? 'TELNET' : 'SERIAL') + '] '));
    appendHighlighted(row, message);
    host.appendChild(row);
    if (stick) host.scrollTop = host.scrollHeight;
    recordActivityLine({ ts: ts, tag: kind === 'telnet' ? 'TELNET' : 'SERIAL', cls: kind, text: message });
  }
  function addAction(container, label, fn, cls) { var b = el('button', cls || '', label); b.addEventListener('click', fn); container.appendChild(b); return b; }
  function findSpec(id) { var t = COMMAND_TABLES[state.activeDevice]; for (var i = 0; i < t.length; i++) if (t[i].id === id) return t[i]; return null; }
  function fire(spec, payload, vals) {
    if (!spec) return;
    if (spec.confirm && !window.confirm(spec.confirm)) return;
    var dk = state.activeDevice;
    Engine.send(dk, spec, payload, vals, function (result) {
      absorbEntries(dk, result.entries || []);
      renderHero();
    });
  }

  /* -------------------------------------------------------- quick test row */
  function renderQuickTestRow() {
    var host = $('quicktest-row'); clear(host);
    var specs = COMMAND_TABLES[state.activeDevice].filter(function (s) { return s.section.toLowerCase().indexOf('test mode') !== -1; });
    var any = false;
    specs.forEach(function (spec) {
      var options = spec.direct_buttons ? spec.direct_buttons :
        (spec.params && spec.params.length === 1 && spec.params[0].type === 'enum' ?
          spec.params[0].options.map(function (opt) { var v = {}; v[spec.params[0].key] = opt[0]; return [spec.build(v), opt[1]]; }) : null);
      if (!options) return;
      options.forEach(function (opt) {
        any = true;
        var b = el('button', '', spec.label.replace(/[^A-Za-z0-9_]/g, '').slice(0, 18) + ' ' + opt[1]);
        b.addEventListener('click', function () { fire(spec, opt[0], {}); });
        host.appendChild(b);
      });
    });
    if (any) removeClass($('quicktest-fab'), 'hidden'); else { addClass($('quicktest-fab'), 'hidden'); closeQuickCommands(); }
  }

  /* -------------------------------------------------------------- tiles */
  function renderTileGrid() {
    var host = $('tile-grid'); clear(host);
    var list = COMMAND_TABLES[state.activeDevice];
    var bySection = {}, order = [];
    list.forEach(function (spec) {
      if (spec.section.toLowerCase().indexOf('test mode') !== -1) return;
      if (spec.id === 'DebugFlagsQuery') return;   // internal-only - fired directly by openDebugFlagsSheet(), not its own tile
      if (!bySection[spec.section]) { bySection[spec.section] = []; order.push(spec.section); }
      bySection[spec.section].push(spec);
    });
    order.forEach(function (sec) {
      var meta = categoryMeta(sec);
      var hex = categoryColorHex(meta.color);
      var tile = el('button', 'tile');
      tile.type = 'button';
      var badgeEl = el('div', 'tile-badge', meta.badge);
      badgeEl.style.color = hex;
      badgeEl.style.background = hexToRgba(hex, 0.18);
      tile.appendChild(badgeEl);
      var iconEl = el('div', 'icon', meta.icon);
      iconEl.style.color = hex;
      tile.appendChild(iconEl);
      tile.appendChild(el('div', 'name', meta.title));
      var isDebugFlags = sec === 'UDP :8472 - debug flags';
      tile.addEventListener('click', function () {
        if (isDebugFlags) openDebugFlagsSheet(bySection[sec]);
        else openSheet(meta.title, bySection[sec], hex, meta.icon);
      });
      host.appendChild(tile);
    });
  }

  /* --------------------------------------------------------------- sheet */
  function openSheet(title, specs, colorHex, icon) {
    $('sheet-title').textContent = title;
    $('sheet-title').style.borderLeft = colorHex ? ('4px solid ' + colorHex) : '';
    $('sheet-title').style.paddingLeft = colorHex ? '10px' : '';
    var body = $('sheet-body'); clear(body);
    var allItems = [];
    specs.forEach(function (spec) {
      var item = el('div', 'cmd-item');
      if (colorHex) item.style.borderLeft = '3px solid ' + colorHex;
      var head = el('div', 'cmd-item-head');
      if (icon) {
        var iconChip = el('div', 'cmd-item-icon', icon);
        if (colorHex) { iconChip.style.color = colorHex; iconChip.style.background = hexToRgba(colorHex, 0.14); }
        head.appendChild(iconChip);
      }
      var textWrap = el('div', 'cmd-item-text');
      textWrap.appendChild(el('span', 'name', spec.name || spec.label));
      textWrap.appendChild(el('span', 'label', spec.label));
      head.appendChild(textWrap);
      var body2 = el('div', 'cmd-item-body');
      var built = false;
      head.addEventListener('click', function () {
        var willOpen = !hasClass(item, 'open');
        allItems.forEach(function (other) { if (other !== item) removeClass(other, 'open'); });
        if (willOpen) addClass(item, 'open'); else removeClass(item, 'open');
        if (willOpen && !built) { built = true; buildCommandBody(body2, spec); }
      });
      item.appendChild(head); item.appendChild(body2);
      body.appendChild(item);
      allItems.push(item);
    });
    addClass($('sheet'), 'open');
    removeClass($('sheet-scrim'), 'hidden');
  }
  function closeSheet() { removeClass($('sheet'), 'open'); addClass($('sheet-scrim'), 'hidden'); debugFlagsRefresh = null; }

  /* ------------------------------------------------------ log flags sheet */
  // Mirrors the Android app's single "LOG FLAGS" popup: one row per module,
  // grouped under NETWORK/VISUAL/SENSOR/SYSTEM headers, each with a 3-way
  // Off/Normal/Verbose segmented control instead of the generic collapsible
  // command-list openSheet() uses for every other category - a module's
  // state is one tap, not "expand this row, then pick a button".
  function openDebugFlagsSheet(specs) {
    $('sheet-title').textContent = 'Log flags';
    $('sheet-title').style.borderLeft = '';
    $('sheet-title').style.paddingLeft = '';
    var body = $('sheet-body'); clear(body);

    // Banner pinned above the rows - shows what's in flight / what just
    // happened. locked disables every segment (pointer-events + JS guard,
    // belt-and-suspenders since this engine's pointer-events support is
    // one of the less battle-tested bits here) from the moment the sheet
    // opens (loading current state) and from the moment any single tap
    // fires a command, until that specific request's outcome is known -
    // one change confirmed before the next one can start, same as asked.
    var banner = el('div', 'dbgflag-banner');
    body.appendChild(banner);
    var locked = false;
    function setLocked(v) {
      locked = v;
      rows.forEach(function (r) {
        r.segs.forEach(function (s) { s.style.pointerEvents = v ? 'none' : ''; s.style.opacity = v ? '0.4' : ''; });
      });
    }
    function showBanner(kind, text) { banner.className = 'dbgflag-banner ' + kind; banner.textContent = text; }

    var byGroup = {}, order = ['network', 'visual', 'sensor', 'system'];
    specs.forEach(function (spec) {
      if (!byGroup[spec.module_group]) byGroup[spec.module_group] = [];
      byGroup[spec.module_group].push(spec);
    });

    var rows = [];   // {spec, segs: [offEl, normEl, verbEl], hex}
    var SEG_LABEL = ['Off', 'Normal', 'Verbose'];
    order.forEach(function (g) {
      if (!byGroup[g]) return;
      var meta = DBG_FLAG_GROUP_META[g];
      var hex = categoryColorHex(meta.color);
      var header = el('div', 'dbgflag-group-header', meta.label);
      header.style.color = hex;
      body.appendChild(header);

      byGroup[g].forEach(function (spec) {
        var row = el('div', 'dbgflag-row');
        row.appendChild(el('span', 'dbgflag-name', spec.module_name));
        var segWrap = el('span', 'dbgflag-segs');
        var segs = ['off', 'norm', 'verb'].map(function (label) { return el('span', 'dbgflag-seg', label); });
        segs.forEach(function (segEl, segState) {
          segEl.addEventListener('click', function () {
            if (locked) return;
            var normal = segState >= 1 ? 1 : 0, verbose = segState >= 2 ? 1 : 0;
            var what = spec.module_name + ' -> ' + SEG_LABEL[segState];
            renderSegState(segs, segState, hex);   // optimistic - confirmed/corrected below
            setLocked(true);
            showBanner('wait', what + '...');
            var payload = Proto.packSetDebugFlags(spec.module_idx, normal, verbose);
            Engine.send('smarttv', spec, payload, {}, function (result) {
              absorbEntries('smarttv', result.entries || []);
              renderHero();
              if (result.ackKind === 'ok') showBanner('ok', what + ' - accepted');
              else showBanner('fail', what + ' - ' + (result.ackKind || 'no reply').toUpperCase());
              setLocked(false);
            });
          });
          segWrap.appendChild(segEl);
        });
        row.appendChild(segWrap);
        body.appendChild(row);
        rows.push({ spec: spec, segs: segs, hex: hex });
      });
    });

    function refreshAll() {
      var nMask = lastKnown.smarttv.debugNormalMask, vMask = lastKnown.smarttv.debugVerboseMask;
      if (nMask == null || vMask == null) return;
      rows.forEach(function (r) {
        var bit = r.spec.module_idx;
        var st = ((vMask >> bit) & 1) ? 2 : (((nMask >> bit) & 1) ? 1 : 0);
        renderSegState(r.segs, st, r.hex);
      });
    }
    debugFlagsRefresh = refreshAll;

    addClass($('sheet'), 'open');
    removeClass($('sheet-scrim'), 'hidden');

    // Initial load is locked exactly like a per-row change - DEBUG_FLAGS_QUERY
    // is ack=NONE (see protocol_table.json), so success here means "a
    // TELEM_DEBUG_FLAGS reply actually came back", not a formal ACK -
    // same entries.length check buildDiffuserHistory() uses for its own
    // no-formal-ack query.
    setLocked(true);
    showBanner('wait', 'Loading current flags...');
    Engine.send('smarttv', findSpec('DebugFlagsQuery'), '', {}, function (result) {
      absorbEntries('smarttv', result.entries || []);
      renderHero();
      if ((result.entries || []).length) showBanner('ok', 'Flags loaded');
      else showBanner('fail', 'Could not load flags - ' + (result.ackKind || 'no reply').toUpperCase());
      setLocked(false);
    });
  }

  /* Highlights segs[state] (0=off, 1=normal, 2=verbose), dims the other two -
   * same intensity ramp as the app's _renderSegmentState() (MainActivity.java):
   * off = neutral grey, normal = group color at low alpha, verbose = group
   * color at higher alpha with near-white text. */
  function renderSegState(segs, segState, hex) {
    segs.forEach(function (segEl, i) {
      if (i !== segState) { segEl.style.background = 'transparent'; segEl.style.color = '#8a8880'; return; }
      if (segState === 0) { segEl.style.background = '#33312c'; segEl.style.color = '#b7b4ac'; return; }
      if (segState === 1) { segEl.style.background = hexToRgba(hex, 0.27); segEl.style.color = hex; return; }
      segEl.style.background = hexToRgba(hex, 0.75); segEl.style.color = '#f2f2ee';
    });
  }

  function openQuickCommands() { addClass($('quicktest-panel'), 'open'); }
  function closeQuickCommands() { removeClass($('quicktest-panel'), 'open'); }

  function buildCommandBody(host, spec) {
    var deviceKey = state.activeDevice;
    host.appendChild(el('div', 'cmd-item-desc', spec.desc || ''));

    if (spec.custom_panel === 'diffuser_history') { buildDiffuserHistory(host, spec, deviceKey); return; }
    if (spec.custom_panel === 'settings_write') { buildSettingsWrite(host, spec, deviceKey); return; }

    var controls = {}, previewEl;
    var resultBox = el('div', 'result-box'); resultBox.appendChild(el('div', 'result-empty', '—'));

    function updatePreview() {
      if (!previewEl || spec.direct_buttons) return;
      try { previewEl.textContent = Engine.toHex(spec.build(Controls.collect(spec, controls))) || '(empty payload)'; } catch (e) { previewEl.textContent = '(invalid)'; }
    }

    if (spec.params && spec.params.length) controls = Controls.buildForm(host, spec, updatePreview);

    var chip = el('span', 'chip-status', '—');
    if (spec.direct_buttons) {
      var row = el('div', 'direct-row');
      spec.direct_buttons.forEach(function (opt) {
        var b = el('button', '', opt[1]);
        b.addEventListener('click', function () {
          if (spec.confirm && !window.confirm(spec.confirm)) return;
          doSend(spec, deviceKey, opt[0], {}, chip, resultBox);
        });
        row.appendChild(b);
      });
      host.appendChild(row);
      host.appendChild(chip);
    } else {
      var pv = el('div', 'preview-box');
      previewEl = el('span', '', ''); pv.appendChild(previewEl);
      host.appendChild(pv);
      updatePreview();
      var sendRow = el('div', 'send-row');
      var sendBtn = el('button', 'send-btn', 'Send');
      sendBtn.addEventListener('click', function () {
        if (spec.confirm && !window.confirm(spec.confirm)) return;
        var vals = Controls.collect(spec, controls);
        doSend(spec, deviceKey, spec.build(vals), vals, chip, resultBox);
      });
      sendRow.appendChild(sendBtn); sendRow.appendChild(chip);
      host.appendChild(sendRow);
    }
    host.appendChild(resultBox);
  }

  function doSend(spec, deviceKey, payload, vals, chip, resultBox) {
    chip.textContent = 'sending…';
    Engine.send(deviceKey, spec, payload, vals, function (result) {
      chip.textContent = result.ackKind || (result.text ? 'replied' : 'no reply');
      ResultView.render(resultBox, spec, result, vals);
      absorbEntries(deviceKey, result.entries || []);
      renderHero();
    });
  }

  /* ------------------------------------------------ refill history (real) */
  function buildDiffuserHistory(host, spec, deviceKey) {
    var status = el('div', 'cmd-item-desc', 'Loading…');
    host.appendChild(status);
    var list = el('div', '');
    host.appendChild(list);

    var readSpec = { id: '__dh_read', opcode: 'DIFFUSER_HISTORY_QUERY', transport: 'udp', timeout_ms: 4500 };
    var delSpec = { id: '__dh_del', opcode: 'DIFFUSER_HISTORY_REMOVE', transport: 'udp', timeout_ms: 4500 };

    function fetchAndRender() {
      status.textContent = 'Loading…';
      Engine.send(deviceKey, readSpec, '', {}, function (result) {
        if (result.ackKind === 'timeout' || result.ackKind === 'error' || !(result.entries || []).length) {
          status.textContent = 'Could not read history (' + result.ackKind + ')';
          clear(list);
          return;
        }
        var minutes = ResultView.parseDiffuserHistory(result.entries[0].parsed.payload);
        status.textContent = minutes.length + ' of 10 cycles';
        renderRows(minutes);
      });
    }
    function renderRows(minutes) {
      clear(list);
      if (!minutes.length) { list.appendChild(el('div', 'result-empty', 'No refill cycles recorded yet.')); return; }
      minutes.forEach(function (mins, i) {
        var row = el('div', 'dh-row');
        row.appendChild(el('div', 'dh-index', '#' + (i + 1)));
        row.appendChild(el('div', 'dh-value', Engine.fmtDurationMin(mins)));
        var del = el('button', 'dh-remove', 'Remove ✕');
        del.addEventListener('click', function () {
          if (!window.confirm("Remove entry #" + (i + 1) + ' (' + Engine.fmtDurationMin(mins) + ")? Everything after it shifts down to fill the gap. This can't be undone.")) return;
          status.textContent = 'Removing #' + (i + 1) + '…';
          Engine.send(deviceKey, delSpec, Proto.packDiffuserHistoryRemove(i), {}, function () { fetchAndRender(); });
        });
        row.appendChild(del);
        list.appendChild(row);
      });
    }
    fetchAndRender();
  }

  /* ------------------------------------------------- write setting (real) */
  function buildSettingsWrite(host, spec, deviceKey) {
    var byIdx = {}; EE_SETTINGS_TABLE.forEach(function (row) { byIdx[row[0]] = row; });
    var select = document.createElement('select'); select.className = 'ctl-select';
    EE_SETTINGS_TABLE.forEach(function (row) { select.appendChild(new Option(hexb(row[0], 2) + '  ' + row[6], String(row[0]))); });
    var selRow = el('div', 'ctl-row'); selRow.appendChild(el('div', 'ctl-label', 'Setting'));
    var sw = el('div', 'ctl-widget'); sw.appendChild(select); selRow.appendChild(sw);
    host.appendChild(selRow);

    var curRow = el('div', 'ctl-row'); curRow.appendChild(el('div', 'ctl-label', 'Current on device'));
    var curWidget = el('div', 'ctl-widget');
    var curVal = el('span', 'chip-status', 'reading…');
    var refreshBtn = el('button', 'chip-status', 'Refresh ⟳');
    curWidget.appendChild(curVal); curWidget.appendChild(document.createTextNode(' ')); curWidget.appendChild(refreshBtn);
    curRow.appendChild(curWidget);
    host.appendChild(curRow);

    var valueHost = el('div', ''); host.appendChild(valueHost);
    var pv = el('div', 'preview-box'); var previewEl = el('span', ''); pv.appendChild(previewEl); host.appendChild(pv);
    var chip = el('span', 'chip-status', '—');
    var sendRow = el('div', 'send-row'); var sendBtn = el('button', 'send-btn', 'Send');
    sendRow.appendChild(sendBtn); sendRow.appendChild(chip); host.appendChild(sendRow);
    var resultBox = el('div', 'result-box'); resultBox.appendChild(el('div', 'result-empty', '—')); host.appendChild(resultBox);

    function currentIdx() { return parseInt(select.value, 10); }
    function formatCur(idx, val) {
      var row = byIdx[idx];
      if (row[2] === 'switch') return val ? 'ON' : 'OFF';
      if (row[2] === 'select') return val + '  ' + (row[7][val] != null ? row[7][val] : val);
      return String(val);
    }

    var valueCtrl = null;
    function rebuildValueControl(initial) {
      clear(valueHost);
      var idx = currentIdx(), row = byIdx[idx];
      var cur = initial != null ? initial : row[3];
      var wrap = el('div', 'ctl-row'); wrap.appendChild(el('div', 'ctl-label', row[6]));
      var widget = el('div', 'ctl-widget'); wrap.appendChild(widget);
      if (row[2] === 'switch') {
        var btn = el('button', 'ctl-toggle', cur ? 'ON' : 'OFF'); var checked = !!cur;
        if (checked) addClass(btn, 'on');
        btn.addEventListener('click', function () { checked = !checked; if (checked) addClass(btn, 'on'); else removeClass(btn, 'on'); btn.textContent = checked ? 'ON' : 'OFF'; updatePv(); });
        widget.appendChild(btn);
        valueCtrl = { get: function () { return checked ? 1 : 0; }, setFromDevice: function (v) { checked = !!v; if (checked) addClass(btn, 'on'); else removeClass(btn, 'on'); btn.textContent = checked ? 'ON' : 'OFF'; } };
      } else if (row[2] === 'select') {
        var sel = document.createElement('select'); sel.className = 'ctl-select';
        row[7].forEach(function (name, i) { sel.appendChild(new Option(i + '  ' + name, String(i))); });
        sel.value = String(cur); sel.addEventListener('change', updatePv);
        widget.appendChild(sel);
        valueCtrl = { get: function () { return parseInt(sel.value, 10); }, setFromDevice: function (v) { sel.value = String(v); } };
      } else {
        var rw = el('div', 'ctl-range');
        var input = document.createElement('input'); input.type = 'range'; input.min = row[4]; input.max = row[5]; input.value = cur;
        var vl = el('span', 'ctl-range-value', String(cur));
        // Both 'input' and 'change' - Trident (IE11, which mshta hosts) can
        // fire 'input' on a range slider inconsistently while dragging; see
        // controls.js's buildField() for the same fix and full reasoning.
        var onRangeInput = function () { vl.textContent = input.value; updatePv(); };
        input.addEventListener('input', onRangeInput);
        input.addEventListener('change', onRangeInput);
        rw.appendChild(input); rw.appendChild(vl); widget.appendChild(rw);
        valueCtrl = { get: function () { return parseInt(input.value, 10); }, setFromDevice: function (v) { input.value = v; vl.textContent = String(v); } };
      }
      valueHost.appendChild(wrap);
      updatePv();
    }
    function updatePv() { previewEl.textContent = 'SETTINGS_WRITE  id=' + currentIdx() + ' val=' + valueCtrl.get(); }

    var readSpec = { id: '__setread', opcode: 'SETTINGS_READ_ONE', transport: 'udp', ack: false };
    function fetchCurrent() {
      var idx = currentIdx();
      curVal.textContent = 'reading…';
      Engine.send(deviceKey, readSpec, Proto.packSettingsReadOne(idx), {}, function (result) {
        if (idx !== currentIdx()) return; // setting changed while this read was in flight
        var entry = (result.entries || []).filter(function (e) { return e.parsed.ok && e.parsed.opcodeName === 'TELEM_SETTINGS_ONE'; })[0];
        if (!entry) { curVal.textContent = 'read failed (' + result.ackKind + ')'; return; }
        var d = Proto.unpackTelemSettingsOne(entry.parsed.payload);
        if (d.id !== idx) { curVal.textContent = 'read failed (index mismatch)'; return; }
        curVal.textContent = formatCur(idx, d.value);
        if (valueCtrl) { valueCtrl.setFromDevice(d.value); updatePv(); }
      });
    }
    refreshBtn.addEventListener('click', fetchCurrent);
    select.addEventListener('change', function () { rebuildValueControl(null); fetchCurrent(); });
    rebuildValueControl(null);
    fetchCurrent();

    var writeSpec = { id: '__setwrite', opcode: 'SETTINGS_WRITE', transport: 'udp' };
    sendBtn.addEventListener('click', function () {
      var idx = currentIdx(), val = valueCtrl.get();
      chip.textContent = 'sending…';
      Engine.send(deviceKey, writeSpec, byteStr([idx, val]), {}, function (result) {
        chip.textContent = result.ackKind;
        ResultView.render(resultBox, {}, result, {});
        window.setTimeout(fetchCurrent, 800);
      });
    });
  }

  /* --------------------------------------------------------- activity panel */
  function openActivity() {
    addClass($('activity-panel'), 'open');
    state.unread = 0; updateBadge();
    renderActivityLog();
  }
  function closeActivity() { removeClass($('activity-panel'), 'open'); }
  function renderActivityLog() {
    var host = $('activity-log'); clear(host);
    activityLines.forEach(appendActivityLine);
  }
  // Only re-pins to the bottom if the view was already there right before
  // this line landed - if the user's scrolled up reading something, a new
  // line arriving shouldn't yank them back down out from under them. Same
  // "was_at_bottom" check FuZzAPP_FlashConsole.pyw's own _log() uses
  // (text_widget.yview()[1] >= 0.999) before every insert; a few px of
  // slack here instead of an exact 0 since scrollHeight/clientHeight can be
  // off by a rounding pixel or two even while visually flush.
  function isNearBottom(host) { return host.scrollHeight - host.scrollTop - host.clientHeight < 4; }
  function appendLogLineTo(host, line) {
    var stick = isNearBottom(host);
    var row = el('div', 'log-line ' + (line.cls || 'sys'));
    row.appendChild(el('span', 'log-ts', line.ts));
    row.appendChild(document.createTextNode('[' + line.tag + '] ' + line.text));
    host.appendChild(row);
    if (stick) host.scrollTop = host.scrollHeight;
  }
  function appendActivityLine(line) { appendLogLineTo($('activity-log'), line); }

  /* ------------------------------------------------------ dashboard console */
  // Always-visible mirror of the same Engine.subscribeLog() feed the
  // Activity panel uses (see boot()) - not filtered by state.activeDevice,
  // so it shows Diffuser and SmartTV traffic interleaved regardless of
  // which one's selected up top, without needing the Activity panel open.
  // Deliberately separate from activityLines/the Activity panel (☰) - that
  // one is the full UDP/TCP command log; this one is reserved for compiler
  // output and live Serial/Telnet console text (matching the "Console"
  // section _rmk_Compiler/FuZzAPP_FlashConsole.pyw already has), neither of
  // which exists yet on the HTA side - so it's an honest empty state for
  // now rather than showing traffic it isn't actually meant to carry.
  // Also serves as the Clear button's handler (see boot()) - just wipes
  // back to this same empty state.
  function renderDashboardConsole() {
    var host = $('dashboard-console'); clear(host);
    host.appendChild(el('div', 'result-empty', 'No compiler or console output yet.'));
  }

  /* --------------------------------------------------------------- raw box */
  // Raw box now sends a raw HEX PAYLOAD under a chosen opcode name, not raw
  // ASCII text - the wire format is binary now, so a free-text field alone
  // can't express a frame. "envelope" here means "wrap with a real v1 frame
  // header/CRC" (checked) vs. "fire the hex bytes onto the wire completely
  // unwrapped" (unchecked) - useful for testing malformed-frame handling.
  function renderRawTransport() {
    var device = Engine.devices[state.activeDevice];
    var sel = $('raw-transport'); clear(sel);
    sel.appendChild(new Option('UDP :' + device.udpPort, 'udp'));
    if (device.hasConsole) sel.appendChild(new Option('Telnet :' + device.telnetPort, 'telnet'));
    var opSel = $('raw-opcode');
    if (opSel) {
      clear(opSel);
      var names = []; for (var k in Proto.Opcode) if (Proto.Opcode.hasOwnProperty(k)) names.push(k);
      names.sort();
      names.forEach(function (n) { opSel.appendChild(new Option(n + ' (0x' + hexb(Proto.Opcode[n], 2) + ')', n)); });
    }
  }
  function hexToByteStr(hex) {
    hex = (hex || '').replace(/[^0-9A-Fa-f]/g, '');
    var s = '';
    for (var i = 0; i + 1 < hex.length; i += 2) s += String.fromCharCode(parseInt(hex.substr(i, 2), 16));
    return s;
  }
  function sendRaw() {
    var deviceKey = state.activeDevice, device = Engine.devices[deviceKey];
    var payloadHex = $('raw-payload').value;
    var transport = $('raw-transport').value;
    var tag = deviceKey === 'diffuser' ? 'DIF' : 'TV';
    if (transport === 'udp') {
      var envelope = $('raw-envelope').checked;
      var opcodeName = $('raw-opcode') ? $('raw-opcode').value : 'HELLO';
      var payload = hexToByteStr(payloadHex);
      var wire;
      if (envelope) {
        var s = Engine.nextSeq();
        wire = Engine.buildFrame(Proto.Opcode[opcodeName], s, Proto.Flag.ACK_REQ, payload);
        Engine.logAppend(tag, 'send', 'UDP(raw) > ' + device.ip + ' [' + opcodeName + '] seq=' + s + ' ' + Engine.toHex(payload) + ' [framed]');
      } else {
        wire = payload;
        Engine.logAppend(tag, 'send', 'UDP(raw) > ' + device.ip + ' ' + Engine.toHex(payload) + ' [unframed bytes]');
      }
      Net.sendUdp(device.ip, device.udpPort, wire, device.timeoutMs, function (result) {
        if (result.status === 'OK') {
          for (var i = 0; i < result.replies.length; i++) Engine.logAppend(tag, 'recv', 'UDP(raw) < ' + Engine.describeFrame(Engine.parseFrame(result.replies[i])));
        } else {
          Engine.logAppend(tag, 'err', 'UDP(raw) < ' + result.status + (result.message ? (': ' + result.message) : ''));
        }
      });
    } else {
      var text = $('raw-payload').value;
      Engine.logAppend(tag, 'send', 'TCP(raw) > ' + device.ip + ':' + device.telnetPort + ' ' + text);
      Net.sendTcp(device.ip, device.telnetPort, text, device.timeoutMs + 300, function (result) {
        if (result.status === 'OK') Engine.logAppend(tag, 'recv', 'TCP(raw) < ' + (result.replies[0] || '(empty)'));
        else Engine.logAppend(tag, 'err', 'TCP(raw) < ' + result.status + (result.message ? (': ' + result.message) : ''));
      });
    }
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', boot); else boot();
})();
