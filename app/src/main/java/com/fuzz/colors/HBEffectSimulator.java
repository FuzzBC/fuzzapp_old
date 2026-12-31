package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        HBEffectSimulator.java
 * Description: Alias: HBFx, owned by LEDManager. Why this exists: the
 *              SmartTV firmware drives 178 physical "heartbeat" (HB)
 *              LEDs, but the wire protocol collapses all 178 into a
 *              single logical slot (LED_HB) and never transmits
 *              brightness - only RGB hue at physical pixel #0. That
 *              means chase/sweep/pulse/sparkle HB effects the firmware
 *              is animating are structurally invisible to the app in
 *              realtime. Instead of trying to receive them, this class
 *              locally re-runs the same effect algorithms the firmware
 *              runs (mirrors HB::T_EFFECT_HB_1..14 and
 *              TV::T_EFFECT_H_FadeOn/CenterBloom/LinearSweep/QuadPoint
 *              in _FuZzAPP_SmartTV_R4.ino), seeded only from the
 *              configured effect id/speed settings (32/33/34) and the
 *              current HB colour(s), and paints the result onto
 *              HeartbeatPatternView's 18 segments.
 *
 *              Simplifications vs. firmware (no equivalent data
 *              available client-side):
 *                - No lux sensor: firmware's getLuxBrightness/
 *                  getLuxAdaptInc/Delay adaptive scaling is skipped;
 *                  BASE_BR is used as a fixed stand-in for
 *                  HB::HB_GetBaseBr().
 *                - No per-pixel "TargetColor" buffer: every effect's
 *                  base hue is derived on the fly from
 *                  LED_Color[LED_HB] (or the dual-colour context LEDs
 *                  when HB dual-colour is active), matching what the
 *                  firmware's TargetColor effectively holds for HB
 *                  pixels.
 *                - Only 18 of the 178 virtual pixels are ever displayed
 *                  (the same proportional sample points
 *                  HeartbeatPatternView already uses), so effects that
 *                  light a single random pixel (sparkle, aurora,
 *                  glitch) are visible only when that random pixel
 *                  happens to land on a sampled index - an accurate
 *                  reflection of "look at only these 18 spots on a
 *                  178-LED strip", not an approximation.
 *
 *              Redraw throttling: internal state is stepped every tick
 *              at the effect's real cadence, but the 18-segment view is
 *              only repainted every 5 ticks or 300ms elapsed (whichever
 *              first), so LED-by-LED effects don't repaint the view on
 *              every single simulated pixel step.
 *
 *              Motion + RANDOM COLOR: a special case, not one of the
 *              mirrored firmware effects above. T_EFFECT_MOTION_ON's
 *              phase-0 prep (_FuZzAPP_SmartTV_R4.ino) assigns an
 *              *independent* random colour to every one of the 178
 *              physical HB pixels - genuinely random per-pixel, not one
 *              colour repeated - and the single-slot wire protocol only
 *              ever reports one of those 178 draws back. There is no
 *              real colour data to mirror here, so onMotionChanged()
 *              doesn't try: it just paints each of the 18 preview
 *              segments its own fresh local random colour once, when
 *              motion is triggered (COM/BED) with the RANDOM COLOR
 *              setting on, and leaves that pattern static (no ongoing
 *              re-randomize loop) until motion ends - purely so the app
 *              visibly reflects "HB is random right now" instead of
 *              showing a single static (and essentially arbitrary)
 *              swatch.
 * Author:      FuzzBC
 * Date:        2026-08-23
 */

import android.graphics.Color;                                        // ARGB packing for the rendered segment colors

import android.os.Handler;                                            // schedules every simulated effect tick
import android.os.Looper;                                             // main looper reference for the Handler

import java.util.Random;                                              // random source for every stochastic effect

public class HBEffectSimulator {                                      // locally replays the firmware's HB effect animations

    private static final int NUM  = 178;      // LED_HB_NUM             // total virtual HB pixel count, mirrors firmware
    // HB's physical center is NOT at NUM/2 - the real strip is wired with an
    // uneven pixel count on each side of true center (81 left / 97 right).
    // Mirrors firmware Globals.h's LED_HB_LEFT_NUM/LED_HB_RIGHT_NUM - keep
    // both in sync if the real wiring ever changes.
    private static final int LEFT  = 81;         // LED_HB_LEFT_NUM        // HB pixel count from true center to the left end
    private static final int RIGHT = NUM - LEFT; // LED_HB_RIGHT_NUM       // HB pixel count from true center to the right end (97)

    /** Fixed stand-in for the firmware's lux-adapted HB::HB_GetBaseBr() - full intensity so effects read clearly. */
    private static final int BASE_BR = 255;                           // fixed base brightness stand-in

    private static final int REDRAW_EVERY_N_TICKS = 5;                // repaint the view at most every N ticks
    private static final long REDRAW_EVERY_MS = 300;                  // or at most every this many milliseconds

    /** Fixed stand-in for the firmware's SMOOTH_CHANGE_TICK_MS/dynamicInc()
        (Led.cpp) - this simulator is a local, self-contained preview that
        never talks to real hardware, so it never needed the settings
        (ids 23/24, TV ON # BR/CL DELAY/INCREMENTAL) it used to read; those
        are gone now that the firmware computes both dynamically instead of
        reading a fixed EE value. Originally kept at the old fixed defaults
        (15ms / 4) to match the firmware's old fixed-step timing - bumped
        the increment since the firmware now steps distance-proportionally
        (faster than the old fixed rate for most transitions), so the local
        preview had fallen noticeably behind how fast the real TV-on
        sequence actually completes. */
    private static final int TV_ON_STEP_DELAY_MS = 5;                 // fixed per-tick delay for the TV-on sequence
    private static final int TV_ON_STEP_INC = 6;                      // fixed per-tick brightness increment for the TV-on sequence

    /** effectKind sentinel for the motion+random local pattern (see class-level note). */
    private static final int EFFECT_KIND_MOTION_RANDOM = -2;          // sentinel effectKind value for motion-random mode

    /**
     * Client-side pacing floor for effects whose per-pixel step (EFFECT SPEED,
     * setting 33) reads too fast to follow on an 18-segment preview: WhiteMove,
     * TravelingShadow, ExpandingRaindrops, Colors, ShootingStarRandom,
     * StochasticPlasma, DigitalRain, DualPulse. Their one-shot pause/settle
     * delays (already several seconds) are left untouched.
     */
    private static final int SLOW_MULTIPLIER = 4;                     // multiplier applied to EFFECT SPEED for slow effects
    private static final int SLOW_MIN_MS = 150;                       // floor delay for slow effects, ms

    private static final int[] WHITE = {255, 255, 255};               // pure white, used by the WhiteMove effect
    private static final int[][] SPARK_COLORS = {                      // preset rainbow palette for the sparkle-pop flash
            {255,   0,   0}, {  0, 255,   0}, {  0,   0, 255}, {255, 255,   0},
            {255,   0, 255}, {  0, 255, 255}, {255, 255, 255},
    };

    private final LEDManager LED;                                     // LED manager reference, for real HB colors
    private final StatusManager STS;                                  // status manager reference (constructor-injected, unused directly)
    private final SettingsManager SET;                                // settings manager reference, for effect id/speed settings
    private final HeartbeatPatternView view;                          // the view this class paints into
    private final Handler handler = new Handler(Looper.getMainLooper()); // schedules every simulated tick
    private final Random rnd = new Random();                          // random source for every stochastic effect

    /** Persistent virtual-strip brightness (0..255), reused across ticks. */
    private final int[] curBr = new int[NUM];                         // per-pixel brightness state, persists across ticks

    // Generic per-effect scratch state, mirrors firmware TASK.Phase/ParamA/ParamB
    // and HB::State.Phase/ParamA - reset whenever a (sub-)effect (re)starts.
    private long taskPhase, taskParamA, taskParamB;                   // generic idle-effect scratch state
    private long hbPhase, hbParamA;                                   // generic TV-on-sequence scratch state

    /** Which colorAt() branch is active: idle effect id (1-14), or -1 during the TV-on sequence. */
    private int effectKind = -1;                                     // active effect kind, drives colorAt()'s dispatch

    private boolean running = false;                                  // true while any effect is currently animating
    private boolean tvOnSequenceActive = false;                       // true while the one-shot TV-on sequence is running
    private boolean lastTvOn = false;                                 // last-seen TV on/off state, for edge detection
    private boolean ambilightOn = false;                              // true while Ambilight/UDPRAW owns HB
    private boolean motionActive = false;                             // true while motion (COM/BED) is currently triggered
    private int activeIdleEffect = -1;                                // idle effect id currently looping, -1 if none

    private long ticksSinceRedraw = 0;                                // ticks elapsed since the last view repaint
    private long lastRedrawAt = 0;                                    // timestamp of the last view repaint

    /**
     * Creates the simulator, wired to the view it paints into and the
     * subsystems it reads live state from.
     *
     * @param led  LEDManager instance, for real HB colors.
     * @param sts  StatusManager instance.
     * @param set  SettingsManager instance, for effect id/speed settings.
     * @param view The HeartbeatPatternView this class paints into.
     */
    public HBEffectSimulator(LEDManager led, StatusManager sts, SettingsManager set, HeartbeatPatternView view) { // stores the subsystem/view references
        this.LED = led;                                                 // store the LED manager reference
        this.STS = sts;                                                 // store the status manager reference
        this.SET = set;                                                 // store the settings manager reference
        this.view = view;                                               // store the target view reference
    }

    /**
     * Reports whether any effect is currently animating.
     *
     * @returns true while an effect is currently animating.
     */
    public boolean isActive() {                                     // reports whether any effect is currently animating
        return running;                                                // current running flag
    }

    // ==================================================================
    // Trigger hooks
    // ==================================================================

    /**
     * Called from StatusManager.applyStatus() with the freshly-decoded TV state.
     * Only the rising edge (TV turning on) is special-cased to replay the TV-on
     * HB sequence - the idle effect itself is NOT gated on TV power state (this
     * matches the firmware: HB::StartEffect() only checks ambilight/UDPRAW, never
     * TV on/off), so it keeps looping/responding to setting changes either way.
     *
     * @param tvOn New TV on/off state.
     * @returns void — may start the TV-on sequence or restart the idle loop as a side effect.
     */
    public void onTvOnChanged(boolean tvOn) {                       // reacts to a TV on/off state change
        boolean turnedOn = tvOn && !lastTvOn;                           // true only on the rising edge (off -> on)
        lastTvOn = tvOn;                                                 // remember the new state for the next call
        if (ambilightOn) return; // Ambilight/UDPRAW owns HB while capturing

        if (turnedOn) { startTvOnSequence(); return; }                 // replay the TV-on HB sequence
        if (!tvOnSequenceActive) restartIdleIfNeeded();                // otherwise ensure the idle loop matches current settings
    }

    /**
     * Called from StatusManager.applyStatus() with the freshly-decoded Ambilight
     * (UDPRAW) state. Firmware disables the HB effect entirely while UDPRAW is
     * capturing (HB::StartEffect() bails on UDPRAW::State.Status), so this stops
     * the simulator outright - LED mirrors HB to the COM/BED/LAMP average instead
     * (see LEDManager._updateHBFromAmbientZones()). Resumes normal behaviour once
     * Ambilight turns back off.
     *
     * @param on New Ambilight/UDPRAW on/off state.
     * @returns void — stops or resumes the simulator as a side effect.
     */
    public void onAmbilightChanged(boolean on) {                    // reacts to an Ambilight/UDPRAW on/off state change
        if (on == ambilightOn) return;                                  // no real change
        ambilightOn = on;                                               // commit the new state
        if (on) stop();                                                  // Ambilight just took over - stop the simulator
        else restartIdleIfNeeded();                                     // Ambilight just released - resume the idle loop
    }

    /**
     * Called from DataReceive._recvSettings() when a settings packet confirms an
     * HB effect setting was applied. Reacts to id 32 (idle EFFECT) immediately,
     * regardless of TV state, so picking a new effect and getting the device's
     * confirmation echo updates the HB button right away. Speed (33) is read
     * live every tick already; 34 only matters on the next TV-on transition.
     *
     * @param settingId The setting id that was just applied.
     * @returns void — may restart the idle loop as a side effect.
     */
    public void onHBSettingChanged(int settingId) {                 // reacts to a confirmed HB-related setting change
        if (settingId != SET.SET_HB_Effect) return;                    // only the idle EFFECT setting matters here
        if (ambilightOn || tvOnSequenceActive) return; // let Ambilight / the one-shot TV-on animation own HB
        restartIdleIfNeeded();                                          // restart the idle loop with the new effect id
    }

    /**
     * Called from StatusManager.applyStatus() with whether motion is
     * currently triggered (STS_Motion.COM or .BED). See the class-level note
     * for why this shows a local random flicker instead of trying to mirror
     * firmware's real (untransmittable) per-pixel colours.
     *
     * @param active New motion active/inactive state.
     * @returns void — may start/stop the motion-random pattern as a side effect.
     */
    public void onMotionChanged(boolean active) {                   // reacts to a motion active/inactive state change
        motionActive = active;                                         // commit the new state
        if (ambilightOn) return; // Ambilight/UDPRAW owns HB while capturing - firmware doesn't run motion effects then either
        refreshMotionRandomState();                                    // re-evaluate whether the motion-random pattern should be running
    }

    /**
     * Called from DataReceive._recvSettings() when a settings packet confirms
     * the MOTION RANDOM COLOR setting (id 10) was applied - so toggling it
     * while motion is already active starts/stops the flicker immediately.
     *
     * @returns void — may start/stop the motion-random pattern as a side effect.
     */
    public void onMotionRandomSettingChanged() {                    // reacts to a confirmed MOTION RANDOM COLOR setting change
        if (ambilightOn) return;                                       // Ambilight owns HB right now
        refreshMotionRandomState();                                    // re-evaluate whether the motion-random pattern should be running
    }

    // ==================================================================
    // Lifecycle
    // ==================================================================

    /**
     * Ensures the idle loop matches the current effect setting, starting/
     * stopping/restarting it as needed. No-op while Ambilight or an active
     * motion-random pattern owns HB.
     *
     * @returns void — starts, stops, or restarts the idle loop as needed as a side effect.
     */
    private void restartIdleIfNeeded() {                            // (re)starts the idle loop to match the current effect setting
        if (ambilightOn) return;                                        // Ambilight owns HB right now
        // Motion owns HB right now - onTvOnChanged() re-fires on every status
        // packet (not just a real TV edge, since StatusManager.applyStatus()
        // calls it whenever ANY field in the packet changed), so without this
        // guard an unrelated refresh while motion was still active would fall
        // through to here and reset the motion-random paint back to flat.
        // Only refreshMotionRandomState()'s own teardown may clear it.
        if (running && effectKind == EFFECT_KIND_MOTION_RANDOM) return; // motion-random pattern owns HB right now
        int idleEff = SET.getHBEffectValue();                          // the currently-configured idle effect id
        if (idleEff <= 0) {                                             // effect set to "static"
            if (running) stop(); // effect set to static - stop and fall back to the normal static/dual paint
            return;                                                     // nothing more to do
        }
        if (running && !tvOnSequenceActive && idleEff == activeIdleEffect) return; // already running the right effect
        startIdleLoop();                                                // (re)start the idle loop with the current effect
    }

    /**
     * Starts or stops the motion-random pattern to match current motion + setting state.
     *
     * @returns void — starts or stops the motion-random pattern as needed as a side effect.
     */
    private void refreshMotionRandomState() {                       // starts/stops the motion-random pattern as needed
        boolean wantRandom = motionActive && SET.getMotionRandomColorValue() != 0; // should the pattern be running right now
        boolean alreadyRandom = running && effectKind == EFFECT_KIND_MOTION_RANDOM; // is it already running
        if (wantRandom) {                                               // should be running
            if (!alreadyRandom) startMotionRandom();                    // start it if it isn't already
            return;                                                     // nothing more to do
        }
        if (alreadyRandom) {                                            // should NOT be running, but currently is
            // Motion ended / setting turned off - explicitly release ownership
            // BEFORE calling restartIdleIfNeeded(), otherwise its own guard
            // above (correctly) refuses to touch an active motion-random view.
            stopInternal();                                              // stop the tick loop without the full teardown
            effectKind = -1;                                             // release ownership so restartIdleIfNeeded() can act
            activeIdleEffect = -1;                                       // invalidate the cached idle effect id
            restartIdleIfNeeded();                                       // resume the normal idle loop
        }
    }

    /**
     * Starts the motion-random pattern, taking over from whatever else is
     * running (matches firmware: motion's phase-0 fades everything to black
     * first, overriding any in-flight effect). Paints each segment its own
     * random colour once and leaves it there - no ongoing animation - until
     * motion ends or the setting changes (see refreshMotionRandomState()).
     *
     * @returns void — starts the motion-random pattern as a side effect.
     */
    private void startMotionRandom() {                              // starts the motion-random pattern, one-shot per trigger
        stopInternal();                                                 // stop whatever else was running
        resetFrameState();                                              // reset per-effect scratch state
        effectKind = EFFECT_KIND_MOTION_RANDOM;                        // mark this as the active pattern
        activeIdleEffect = -1; // invalidate so restartIdleIfNeeded() doesn't think the old idle effect is still current
        tvOnSequenceActive = false;                                     // not part of the TV-on sequence
        running = true;                                                 // mark as running
        renderMotionRandomFrame();                                     // paint the one-shot random frame
    }

    /**
     * Paints each of the 18 preview segments its own fresh random colour at
     * full brightness, once - see the class-level note on why this doesn't
     * try to mirror firmware's actual (untransmittable) per-pixel random
     * draws, just visibly flags "HB is random right now". Mirrors the frame
     * average into BOTH real HB halves via setHbColorFallback() so the
     * static/dual fallback has a recent (single, since there's no real
     * dual data behind a random preview) colour instead of a stale one once
     * this stops - unlike maybeRedraw() below, which no longer does this
     * for the other effects since their colours already come from the real
     * wire-60/61 cache and don't need a synthetic fallback.
     *
     * @returns void — paints the one-shot random frame as a side effect.
     */
    private void renderMotionRandomFrame() {                        // paints the one-shot random frame across all 18 segments
        int[] indices = HeartbeatPatternView.PIXEL_INDICES;            // the 18 sampled pixel indices
        long sumR = 0, sumG = 0, sumB = 0;                              // running channel sums, for the fallback average
        for (int seg = 0; seg < indices.length; seg++) {                // walk every visible segment
            int r = rnd.nextInt(256), g = rnd.nextInt(256), b = rnd.nextInt(256); // fresh random color for this segment
            view.setSegmentColor(seg, Color.argb(255, r, g, b));        // paint it
            sumR += r; sumG += g; sumB += b;                            // accumulate for the average
        }
        int n = indices.length;                                        // number of segments averaged
        LED.setHbColorFallback((int) (sumR / n), (int) (sumG / n), (int) (sumB / n)); // stash the average as HB's fallback color
    }

    /**
     * Starts the one-shot TV-on HB sequence, then hands off to the idle
     * loop once it completes.
     *
     * @returns void — starts the TV-on sequence as a side effect.
     */
    private void startTvOnSequence() {                              // starts the one-shot TV-on HB sequence
        stopInternal();                                                 // stop whatever else was running
        resetFrameState();                                              // reset per-effect scratch state
        effectKind = -1;                                                // TV-on sequence uses colorAt()'s default branch
        hbPhase = 1; hbParamA = 0;                                      // initialize the TV-on sequence's phase state
        tvOnSequenceActive = true;                                      // mark the one-shot sequence as active
        running = true;                                                 // mark as running
        final int hbEff = clamp(SET.getTvOnHBEffectValue(), 0, 3);     // clamp the configured TV-on effect id
        tvOnStep(hbEff);                                                 // kick off the first tick
    }

    /**
     * Starts the idle effect loop for the currently-configured effect id.
     *
     * @returns void — starts the idle loop as a side effect.
     */
    private void startIdleLoop() {                                  // starts the idle effect loop
        stopInternal();                                                 // stop whatever else was running
        int idleEff = SET.getHBEffectValue();                          // the currently-configured idle effect id
        activeIdleEffect = idleEff;                                     // remember which effect is now active
        if (idleEff <= 0 || idleEff > 14) {                             // out of the valid effect range
            LED.onHBEffectSimulatorStopped();                           // fall back to the normal static/dual paint
            return;                                                     // nothing more to do
        }
        resetFrameState();                                              // reset per-effect scratch state
        effectKind = idleEff;                                           // mark this as the active effect kind
        tvOnSequenceActive = false;                                     // not part of the TV-on sequence
        running = true;                                                 // mark as running
        idleStep(idleEff);                                              // kick off the first tick
    }

    /**
     * Stops the simulator entirely and falls back to the normal static/dual paint.
     *
     * @returns void — stops the simulator as a side effect.
     */
    public void stop() {                                            // stops the simulator entirely
        stopInternal();                                                 // stop the tick loop
        activeIdleEffect = -1;                                          // invalidate the cached idle effect id
        LED.onHBEffectSimulatorStopped();                               // tell LEDManager to repaint the normal view
    }

    /**
     * Stops the tick loop without notifying LEDManager - used internally
     * when a new effect is about to take over immediately.
     *
     * @returns void — stops the tick loop as a side effect.
     */
    private void stopInternal() {                                  // stops the tick loop without the full teardown
        handler.removeCallbacksAndMessages(null);                       // cancel any pending scheduled tick
        running = false;                                                // clear the running flag
        tvOnSequenceActive = false;                                     // clear the TV-on sequence flag
    }

    /**
     * Resets every per-effect scratch state field to its zero value.
     *
     * @returns void — resets scratch state as a side effect.
     */
    private void resetFrameState() {                                // resets every per-effect scratch state field
        java.util.Arrays.fill(curBr, 0);                               // clear every pixel's brightness
        taskPhase = 0; taskParamA = 0; taskParamB = 0;                 // clear idle-effect scratch state
        hbPhase = 0; hbParamA = 0;                                      // clear TV-on-sequence scratch state
        ticksSinceRedraw = 0; lastRedrawAt = 0;                         // clear redraw-throttle state
    }

    // ==================================================================
    // Tick dispatchers
    // ==================================================================

    /**
     * Dispatches one idle-effect tick to the matching stepX() method,
     * repaints if due, then reschedules itself.
     *
     * @param effId The idle effect id (1-14).
     * @returns void — steps the effect and reschedules the next tick as a side effect.
     */
    private void idleStep(final int effId) {                       // dispatches one idle-effect tick and reschedules
        if (!running) return;                                           // stopped since this was scheduled
        int delay;                                                      // this tick's resulting delay before the next one
        switch (effId) {                                                 // dispatch to the matching effect's step function
            case 1:  delay = stepWhiteMove();          break;
            case 2:  delay = stepHeartbeat();           break;
            case 3:  delay = stepRandomFade();           break;
            case 4:  delay = stepTravelingShadow();       break;
            case 5:  delay = stepExpandingRaindrops();     break;
            case 6:  delay = stepColors();                  break;
            case 7:  delay = stepShootingStar();             break;
            case 8:  delay = stepSparklingPop();              break;
            case 9:  delay = stepGlidingAurora();              break;
            case 10: delay = stepGlitchMatrix();                break;
            case 11: delay = stepPlasma();                       break;
            case 12: delay = stepDigitalRain();                   break;
            case 13: delay = stepDualPulse();                      break;
            case 14: delay = stepRainbowWave();                     break;
            default: return;                                          // unknown effect id, nothing to do
        }
        maybeRedraw();                                                  // repaint the view if throttling allows it
        handler.postDelayed(() -> idleStep(effId), Math.max(1, delay)); // reschedule the next tick
    }

    /**
     * Dispatches one TV-on-sequence tick to the matching stepX() method,
     * repaints if due, and hands off to the idle loop once the sequence completes.
     *
     * @param hbEff The configured TV-on HB effect id (0-3).
     * @returns void — steps the sequence and reschedules or hands off as a side effect.
     */
    private void tvOnStep(final int hbEff) {                       // dispatches one TV-on-sequence tick
        if (!running) return;                                           // stopped since this was scheduled
        boolean done;                                                   // whether the sequence has fully completed
        switch (hbEff) {                                                 // dispatch to the matching sequence's step function
            case 1:  done = stepCenterBloom();  break;
            case 2:  done = stepLinearSweep();  break;
            case 3:  done = stepQuadPoint();    break;
            default: done = stepFadeOn();       break;
        }
        maybeRedraw();                                                  // repaint the view if throttling allows it
        if (done) {                                                     // the sequence has fully completed
            tvOnSequenceActive = false;                                  // clear the one-shot flag
            startIdleLoop(); // firmware hands off to HB::StartEffect() once the TV-on sequence completes
            return;                                                     // don't reschedule this dispatcher
        }
        int delay = TV_ON_STEP_DELAY_MS;                                // fixed per-tick delay for this sequence
        handler.postDelayed(() -> tvOnStep(hbEff), Math.max(1, delay)); // reschedule the next tick
    }

    // ==================================================================
    // Idle HB effects (HB::T_EFFECT_HB_1..14)
    // ==================================================================

    /**
     * Effect 1: WhiteMove - a moving 3-pixel white dot travels the strip
     * over the base colour, then pauses before looping.
     *
     * @returns Delay before the next tick, ms.
     */
    private int stepWhiteMove() {                                  // effect 1: moving 3-pixel white dot
        int speed = slowSpeed();                                        // paced delay for this effect
        if (taskPhase <= 1) {                                            // still in the travel phase
            taskPhase = 1;                                                // stay in the travel phase
            long d1 = taskParamA;                                        // current dot position
            for (int i = 0; i < NUM; i++) curBr[i] = BASE_BR;           // base colour shows at full brightness everywhere
            if (d1 >= NUM) {                                             // dot reached the end of the strip
                taskPhase = 2;                                            // enter the pause phase
                return rndBetween(5000, 10000);                          // long randomized pause
            }
            taskParamA = d1 + 1;                                        // advance the dot by one pixel
            return speed;                                                // paced delay for the next step
        }
        taskParamA = 0;                                                 // reset the dot to the start
        taskPhase = 1;                                                  // return to the travel phase
        return speed;                                                   // paced delay for the next step
    }

    /**
     * Effect 2: Heartbeat - a sine-shaped brightness "beat" plays 2-5
     * times, then pauses.
     *
     * @returns Delay before the next tick, ms.
     */
    private int stepHeartbeat() {                                  // effect 2: sine-shaped heartbeat pulse
        if (taskPhase == 0 && taskParamA == 0) hbPhase = rndBetween(2, 5); // roll how many beats this cycle plays
        int angle = (int) taskParamA;                                  // current angle within the beat's sine sweep
        int curBrVal = BASE_BR;                                         // default brightness while resting between beats
        if (taskPhase < hbPhase) {                                      // still beating
            double rad = Math.toRadians(angle);                         // convert the angle to radians
            curBrVal = BASE_BR / 2 + (int) ((BASE_BR / 2) * Math.sin(rad)); // sine-shaped brightness for this angle
        }
        curBrVal = clamp(curBrVal, 0, 255);                             // clamp into a valid brightness range
        for (int i = 0; i < NUM; i++) curBr[i] = curBrVal;              // apply uniformly across the strip

        if (taskPhase < hbPhase) {                                      // still beating
            angle += 20;                                                 // advance the sweep angle
            int delay;                                                   // this tick's resulting delay
            if (angle >= 180) { angle = 0; taskPhase++; delay = rndBetween(60, 150); } // one beat finished, brief pause before the next
            else delay = 15;                                             // fast sweep step within a beat
            taskParamA = angle;                                         // store the advanced angle
            return delay;                                                // return this tick's delay
        }
        taskPhase = 0; taskParamA = 0;                                  // reset for the next cycle's beat count roll
        return rndBetween(1500, 4500);                                  // long pause between heartbeat cycles
    }

    /**
     * Effect 3: RandomFade - a randomly-sized, randomly-positioned band
     * fades in and out via a sine envelope, then re-rolls.
     *
     * @returns Delay before the next tick, ms.
     */
    private int stepRandomFade() {                                 // effect 3: randomly-positioned fading band
        int inc = TV_ON_STEP_INC;                                       // brightness step increment
        if (taskParamA == 0) {                                          // starting a fresh band
            taskParamA = 1; taskParamB = 0;                              // mark as started, reset the sweep angle
            int wide = rndBetween(3, 26);                                // random band width
            int pos  = rndBetween(0, NUM - wide);                       // random band position
            taskPhase = ((long) pos << 8) | wide;                       // pack position+width into one field
        }
        int pos  = (int) (taskPhase >> 8);                              // unpack the band's position
        int wide = (int) (taskPhase & 0xFF);                            // unpack the band's width
        double angle = Math.toRadians((int) taskParamB);                // current sweep angle, radians
        int curBrVal = (int) (BASE_BR * Math.sin(angle));               // sine-envelope brightness for this angle
        for (int i = 0; i < NUM; i++) {                                 // walk every pixel
            boolean isPart = (i >= pos && i < pos + wide);              // is this pixel inside the band
            stepBr(i, isPart ? curBrVal : 0, inc);                      // step it toward the target brightness
        }
        taskParamB += 4;                                                // advance the sweep angle
        if (taskParamB >= 180) {                                        // sweep completed (half sine cycle)
            taskParamB = 0;                                              // reset the sweep angle
            int nWide = rndBetween(3, 26);                               // roll a new band width
            int nPos  = rndBetween(0, NUM - nWide);                     // roll a new band position
            taskPhase = ((long) nPos << 8) | nWide;                     // pack the new band into taskPhase
            return rndBetween(100, 400);                                 // brief pause before the next band
        }
        return SET.getHBEffectSpeedValue();                             // live per-tick speed from settings
    }

    /**
     * Effect 4: TravelingShadow - a dark band travels across a bright
     * strip, then pauses before repeating.
     *
     * @returns Delay before the next tick, ms.
     */
    private int stepTravelingShadow() {                            // effect 4: traveling dark shadow band
        int inc = TV_ON_STEP_INC;                                       // brightness step increment
        int minBr = (BASE_BR * 40) / 100;                               // dimmed brightness inside the shadow
        if (taskParamA == 0) {                                          // starting a fresh pass
            taskParamA = 1;                                              // mark as started
            taskPhase = rndBetween(5, 50);                               // random shadow width
            taskParamB = 0;                                              // reset the travel position
        }
        int shadowWidth = (int) taskPhase;                              // this pass's shadow width
        int shadowPos = (int) taskParamB - shadowWidth;                 // leading edge of the shadow
        for (int i = 0; i < NUM; i++) {                                 // walk every pixel
            boolean isShadow = (i >= shadowPos && i < shadowPos + shadowWidth); // is this pixel inside the shadow
            stepBr(i, isShadow ? minBr : BASE_BR, inc);                 // step it toward the target brightness
        }
        taskParamB++;                                                   // advance the shadow's travel position
        if (taskParamB > NUM + shadowWidth) {                           // shadow has fully exited the strip
            taskParamA = 0;                                              // arm a fresh pass next tick
            return rndBetween(2000, 5000);                               // long pause before the next pass
        }
        return slowSpeed();                                             // paced delay for the next step
    }

    /**
     * Effect 5: ExpandingRaindrops - a "drop" ripples outward from a
     * random center, fading with distance, then re-rolls.
     *
     * @returns Delay before the next tick, ms.
     */
    private int stepExpandingRaindrops() {                         // effect 5: expanding raindrop ripple
        int inc = TV_ON_STEP_INC;                                       // brightness step increment
        if (taskParamA == 0) {                                          // starting a fresh drop
            taskPhase = rndBetween(0, NUM);                             // random drop center
            taskParamB = 0;                                              // reset the ripple radius
            taskParamA = 1;                                              // mark as started
        }
        int dropCenter = (int) taskPhase;                               // this drop's center pixel
        for (int i = 0; i < NUM; i++) {                                 // walk every pixel
            int target = 0;                                             // default: dark outside the ripple
            int dist = Math.abs(i - dropCenter);                        // distance from the drop center
            if (dist <= taskParamB) {                                   // within the current ripple radius
                int dropFade = BASE_BR - (dist * (BASE_BR / 10));       // brightness fades with distance
                target = Math.max(dropFade, 0);                         // clamp to non-negative
            }
            stepBr(i, target, inc);                                     // step it toward the target brightness
        }
        taskParamB++;                                                   // expand the ripple radius
        if (taskParamB > 10) {                                          // ripple has fully expanded
            taskParamA = 0;                                              // arm a fresh drop next tick
            return rndBetween(200, 800);                                 // brief pause before the next drop
        }
        return slowSpeed();                                             // paced delay for the next step
    }

    /**
     * Effect 6: Colors - a flowing palette wipe fills the strip, cycling
     * through an 8-stop palette.
     *
     * @returns Delay before the next tick, ms.
     */
    private int stepColors() {                                    // effect 6: flowing 8-stop palette wipe
        if (taskParamA == 0) { taskParamA = 1; taskParamB = 0; taskPhase = 0; } // initialize on first tick
        for (int i = 0; i < NUM; i++) curBr[i] = (i <= taskParamB) ? BASE_BR : 0; // fill wipe up to the current wipe position
        if (taskParamB < NUM) taskParamB++;                             // advance the wipe position until full
        taskPhase += 12;                                                // advance the palette scroll position
        int totalScale = 8 * 256;                                       // full palette cycle length
        if (taskPhase >= totalScale) taskPhase = 0;                     // wrap the palette scroll position
        return slowSpeed();                                             // paced delay for the next step
    }

    /**
     * Effect 7: ShootingStar - a fading-tail "star" streaks across the
     * strip, then pauses before repeating.
     *
     * @returns Delay before the next tick, ms.
     */
    private int stepShootingStar() {                               // effect 7: fading-tail shooting star
        int maxLen = NUM >> 1;                                          // maximum possible tail length
        if (taskParamA == 0) {                                          // starting a fresh star
            taskParamA = 1; taskParamB = 0;                              // mark as started, reset travel position
            hbPhase = rndBetween(5, maxLen + 1);                        // random tail length for this pass
        }
        int tailLen = (int) hbPhase;                                    // this pass's tail length
        for (int i = 0; i < NUM; i++) {                                 // walk every pixel
            int target = 0;                                             // default: dark outside the tail
            if (i <= taskParamB && i > taskParamB - tailLen) {          // pixel falls within the tail
                int dist = (int) taskParamB - i;                        // distance behind the star's head
                int totalDrop = (BASE_BR * 60) / 100;                   // total brightness drop across the tail
                int intensityDrop = (dist * totalDrop) / Math.max(1, tailLen - 1); // proportional brightness drop
                target = Math.max(BASE_BR - intensityDrop, 0);          // clamp to non-negative
            }
            curBr[i] = target;                                          // apply immediately, no gradual step for this effect
        }
        taskParamB++;                                                   // advance the star's head position
        if (taskParamB > NUM + tailLen) {                               // star has fully exited the strip
            taskParamA = 0;                                              // arm a fresh star next tick
            return rndBetween(1000, 3000);                               // pause before the next star
        }
        return slowSpeed();                                             // paced delay for the next step
    }

    /**
     * Effect 8: SparklingPop - a single random pixel flashes bright
     * white/colored against a dim base, then re-rolls.
     *
     * @returns Delay before the next tick, ms.
     */
    private int stepSparklingPop() {                               // effect 8: single random-pixel flash
        int inc = TV_ON_STEP_INC;                                       // brightness step increment
        if (taskParamA == 0) {                                          // starting a fresh flash
            taskPhase = rndBetween(0, NUM);                             // random flash pixel
            taskParamB = rndBetween(0, 7);                               // random palette index for this flash
            taskParamA = 1;                                              // mark as started
        }
        int flashIdx = (int) taskPhase;                                 // this flash's pixel index
        for (int i = 0; i < NUM; i++) {                                 // walk every pixel
            stepBr(i, (i == flashIdx) ? 255 : BASE_BR, inc);            // flash pixel at full brightness, rest at base
        }
        if (curBr[flashIdx] >= 250) {                                   // flash pixel has reached near-full brightness
            taskParamA = 0;                                              // arm a fresh flash next tick
            return rndBetween(50, 200);                                  // brief pause before the next flash
        }
        return SET.getHBEffectSpeedValue();                             // live per-tick speed from settings
    }

    /**
     * Effect 9: GlidingAurora - a slow shimmer of small random brightness
     * jitters plays across the strip continuously.
     *
     * @returns Delay before the next tick, ms.
     */
    private int stepGlidingAurora() {                              // effect 9: slow shimmering brightness jitter
        if (taskParamA == 0) {                                          // first tick - initialize the base level
            for (int i = 0; i < NUM; i++) curBr[i] = BASE_BR;           // start every pixel at base brightness
            taskParamA = 1;                                              // mark as initialized
        }
        for (int j = 0; j < 3; j++) {                                    // jitter 3 random pixels this tick
            int i = rnd.nextInt(NUM);                                    // pick a random pixel
            curBr[i] = clamp(BASE_BR + rndBetween(-30, 30), 0, 255);   // jitter its brightness slightly
        }
        curBr[rnd.nextInt(NUM)] = BASE_BR;                              // occasionally snap one pixel back to full base
        return SET.getHBEffectSpeedValue();                             // live per-tick speed from settings
    }

    /**
     * Effect 10: GlitchMatrix - a dim ambient base with a small bright
     * "glitch block" that jumps to a random position each tick.
     *
     * @returns Delay before the next tick, ms.
     */
    private int stepGlitchMatrix() {                               // effect 10: jumping bright glitch block
        if (taskParamA == 0) taskParamA = 1;                           // mark as initialized (nothing else to init)
        int ambient = BASE_BR / 20;                                     // dim ambient background level
        for (int i = 0; i < NUM; i++) curBr[i] = ambient;               // paint every pixel at the ambient level
        int blockStart = rnd.nextInt(NUM);                              // random glitch block start
        int blockSize  = 1 + rnd.nextInt(4);                            // random glitch block size, 1-4
        for (int j = 0; j < blockSize; j++) {                            // paint the block bright
            int idx = blockStart + j;                                    // this block pixel's index
            if (idx < NUM) curBr[idx] = BASE_BR;                        // set it to full brightness if in range
        }
        int baseSpeed = SET.getHBEffectSpeedValue();                    // live per-tick speed from settings
        return clamp(baseSpeed + rndBetween(-10, 50), 10, 32767);      // jittered delay around the base speed
    }

    /**
     * Effect 11: Plasma (StochasticPlasma) - each pixel's brightness
     * randomly drifts up/down/stays, producing an organic shimmer.
     *
     * @returns Delay before the next tick, ms.
     */
    private int stepPlasma() {                                    // effect 11: per-pixel stochastic brightness drift
        if (taskParamA == 0) {                                          // first tick - initialize
            taskParamA = 1;                                              // mark as initialized
            taskPhase = rndBetween(0, 256);                              // random starting hue offset (used by colorAt())
        }
        for (int i = 0; i < NUM; i++) {                                 // walk every pixel
            int cur = curBr[i];                                         // this pixel's current brightness
            int rS = rnd.nextInt(100);                                  // random roll driving the drift direction
            int nBr = (rS > 85) ? cur + 10 : (rS < 15) ? cur - 10 : cur; // drift up, down, or hold
            curBr[i] = clamp(nBr, BASE_BR / 5, BASE_BR);                // clamp into a visible range
        }
        taskPhase++;                                                    // advance the hue offset for colorAt()
        return slowSpeed();                                             // paced delay for the next step
    }

    /**
     * Effect 12: DigitalRain - brightness values shift down the strip
     * each tick, with an occasional new bright "drop" injected at the top.
     *
     * @returns Delay before the next tick, ms.
     */
    private int stepDigitalRain() {                                // effect 12: shifting digital-rain drops
        for (int i = NUM - 1; i > 0; i--) curBr[i] = curBr[i - 1];     // shift every pixel's brightness down by one
        curBr[0] = (rnd.nextInt(100) > 92) ? BASE_BR : 0;               // occasionally inject a fresh bright drop at the top
        return slowSpeed();                                             // paced delay for the next step
    }

    /**
     * Effect 13: DualPulse - two independent sine waves travelling in
     * opposite directions are blended together.
     *
     * @returns Delay before the next tick, ms.
     */
    private int stepDualPulse() {                                  // effect 13: two opposing blended sine waves
        if (taskParamA == 0) { taskParamA = 1; taskPhase = 0; }        // initialize on first tick
        double phase1 = taskPhase * 0.10;                               // first wave's phase
        double phase2 = taskPhase * -0.08;                              // second wave's phase, opposite direction
        for (int i = 0; i < NUM; i++) {                                 // walk every pixel
            int ri = NUM - 1 - i;                                       // reversed index, for the opposing wave
            double waveA = Math.sin(phase1 + ri * 0.5) * 0.5 + 0.5;    // first wave's normalized value, 0-1
            double waveB = Math.sin(phase2 + ri * 0.3) * 0.5 + 0.5;    // second wave's normalized value, 0-1
            int br = (int) ((waveA + waveB) * 0.5 * BASE_BR);          // blended brightness
            curBr[i] = Math.min(br, BASE_BR);                          // clamp to the maximum
        }
        taskPhase++;                                                    // advance both waves' phase
        return slowSpeed();                                             // paced delay for the next step
    }

    /**
     * Effect 14: RainbowWave - a breathing brightness envelope combined
     * with a scrolling hue in colorAt().
     *
     * @returns Delay before the next tick, ms.
     */
    private int stepRainbowWave() {                                // effect 14: breathing envelope + scrolling hue
        if (taskParamA == 0) taskParamA = 1;                           // mark as initialized
        double envAngle = taskPhase * (Math.PI / 90.0);                // current envelope angle
        double envelope = 0.35 + 0.65 * (Math.sin(envAngle) * 0.5 + 0.5); // breathing envelope, 0.35-1.0
        int envBr = Math.max(1, (int) (BASE_BR * envelope));           // envelope-scaled brightness
        for (int i = 0; i < NUM; i++) curBr[i] = envBr;                 // apply uniformly across the strip
        taskPhase = (taskPhase + 1) % 180;                              // advance and wrap the envelope angle
        taskParamB++;                                                   // advance the scrolling hue offset (read by colorAt())
        return SET.getHBEffectSpeedValue();                             // live per-tick speed from settings
    }

    // ==================================================================
    // TV-on HB helpers (TV::T_EFFECT_H_FadeOn/CenterBloom/LinearSweep/QuadPoint)
    // ==================================================================

    /**
     * TV-on effect 0 (default): FadeOn - every pixel fades up to full
     * brightness together.
     *
     * @returns true once every pixel has reached its target brightness.
     */
    private boolean stepFadeOn() {                                 // TV-on default: every pixel fades up together
        int inc = TV_ON_STEP_INC;                                       // brightness step increment
        boolean busy = false;                                           // true while any pixel still needs to move
        for (int i = 0; i < NUM; i++) if (stepBr(i, BASE_BR, inc)) busy = true; // step every pixel toward full brightness
        return !busy;                                                   // done once nothing moved this tick
    }

    /**
     * TV-on effect 1: CenterBloom - two fronts bloom outward from the
     * center to the edges, then the whole strip fades to full. The bloom
     * pivots on HB's real physical center (LEFT/RIGHT), so each front
     * stops independently once its own (unequal) arm length is covered.
     *
     * @returns true once the whole sequence has completed.
     */
    private boolean stepCenterBloom() {                            // TV-on effect 1: bloom outward from center
        int inc = TV_ON_STEP_INC;                                       // brightness step increment
        if (hbPhase == 1) {                                             // still in the bloom-outward phase
            int steps = Math.max(LEFT, RIGHT);                          // bloom far enough to cover whichever arm is longer
            if (hbParamA < steps) {                                     // bloom hasn't reached both edges yet
                int bloom = Math.min((BASE_BR * 15) / 10, 255);        // slightly overshoot brightness for the bloom
                boolean active = false;                                 // true if either front's pixel is still moving
                if (hbParamA < LEFT) {                                   // left front still has a pixel at this step
                    int idxL = LEFT - 1 - (int) hbParamA;                // left front's current pixel
                    if (idxL >= 0 && idxL < NUM && stepBr(idxL, bloom, inc)) active = true; // step the left front's pixel
                }
                if (hbParamA < RIGHT) {                                  // right front still has a pixel at this step
                    int idxR = LEFT + (int) hbParamA;                    // right front's current pixel
                    if (idxR >= 0 && idxR < NUM && stepBr(idxR, bloom, inc)) active = true; // step the right front's pixel
                }
                if (!active) hbParamA++;                                 // both settled - advance the bloom outward
            } else {                                                     // bloom has reached both edges
                hbPhase = 2; hbParamA = 0;                               // move on to the settle-to-full phase
            }
            return false;                                                // sequence not yet complete
        }
        boolean busy = false;                                           // true while any pixel still needs to move
        for (int i = 0; i < NUM; i++) if (stepBr(i, BASE_BR, inc)) busy = true; // settle every pixel to exactly full brightness
        return !busy;                                                   // done once nothing moved this tick
    }

    /**
     * TV-on effect 2: LinearSweep - a bright front sweeps left-to-right
     * across the strip, then the whole strip fades to full.
     *
     * @returns true once the whole sequence has completed.
     */
    private boolean stepLinearSweep() {                            // TV-on effect 2: linear left-to-right sweep
        int inc = TV_ON_STEP_INC;                                       // brightness step increment
        if (hbPhase == 1) {                                             // still in the sweep phase
            if (hbParamA < NUM) hbParamA++;                             // advance the sweep front
            boolean active = false;                                     // true if any swept pixel is still moving
            for (int i = 0; i < hbParamA; i++) if (stepBr(i, BASE_BR, inc)) active = true; // step every pixel behind the front
            if (hbParamA >= NUM && !active) hbPhase = 2;                // sweep reached the end and settled - move to settle phase
            return false;                                                // sequence not yet complete
        }
        boolean busy = false;                                           // true while any pixel still needs to move
        for (int i = 0; i < NUM; i++) if (stepBr(i, BASE_BR, inc)) busy = true; // settle every pixel to exactly full brightness
        return !busy;                                                   // done once nothing moved this tick
    }

    /**
     * TV-on effect 3: QuadPoint - four fronts bloom outward from four
     * points, then the whole strip fades to full. The 4 points are
     * 2-per-arm, each centered on half its OWN arm's length (LEFT/RIGHT -
     * HB's real physical center), matching firmware's
     * TV::T_EFFECT_H_QuadPoint - this previously still quartered the raw
     * 178-length strip as if HB were symmetric (evenly-spaced points,
     * one shared reach with no +1 correction), which neither matched the
     * real board's anchors nor reliably reached HB's last pixel.
     *
     * @returns true once the whole sequence has completed.
     */
    private boolean stepQuadPoint() {                              // TV-on effect 3: bloom from four points, anchored on HB's real center
        int inc = TV_ON_STEP_INC;                                       // brightness step increment
        int segL = LEFT  >> 1;                                          // left arm split into 2 halves
        int segR = RIGHT >> 1;                                          // right arm split into 2 halves
        int reachL = (segL >> 1) + 1;                                   // left-arm anchors' reach (+1 avoids stranding the arm's last pixel)
        int reachR = (segR >> 1) + 1;                                   // right-arm anchors' reach
        int reach = Math.max(reachL, reachR);                           // shared bloom range runs until the slower (larger) arm finishes
        int p1 = segL * 0 + segL / 2, p2 = segL + segL / 2,             // left arm, first/second-half anchors
            p3 = LEFT + segR * 0 + segR / 2, p4 = LEFT + segR + segR / 2; // right arm, first/second-half anchors (offset past the real center)
        if (hbPhase == 1) {                                             // still in the bloom-outward phase
            if (hbParamA <= reach) {                                    // bloom hasn't reached full reach yet
                boolean inL = hbParamA <= reachL;                       // left-arm anchors still within their own reach
                boolean inR = hbParamA <= reachR;                       // right-arm anchors still within their own reach
                int[] pts = {                                            // the 8 currently-blooming pixel indices (-1 = excluded, caught below)
                        inL ? p1 - (int) hbParamA : -1, inL ? p1 + (int) hbParamA : -1,
                        inL ? p2 - (int) hbParamA : -1, inL ? p2 + (int) hbParamA : -1,
                        inR ? p3 - (int) hbParamA : -1, inR ? p3 + (int) hbParamA : -1,
                        inR ? p4 - (int) hbParamA : -1, inR ? p4 + (int) hbParamA : -1,
                };
                boolean active = false;                                 // true if any of the 8 pixels is still moving
                for (int p : pts) if (p >= 0 && p < NUM && stepBr(p, BASE_BR, inc)) active = true; // step each in-range pixel
                if (!active && hbParamA < reach) hbParamA++;            // all settled - advance the bloom outward
                else if (!active) { hbPhase = 2; hbParamA = 0; }        // full reach and settled - move to settle phase
            }
            return false;                                                // sequence not yet complete
        }
        boolean busy = false;                                           // true while any pixel still needs to move
        for (int i = 0; i < NUM; i++) if (stepBr(i, BASE_BR, inc)) busy = true; // settle every pixel to exactly full brightness
        return !busy;                                                   // done once nothing moved this tick
    }

    // ==================================================================
    // Colour + brightness helpers
    // ==================================================================

    /**
     * Resolves the base (unmodified) color for a virtual pixel index,
     * deciding dual-vs-solid the same way LEDManager.updateHeartbeatPattern() does.
     *
     * @param i Virtual pixel index, 0..NUM-1.
     * @returns int[]{r,g,b} — the base color for this pixel.
     */
    private int[] baseColorAt(int i) {                              // resolves the base color for a virtual pixel index
        // Dual-vs-solid decided the same way updateHeartbeatPattern() does -
        // comparing HB's real two halves, never the HB_Dual setting - so an
        // animation in progress and the static paint that follows it always
        // agree, instead of the animation showing one thing (from the real
        // wire colours) and the post-animation repaint showing another
        // (from a setting that can disagree with what's actually lit).
        int[] left  = LED.LED_Color[LED.LED_HB];                       // HB's real left-half color
        int[] right = LED.getHbRightColor();                           // HB's real right-half color
        boolean dual = !(left[0] == right[0] && left[1] == right[1] && left[2] == right[2]); // true only if the halves actually differ
        return dual ? (i < LEFT ? left : right) : left;                // pick left/right by pixel half (real center, not NUM/2), or left if solid
    }

    /**
     * Resolves the current color for a virtual pixel index, dispatching
     * by the active effectKind to any effect-specific color logic.
     *
     * @param i Virtual pixel index, 0..NUM-1.
     * @returns int[]{r,g,b} — the resolved color for this pixel.
     */
    private int[] colorAt(int i) {                                  // resolves the current color for a virtual pixel index
        switch (effectKind) {                                            // dispatch by the active effect kind
            case 1: { // WhiteMove: moving 3-pixel white dot over the base colour
                long d1 = taskParamA;                                    // current dot position
                if (i == d1 || i == d1 + 1 || i == d1 + 2) return WHITE; // this pixel is inside the moving dot
                return baseColorAt(i);                                   // otherwise the base color
            }
            case 6: return colorsWipePalette(i);                        // effect 6 uses the flowing palette wipe
            case 8: // RandomSparklingPop: flash pixel uses a preset rainbow colour
                if (i == (int) taskPhase) return SPARK_COLORS[(int) taskParamB]; // this pixel is the current flash - use its rolled palette color
                return baseColorAt(i);                                   // otherwise the base color
            case 11: return hsvToRgb((int) (taskPhase - i * 2));        // effect 11 uses a scrolling hue per pixel
            case 14: {
                int hueOffset = (int) (taskParamB & 0xFF);              // scrolling hue offset for this frame
                return hsvToRgb(hueOffset + (i * 255 / NUM));           // hue varies smoothly across the strip
            }
            default: return baseColorAt(i);                             // every other effect just uses the base color
        }
    }

    /**
     * Firmware's 8-stop flowing palette wipe (HB::T_EFFECT_HB_6_Colors), byte-wrap included.
     *
     * @param i Virtual pixel index, 0..NUM-1.
     * @returns int[]{r,g,b} — the interpolated palette color for this pixel.
     */
    private int[] colorsWipePalette(int i) {                        // 8-stop flowing palette wipe, byte-wrapped
        int colorCount = 8, totalScale = colorCount * 256;             // palette stop count and total cycle scale
        int pos = (i * 60 - (int) taskPhase) % totalScale;             // this pixel's position within the palette cycle
        if (pos < 0) pos += totalScale;                                 // wrap negative positions back into range
        int idx1 = pos >> 8;                                            // first palette stop index
        int idx2 = (idx1 + 1) % colorCount;                             // second (next) palette stop index
        int fraction = pos & 0xFF;                                      // interpolation fraction between the two stops
        int r1 = (idx1 * 31 + 50) & 0xFF, g1 = (idx1 * 77 + 100) & 0xFF, b1 = (idx1 * 133) & 0xFF; // first stop's generated color
        int r2 = (idx2 * 31 + 50) & 0xFF, g2 = (idx2 * 77 + 100) & 0xFF, b2 = (idx2 * 133) & 0xFF; // second stop's generated color
        int r = ((r1 * (255 - fraction) + r2 * fraction) >> 8) & 0xFF; // interpolated red channel
        int g = ((g1 * (255 - fraction) + g2 * fraction) >> 8) & 0xFF; // interpolated green channel
        int b = ((b1 * (255 - fraction) + b2 * fraction) >> 8) & 0xFF; // interpolated blue channel
        return new int[]{r, g, b};                                     // return the interpolated color
    }

    /**
     * Firmware's fast 3-phase HSV colour wheel (LED::HsvToRgb), hue 0-255.
     *
     * @param h Hue value, wrapped into 0-255.
     * @returns int[]{r,g,b} — the resolved RGB color for this hue.
     */
    private static int[] hsvToRgb(int h) {                          // fast 3-phase HSV-to-RGB color wheel, hue 0-255
        h = ((h % 256) + 256) % 256;                                    // wrap the hue into 0-255
        int r, g, b;                                                     // resolved RGB channels
        if (h < 85) {                                                    // first third of the wheel
            r = 255 - h * 3; g = h * 3; b = 0;                          // red falling, green rising, blue off
        } else if (h < 170) {                                            // second third of the wheel
            h -= 85;                                                     // rebase into this third's local range
            r = 0; g = 255 - h * 3; b = h * 3;                          // red off, green falling, blue rising
        } else {                                                         // final third of the wheel
            h -= 170;                                                    // rebase into this third's local range
            r = h * 3; g = 0; b = 255 - h * 3;                          // red rising, green off, blue falling
        }
        return new int[]{clamp(r, 0, 255), clamp(g, 0, 255), clamp(b, 0, 255)}; // clamp each channel into range
    }

    /**
     * Mirrors firmware TG_Step: moves curBr[idx] one increment toward target.
     *
     * @param idx    Pixel index to step.
     * @param target Target brightness to move toward.
     * @param inc    Maximum step size per call.
     * @returns true if it moved.
     */
    private boolean stepBr(int idx, int target, int inc) {         // moves one pixel's brightness one increment toward a target
        int cur = curBr[idx];                                          // this pixel's current brightness
        if (cur == target) return false;                                // already at the target - no movement
        int diff = target - cur;                                        // remaining distance to the target
        cur += (Math.abs(diff) <= inc) ? diff : (diff > 0 ? inc : -inc); // step by the full remaining distance, or by inc
        curBr[idx] = clamp(cur, 0, 255);                                // clamp and store the new brightness
        return true;                                                    // it moved this call
    }

    /**
     * Scales an RGB color by a brightness fraction and packs it as ARGB.
     *
     * @param r  Red channel, 0-255.
     * @param g  Green channel, 0-255.
     * @param b  Blue channel, 0-255.
     * @param br Brightness scale, 0-255.
     * @returns The scaled, packed ARGB color.
     */
    private static int scale(int r, int g, int b, int br) {        // scales an RGB color by a brightness fraction
        br = clamp(br, 0, 255);                                         // clamp the brightness scale
        return Color.argb(255, (r * br) / 255, (g * br) / 255, (b * br) / 255); // pack the scaled color as opaque ARGB
    }

    /**
     * Clamps a value into an inclusive [lo, hi] range.
     *
     * @param v  Value to clamp.
     * @param lo Lower bound, inclusive.
     * @param hi Upper bound, inclusive.
     * @returns The clamped value.
     */
    private static int clamp(int v, int lo, int hi) {              // clamps a value into an inclusive range
        return Math.max(lo, Math.min(hi, v));                          // clamp against both bounds
    }

    /**
     * Arduino-style random(min,max): inclusive of min, exclusive of max (handles negative ranges too).
     *
     * @param minIncl Inclusive lower bound.
     * @param maxExcl Exclusive upper bound.
     * @returns A random value in [minIncl, maxExcl).
     */
    private int rndBetween(int minIncl, int maxExcl) {              // Arduino-style random(min,max), inclusive/exclusive
        return minIncl + rnd.nextInt(Math.max(1, maxExcl - minIncl)); // offset a bounded random draw from the minimum
    }

    /**
     * Floors/multiplies EFFECT SPEED (33) for effects that read too fast on the 18-segment preview.
     *
     * @returns The paced delay, ms.
     */
    private int slowSpeed() {                                       // paces EFFECT SPEED for effects too fast on the preview
        return Math.max(SET.getHBEffectSpeedValue() * SLOW_MULTIPLIER, SLOW_MIN_MS); // multiply the configured speed, floored
    }

    // ==================================================================
    // Rendering (throttled: every 5 ticks or 300ms elapsed, whichever first)
    // ==================================================================

    /**
     * Repaints the 18-segment view from the current per-pixel color/
     * brightness state, throttled to at most every REDRAW_EVERY_N_TICKS
     * ticks or REDRAW_EVERY_MS milliseconds, whichever comes first.
     *
     * @returns void — repaints the view (if due) as a side effect.
     */
    private void maybeRedraw() {                                    // repaints the view, throttled to a fixed cadence
        ticksSinceRedraw++;                                             // count this tick toward the throttle
        long now = System.currentTimeMillis();                          // current timestamp
        if (ticksSinceRedraw < REDRAW_EVERY_N_TICKS && (now - lastRedrawAt) < REDRAW_EVERY_MS) return; // not due yet
        ticksSinceRedraw = 0;                                           // reset the tick counter
        lastRedrawAt = now;                                             // record this redraw's timestamp

        // No LED_Color[LED_HB]/real-right-half fallback write here (used to
        // stash a blended average of the frame) - this effect's own colours
        // (colorAt() -> baseColorAt()) already READ from that same real
        // wire-60/61 cache, so it's already authoritative. Overwriting it
        // every frame with a lossy average of what's on screen corrupted
        // the real data the post-animation static/dual repaint needs -
        // exactly what caused the "starts with the right colour, ends with
        // a different one" bug: by the time the animation stopped, the
        // cache held a blended approximation from the last frame instead of
        // HB's true real colours. See renderMotionRandomFrame() above for
        // the one case (genuinely random per-pixel colours, no real dual
        // data to corrupt) where a fallback write is still correct.
        int[] indices = HeartbeatPatternView.PIXEL_INDICES;             // the 18 sampled pixel indices
        for (int seg = 0; seg < indices.length; seg++) {                // walk every visible segment
            int idx = indices[seg];                                     // this segment's virtual pixel index
            int[] rgb = colorAt(idx);                                   // resolve its color
            int br = clamp(curBr[idx], 0, 255);                        // resolve its brightness
            view.setSegmentColor(seg, scale(rgb[0], rgb[1], rgb[2], br)); // paint the scaled color into the segment
        }
    }
}