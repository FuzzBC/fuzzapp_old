/* controls.js - param-control builder for LEDsTools.hta. Ported from the
 * mockups' shared/controls.js with two IE11/Trident-safety changes:
 *   - classList.toggle(cls, force) -> explicit add()/remove() (the 2-arg
 *     form isn't reliable on IE11's classList)
 *   - hexcolor doesn't use <input type="color"> (no native colour picker
 *     in Trident) - instead: a hex text field, a preview swatch, and a
 *     canvas-based saturation/value square + hue strip (drag to pick,
 *     kept in sync both ways with the hex field), the closest thing to a
 *     real colour picker Trident's actually capable of rendering
 * Same param TYPES as before (enum/range/number/checkbox/hexcolor/ledmask
 * /text), same theme-neutral .ctl-* class names app.css styles.
 *
 * File: controls.js
 * Description: Builds one DOM control per command-param type (enum,
 *              range, number, checkbox, hexcolor, ledmask, text) plus a
 *              full param form with enable_when dependency polling, and
 *              a helper to collect the current values back out.
 * Author: FuzzBC
 * Date: 2026-08-27
 */

var Controls = (function () {                                          // IIFE module exposing buildForm/collect/buildField on window.Controls
  'use strict';

  /**
   * Creates a DOM element with an optional class and text content.
   * @param {string} tag - element tag name.
   * @param {string} [cls] - CSS class name to assign.
   * @param {string} [text] - text content to append as a text node.
   * @returns {HTMLElement} the created element.
   */
  function el(tag, cls, text) {
    var e = document.createElement(tag);                                // create the bare element
    if (cls) e.className = cls;                                         // apply the class name, if given
    if (text != null) e.appendChild(document.createTextNode(text));    // append text content, if given
    return e;                                                           // hand back the finished element
  }
  /**
   * Repeats a character n times.
   * @param {string} ch - the character (or string) to repeat.
   * @param {number} n - how many times to repeat it.
   * @returns {string} the repeated string.
   */
  function repeat(ch, n) { var s = ''; for (var i = 0; i < n; i++) s += ch; return s; } // build up the string one repetition at a time
  /**
   * Adds or removes the 'on' CSS class (IE11-safe, avoids classList.toggle's 2-arg form).
   * @param {HTMLElement} elm - the element to modify.
   * @param {boolean} on - true to add the class, false to remove it.
   * @returns {void}
   */
  function setOn(elm, on) { if (on) elm.className = elm.className.replace(/\s*\bon\b/g, '') + ' on'; else elm.className = elm.className.replace(/\s*\bon\b/g, ''); } // strip any existing 'on' token first, then re-add it if needed

  // --- HSV <-> RGB, for the hexcolor picker (canvas SV square + hue strip) ---
  /**
   * Converts an HSV color to an RGB byte triplet.
   * @param {number} h - hue, degrees [0,360).
   * @param {number} s - saturation, [0,1].
   * @param {number} v - value/brightness, [0,1].
   * @returns {number[]} [r, g, b] each in [0,255].
   */
  function hsvToRgb(h, s, v) {
    var c = v * s, x = c * (1 - Math.abs((h / 60) % 2 - 1)), m = v - c, r, g, b; // chroma/intermediate/match values for the standard HSV->RGB formula
    if (h < 60)       { r = c; g = x; b = 0; }                          // hue sector 0: red-to-yellow
    else if (h < 120) { r = x; g = c; b = 0; }                          // hue sector 1: yellow-to-green
    else if (h < 180) { r = 0; g = c; b = x; }                          // hue sector 2: green-to-cyan
    else if (h < 240) { r = 0; g = x; b = c; }                          // hue sector 3: cyan-to-blue
    else if (h < 300) { r = x; g = 0; b = c; }                          // hue sector 4: blue-to-magenta
    else              { r = c; g = 0; b = x; }                          // hue sector 5: magenta-to-red
    return [Math.round((r + m) * 255), Math.round((g + m) * 255), Math.round((b + m) * 255)]; // add back the match value and scale to byte range
  }
  /**
   * Converts an RGB byte triplet to HSV.
   * @param {number} r - red channel, [0,255].
   * @param {number} g - green channel, [0,255].
   * @param {number} b - blue channel, [0,255].
   * @returns {{h:number,s:number,v:number}} hue [0,360), saturation/value [0,1].
   */
  function rgbToHsv(r, g, b) {
    r /= 255; g /= 255; b /= 255;                                       // normalise channels to [0,1]
    var max = Math.max(r, g, b), min = Math.min(r, g, b), d = max - min, h = 0; // value, chroma range, and default hue
    if (d !== 0) {                                                      // not a pure grey - compute a real hue
      if (max === r) h = 60 * (((g - b) / d) % 6);                     // red is the dominant channel
      else if (max === g) h = 60 * ((b - r) / d + 2);                  // green is the dominant channel
      else h = 60 * ((r - g) / d + 4);                                 // blue is the dominant channel
      if (h < 0) h += 360;                                              // wrap a negative hue back into [0,360)
    }
    return { h: h, s: max === 0 ? 0 : d / max, v: max };               // saturation is 0 for pure black to avoid a divide-by-zero
  }

  // Builds one param row into `container`, returns {key, get}.
  /**
   * Builds one param control row by type.
   * @param {HTMLElement} container - where to append the built row.
   * @param {Object} p - the param spec (key/label/type/default/min/max/options/enable_when/...).
   * @param {Function} onChange - callback fired whenever the control's value changes.
   * @returns {{key:string, get:Function}} the control's key and a getter for its current value.
   */
  function buildField(container, p, onChange) {
    var row = el('div', 'ctl-row');                                     // one labeled row per param
    row.appendChild(el('div', 'ctl-label', p.label));                  // the param's display label
    var widget = el('div', 'ctl-widget');                              // holds the actual input control(s)
    row.appendChild(widget);
    container.appendChild(row);                                        // add this row to the form

    var out = { key: p.key };                                          // result object, filled in below per type

    if (p.type === 'enum') {                                            // dropdown selector
      var select = document.createElement('select');                  // the native select element
      select.className = 'ctl-select';
      for (var oi = 0; oi < p.options.length; oi++) select.appendChild(new Option(p.options[oi][1], p.options[oi][0])); // one <option> per [value, label] pair
      select.value = p['default'];                                     // preselect the spec's default value
      select.addEventListener('change', onChange);                    // notify on selection change
      widget.appendChild(select);
      out.get = function () { return select.value; };                 // getter reads the current selection
    } else if (p.type === 'range') {                                   // slider with live min/value/max labels
      var rw = el('div', 'ctl-range');                                 // wraps the slider + its labels
      rw.appendChild(el('span', 'ctl-range-min', String(p.min)));      // static min-value label
      var input = document.createElement('input');                    // the native range slider
      input.type = 'range'; input.min = p.min; input.max = p.max; input.value = p['default']; // bounds and initial value
      var valueLabel = el('span', 'ctl-range-value', String(p['default'])); // live current-value label
      // Both 'input' and 'change' - Trident (IE11, which mshta hosts) can
      // fire 'input' on a range slider inconsistently while dragging
      // (confirmed live: the label and dependent preview stopped tracking
      // in real time), unlike a modern browser where 'input' alone is
      // reliable. 'change' is the fallback that always fires at least on
      // release; binding both costs nothing (same handler, same effect)
      // and guarantees liveness regardless of which one this environment
      // actually dispatches during the drag itself.
      var onRangeInput = function () { valueLabel.firstChild.nodeValue = input.value; onChange(); }; // shared handler for both events
      input.addEventListener('input', onRangeInput);                  // fires during drag on modern engines
      input.addEventListener('change', onRangeInput);                 // guaranteed fallback for Trident
      rw.appendChild(input); rw.appendChild(valueLabel); rw.appendChild(el('span', 'ctl-range-max', String(p.max))); // assemble slider + labels in order
      widget.appendChild(rw);
      out.get = function () { return parseInt(input.value, 10); };    // getter parses the slider's current value
    } else if (p.type === 'number') {                                  // plain numeric spinner input
      var num = document.createElement('input');                      // the native number input
      num.type = 'number'; num.className = 'ctl-number'; num.value = p['default']; num.min = p.min; num.max = p.max; // bounds and initial value
      num.addEventListener('input', onChange);                        // notify on every keystroke/spin
      widget.appendChild(num);
      out.get = function () { var n = parseInt(num.value, 10); return isNaN(n) ? (p.min || 0) : n; }; // fall back to min (or 0) on invalid/empty input
    } else if (p.type === 'checkbox') {                                 // ON/OFF toggle button (styled, not a native checkbox)
      var btn = el('button', 'ctl-toggle', p['default'] ? 'ON' : 'OFF'); // initial label reflects the default state
      var checked = !!p['default'];                                    // internal boolean state
      btn.type = 'button';                                              // prevent accidental form submission semantics
      setOn(btn, checked);                                              // apply the initial visual state
      btn.addEventListener('click', function () {
        checked = !checked; setOn(btn, checked); btn.firstChild.nodeValue = checked ? 'ON' : 'OFF'; onChange(); // flip state, repaint, relabel, notify
      });
      widget.appendChild(btn);
      out.get = function () { return checked; };                       // getter reads the internal boolean
      out.checkEl = btn;                                                // exposed so callers can style/inspect the button directly
    } else if (p.type === 'hexcolor') {                                 // hex text field + swatch + canvas colour picker
      var hw = el('div', 'ctl-color');                                 // wraps the swatch + hex text field
      var swatch = el('div', 'ctl-swatch');                            // colour preview block
      swatch.style.background = '#' + p['default'];                   // initial swatch colour
      var textInput = document.createElement('input');                // the editable hex text field
      textInput.type = 'text'; textInput.className = 'ctl-hex'; textInput.value = p['default'].toUpperCase(); textInput.maxLength = 6; // 6 hex chars, uppercase display
      hw.appendChild(swatch); hw.appendChild(textInput);              // swatch first, then the text field
      widget.appendChild(hw);

      // Canvas SV square + hue strip - the actual interactive way to pick
      // a color here (no native <input type="color"> in Trident, see file
      // header). Bidirectional sync with the hex field: typing hex moves
      // the markers, dragging on either canvas rewrites the hex text +
      // swatch.
      var SV_W = 180, SV_H = 110, HUE_W = 180, HUE_H = 16;             // fixed canvas dimensions for the SV square and hue strip
      var picker = el('div', 'ctl-picker');                            // wraps both canvases
      var svCanvas = document.createElement('canvas');                // saturation/value square canvas
      svCanvas.className = 'ctl-sv'; svCanvas.width = SV_W; svCanvas.height = SV_H;
      var hueCanvas = document.createElement('canvas');                // hue strip canvas
      hueCanvas.className = 'ctl-hue'; hueCanvas.width = HUE_W; hueCanvas.height = HUE_H;
      picker.appendChild(svCanvas); picker.appendChild(hueCanvas);     // SV square first, hue strip below it
      widget.appendChild(picker);
      var svCtx = svCanvas.getContext('2d'), hueCtx = hueCanvas.getContext('2d'); // 2D drawing contexts for each canvas

      /**
       * Parses a hex string to an RGB object.
       * @param {string} hex - 6-character hex string (no leading '#').
       * @returns {{r:number,g:number,b:number}} parsed channels, defaulting to 0 on a bad substring.
       */
      function hexToRgb(hex) {
        return { r: parseInt(hex.substr(0, 2), 16) || 0, g: parseInt(hex.substr(2, 2), 16) || 0, b: parseInt(hex.substr(4, 2), 16) || 0 }; // parse each 2-char pair independently
      }
      /**
       * Formats a byte as 2-digit uppercase hex.
       * @param {number} n - byte value, [0,255].
       * @returns {string} zero-padded 2-character uppercase hex string.
       */
      function byte2(n) { var s = n.toString(16).toUpperCase(); return s.length < 2 ? '0' + s : s; } // pad a single hex digit with a leading zero

      var hsv = { h: 0, s: 0, v: 1 };                                   // this picker's current HSV state, kept in sync with the hex field

      /**
       * Renders the hue strip canvas with its current-hue marker.
       * @returns {void}
       */
      function drawHue() {
        var grad = hueCtx.createLinearGradient(0, 0, HUE_W, 0);        // full-spectrum gradient across the strip's width
        ['#f00', '#ff0', '#0f0', '#0ff', '#00f', '#f0f', '#f00'].forEach(function (c, i) { grad.addColorStop(i / 6, c); }); // 7 evenly-spaced stops covering the hue wheel
        hueCtx.fillStyle = grad;
        hueCtx.fillRect(0, 0, HUE_W, HUE_H);                            // paint the gradient background
        var x = (hsv.h / 360) * HUE_W;                                  // marker x position for the current hue
        hueCtx.strokeStyle = '#fff'; hueCtx.lineWidth = 2;
        hueCtx.strokeRect(x - 2, 0, 4, HUE_H);                          // draw a thin white marker at that position
      }
      /**
       * Renders the saturation/value square canvas with its current-position marker.
       * @returns {void}
       */
      function drawSv() {
        var rgb = hsvToRgb(hsv.h, 1, 1);                                // fully-saturated, full-value colour for the current hue
        svCtx.fillStyle = 'rgb(' + rgb[0] + ',' + rgb[1] + ',' + rgb[2] + ')';
        svCtx.fillRect(0, 0, SV_W, SV_H);                               // base hue fill
        var gw = svCtx.createLinearGradient(0, 0, SV_W, 0);            // white-to-transparent gradient, left to right (saturation axis)
        gw.addColorStop(0, 'rgba(255,255,255,1)'); gw.addColorStop(1, 'rgba(255,255,255,0)');
        svCtx.fillStyle = gw; svCtx.fillRect(0, 0, SV_W, SV_H);         // overlay the saturation gradient
        var gb = svCtx.createLinearGradient(0, 0, 0, SV_H);            // transparent-to-black gradient, top to bottom (value axis)
        gb.addColorStop(0, 'rgba(0,0,0,0)'); gb.addColorStop(1, 'rgba(0,0,0,1)');
        svCtx.fillStyle = gb; svCtx.fillRect(0, 0, SV_W, SV_H);         // overlay the value gradient
        var mx = hsv.s * SV_W, my = (1 - hsv.v) * SV_H;                // marker position from the current s/v
        svCtx.beginPath(); svCtx.arc(mx, my, 6, 0, Math.PI * 2);
        svCtx.strokeStyle = '#fff'; svCtx.lineWidth = 2; svCtx.stroke(); // white outer ring for visibility on dark colours
        svCtx.beginPath(); svCtx.arc(mx, my, 7, 0, Math.PI * 2);
        svCtx.strokeStyle = 'rgba(0,0,0,.4)'; svCtx.lineWidth = 1; svCtx.stroke(); // faint dark ring for visibility on light colours
      }
      /**
       * Syncs HSV state to the hex field, swatch, and both canvases.
       * @returns {void}
       */
      function applyHsv() {
        var rgb = hsvToRgb(hsv.h, hsv.s, hsv.v);                       // convert the current HSV state to RGB
        var v = byte2(rgb[0]) + byte2(rgb[1]) + byte2(rgb[2]);        // assemble the 6-char hex string
        textInput.value = v;                                            // reflect it in the text field
        swatch.style.background = '#' + v;                             // and the preview swatch
        drawSv(); drawHue();                                            // repaint both canvases with the new markers
      }
      /**
       * Sets HSV state from a hex string.
       * @param {string} hex - 6-character hex string (no leading '#').
       * @returns {void}
       */
      function setFromHex(hex) {
        var c = hexToRgb(hex);                                          // parse the hex string to RGB
        hsv = rgbToHsv(c.r, c.g, c.b);                                 // convert to HSV, replacing the picker's state
        drawSv(); drawHue();                                            // repaint both canvases to match
      }
      /**
       * Wires mouse drag handling on a canvas.
       * @param {HTMLCanvasElement} canvas - the canvas to make draggable.
       * @param {Function} onMove - called with (x, y) canvas-local coordinates on every move.
       * @returns {void}
       */
      function dragOn(canvas, onMove) {
        /**
         * Computes drag position and invokes onMove.
         * @param {MouseEvent} ev - the mouse event driving this update.
         * @returns {void}
         */
        function move(ev) {
          var rect = canvas.getBoundingClientRect();                  // canvas's current screen position
          onMove(ev.clientX - rect.left, ev.clientY - rect.top);      // convert to canvas-local coordinates
          onChange();                                                   // notify that the value changed
        }
        canvas.addEventListener('mousedown', function (ev) {
          move(ev);                                                     // apply immediately on mousedown, not just subsequent moves
          document.addEventListener('mousemove', move);                // track the drag across the whole document
          document.addEventListener('mouseup', function up() {
            document.removeEventListener('mousemove', move);          // stop tracking once the button is released
            document.removeEventListener('mouseup', up);               // and remove this one-shot handler itself
          });
          ev.preventDefault();                                          // avoid text-selection/drag artifacts while dragging
        });
      }
      dragOn(svCanvas, function (x, y) {                                // SV square drag updates saturation/value
        hsv.s = Math.max(0, Math.min(1, x / SV_W));                    // clamp x-derived saturation to [0,1]
        hsv.v = Math.max(0, Math.min(1, 1 - y / SV_H));                // clamp y-derived value to [0,1] (inverted - top is bright)
        applyHsv();                                                      // sync the rest of the picker
      });
      dragOn(hueCanvas, function (x) {                                  // hue strip drag updates hue only
        hsv.h = Math.max(0, Math.min(359, (x / HUE_W) * 360));         // clamp x-derived hue to [0,359]
        applyHsv();                                                      // sync the rest of the picker
      });

      setFromHex(p['default'].toUpperCase());                         // seed the picker's initial HSV state from the default hex

      textInput.addEventListener('input', function () {
        var v = textInput.value.toUpperCase().replace(/[^0-9A-F]/g, '').slice(0, 6); // strip any non-hex characters, cap at 6 digits
        while (v.length < 6) v += '0';                                  // pad a short value with trailing zeros
        textInput.value = v;                                            // reflect the sanitised value back into the field
        swatch.style.background = '#' + v;                             // update the swatch to match
        setFromHex(v);                                                  // resync the picker's markers
        onChange();                                                      // notify that the value changed
      });
      out.get = function () { return textInput.value.toUpperCase(); }; // getter reads the current hex text
    } else if (p.type === 'ledmask') {                                  // zone-toggle LED selection control
      out = buildLedZones(widget, p, onChange);                        // delegate entirely to the zone-toggle builder
      out.key = p.key;                                                  // restore the param key (buildLedZones doesn't know it)
    } else {                                                             // fallback: plain text input
      var txt = document.createElement('input');                      // the native text input
      txt.type = 'text'; txt.className = 'ctl-text'; txt.value = p['default'] != null ? String(p['default']) : ''; // stringify the default, or blank if none
      txt.addEventListener('input', onChange);                        // notify on every keystroke
      widget.appendChild(txt);
      out.get = function () { return txt.value; };                    // getter reads the raw text value
    }

    if (p.enable_when) {                                                // this control is conditionally enabled based on another control
      row.setAttribute('data-enable-when', p.enable_when);            // mark the row for buildForm()'s dependency-polling loop
      widget.style.opacity = '.4'; widget.style.pointerEvents = 'none'; // start disabled-looking until the dependency is checked
    }
    return out;                                                         // hand back {key, get} (or the ledmask's own shape)
  }

  // Compact zone-toggle version of the LED mask (whole zone at a time, not
  // per-pixel) - same 61-char bitstring wire format, far less DOM.
  /**
   * Builds a zone-toggle LED mask control (whole zone at a time, not per-pixel).
   * @param {HTMLElement} container - where to append the built control.
   * @param {Object} p - the param spec, including a 61-char bitstring 'default'.
   * @param {Function} onChange - callback fired whenever any zone is toggled.
   * @returns {{get:Function}} a getter returning the current 61-char bitstring.
   */
  function buildLedZones(container, p, onChange) {
    var bits = (p['default'] || repeat('0', 61)).split('');           // per-pixel bit array, defaulting to all-off
    var wrap = el('div', 'ctl-zones');                                 // holds one chip button per zone
    LED_ZONES.forEach(function (zone) {                                 // walk every defined zone (from data.js)
      var name = zone[0], start = zone[1], count = zone[2];           // zone's label, starting bit index, and pixel count
      var chip = el('button', 'ctl-zone-chip', name);                 // one toggle button per zone
      chip.type = 'button';                                            // prevent accidental form submission semantics
      /**
       * Checks if a zone's bits are all set.
       * @returns {boolean} true only if every bit in this zone's range is '1'.
       */
      function isOn() { for (var i = 0; i < count; i++) if (bits[start + i] !== '1') return false; return true; } // any bit off means the zone reads as off
      /**
       * Refreshes chip's visual on state.
       * @returns {void}
       */
      function sync() { setOn(chip, isOn()); }                         // repaint the chip to match the underlying bits
      chip.addEventListener('click', function () {
        var on = !isOn();                                                // toggle the whole zone's state
        for (var i = 0; i < count; i++) bits[start + i] = on ? '1' : '0'; // set every bit in this zone's range
        sync(); onChange();                                              // repaint and notify
      });
      sync();                                                            // set the chip's initial visual state
      wrap.appendChild(chip);
    });
    container.appendChild(wrap);
    return { get: function () { return bits.join(''); } };             // getter reassembles the full bitstring
  }

  /**
   * Builds full param form, wires enable_when polling.
   * @param {HTMLElement} container - where to append every param row.
   * @param {Object} spec - the command spec, with a `params` array.
   * @param {Function} onChange - callback fired whenever any control's value changes.
   * @returns {Object.<string, {key:string, get:Function}>} map of param key to its built control.
   */
  function buildForm(container, spec, onChange) {
    var controls = {};                                                  // key -> built control, returned to the caller
    (spec.params || []).forEach(function (p) { controls[p.key] = buildField(container, p, onChange); }); // build one row per param
    var deps = container.querySelectorAll('[data-enable-when]');       // every row that depends on another control's value
    if (deps.length) {                                                  // only bother polling if something actually depends on something
      window.setInterval(function () {
        for (var i = 0; i < deps.length; i++) {                        // walk every dependent row each tick
          var depKey = deps[i].getAttribute('data-enable-when');      // the control key this row depends on
          var dep = controls[depKey];                                  // that control's built object
          if (!dep) continue;                                           // dependency not found - skip (defensive)
          var on = dep.get();                                           // the dependency's current (boolean-ish) value
          var widget = deps[i].querySelector('.ctl-widget');          // this row's actual input widget
          if (widget) { widget.style.opacity = on ? '1' : '.4'; widget.style.pointerEvents = on ? '' : 'none'; } // enable/disable visually and interactively
        }
      }, 250);                                                          // poll 4x/second - cheap and responsive enough for a form
    }
    return controls;                                                    // hand back every built control, keyed by param
  }

  /**
   * Reads current values from built controls.
   * @param {Object} spec - the command spec, with a `params` array.
   * @param {Object} controls - the controls map returned by buildForm().
   * @returns {Object.<string, *>} map of param key to its current value.
   */
  function collect(spec, controls) {
    var vals = {};                                                      // key -> current value, returned to the caller
    (spec.params || []).forEach(function (p) { vals[p.key] = controls[p.key].get(); }); // read every param's current value via its getter
    return vals;                                                        // hand back the complete value set
  }

  return { buildForm: buildForm, collect: collect, buildField: buildField }; // public module surface
})();
