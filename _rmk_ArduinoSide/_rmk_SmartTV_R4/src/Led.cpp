#include "Led.h"
#include "Globals.h"
#include "Scheduler.h"
#include "Lisens.h"
#include "Eeprom.h"
#include "AppLink.h"
#include "DifLink.h"
#include "Hb.h"
#include "Motion.h"
#include "Tv.h"
#include "Debug.h"

namespace LED {

/* -- Setup / Refresh --------------------------------------------------- */

void Setup() {
    stripFront.begin();
    stripBack.begin();
    stripHB.begin();
    stripFront.show();
    stripBack.show();
    stripHB.show();

    setAll(0, 0, 0, 0);

    for (int i = 0; i < LED_NUM - LED_HB_NUM_FAKE; i++) LED::State.PixelOrder[i]   = i;
    for (int i = 0; i < LED_HB_NUM;               i++) LED::State.HeartbeatOrder[i] = i;

    shuffleArray(LED::State.PixelOrder,   LED_NUM - LED_HB_NUM_FAKE);
    shuffleArray(LED::State.HeartbeatOrder, LED_HB_NUM);

    SCHED::AddTask("LED_Setup", "LED_Refresh", Refresh, SCHED::Unit::MS, LED_REFRESH_TIME, 0, true);
    APP::termMsgLog(APP_LOG_INF, APP_SRC_LED, "LED", "Setup", "strips ready, TV:%d COM:%d UCOM:%d BED:%d LAMP:%d HB:%d total:%d",
        LED_TV_NUM, LED_COM_NUM, LED_UCOM_NUM, LED_BED_NUM, LED_LAMP_NUM, LED_HB_NUM, LED_NUM_TOTAL);
}

void Refresh(uint32_t now) {
    DLOGV_LED("push strip at [%lu] ms", (unsigned long)now);
    stripFront.show();
    stripBack.show();
    stripHB.show();
    LED::State.NeedsUpdate = false;
    LED::State.LastUpdateTime = now;
    LED::State.LastRefreshTime = now;
}

void Refresh(SCHED::TaskId taskId) {
    (void)taskId;
    if (UDPRAW::State.Status) return;
    if (LED::State.LastRefreshTime + LED_REFRESH_TIME > TimeNow) return;
    Show();
}

void Show() {
    LED::State.NeedsUpdate = true;
}

static inline void ForceShow() {
    stripFront.show();
    stripBack.show();
    stripHB.show();
    LED::State.NeedsUpdate = false;
    LED::State.LastUpdateTime = TimeNow;
    LED::State.LastRefreshTime = TimeNow;
}

/** Shared final step for "stop actively driving the strip": clear every
    pending ramp target, blank the buffer, kill every non-locked task, then
    force an immediate hardware push - this exact ordering was the subject
    of six separate bugfix cycles in production before converging here. */
void ForceOffAndKillTasks(const char *killTag) {
    (void)killTag;
    DLOG_LED("force-off requested by [%s]", killTag ? killTag : "?");
    for (int i = 0; i < LED_NUM_TOTAL; i++) {
        LED::State.TargetColor[i] = CRGB(0, 0, 0);
    }
    LED::setAll(0, 0, 0, 0);
    SCHED::KillAllUnlocked();
    LED::ForceShow();
}

/* -- Zone index helpers ------------------------------------------------ */

uint16_t TV(uint8_t i) {
    if (i >= LED_TV_NUM) return LED_START_I_TV + (LED_TV_NUM - 1);
    return LED_START_I_TV + i;
}
uint16_t COM(uint8_t i) {
    if (i >= LED_COM_NUM) return LED_START_I_COM + (LED_COM_NUM - 1);
    return LED_START_I_COM + i;
}
uint16_t UCOM(uint8_t i) {
    if (i >= LED_UCOM_NUM) return LED_START_I_UCOM;
    return LED_START_I_UCOM + (LED_UCOM_NUM - 1u - i);
}
uint16_t BED(uint8_t i) {
    if (i >= LED_BED_NUM) return LED_START_I_BED + (LED_BED_NUM - 1);
    return LED_START_I_BED + i;
}
uint16_t LAMP(uint8_t i) {
    if (i >= LED_LAMP_NUM) return LED_START_I_LAMP + (LED_LAMP_NUM - 1);
    return LED_START_I_LAMP + i;
}
uint16_t HB(uint16_t i) {
    if (i >= LED_HB_NUM) return LED_START_I_HB + (LED_HB_NUM - 1);
    return LED_START_I_HB + i;
}
bool IsHB(int l) { return (l >= LED_START_I_HB); }
bool IsSelected(int l) {
    if (l >= LED_NUM) return false;
    return BIT_TEST(LED::State.Selected, l);
}

int MotionZoneCount(int z) {
    return (z == 0) ? LED_BED_NUM : (z == 1 ? LED_COM_NUM : LED_HB_NUM);
}
uint16_t MotionZonePixel(int z, uint16_t i) {
    return (z == 0) ? BED((uint8_t)i) : (z == 1 ? COM((uint8_t)i) : HB(i));
}

/* -- Core pixel operations ------------------------------------------------ */

// Manual colour/brightness changes (LED_SET_COLOR/LED_SET_BRIGHTNESS ->
// T_SMOOTH_CHANGE) used to fade at a FIXED step size per tick
// (EE_TV_ON_BR_CL_INC), so a small tweak and a full 0-255 swing took the
// same per-tick amount - meaning either small changes felt sluggish
// (waiting many ticks for a 1-unit-per-tick fade) or big changes felt
// laggy (same reasoning, just more ticks needed), and the "right" value
// depended on manually tuning that EE setting for whatever kind of change
// was most common. dynamicInc() replaces that: the step size scales with
// however far THIS particular change actually has to travel, so any
// distance converges in roughly the same number of ticks -
// SMOOTH_CHANGE_TICKS - giving a consistent, distance-independent
// duration for every fade, small or large, with no setting to tune.
//
// SMOOTH_CHANGE_TICK_MS (AppLink.cpp) is only the task's requested
// interval, not a guarantee - the scheduler can't run a tick faster than
// the rest of loop() cycles (WiFi/MQTT/other module Check() calls all
// share the same single loop). Live-measured real tick spacing varied
// 90-180ms run to run under test load (not the requested 15ms) - a
// smaller fixed tick count keeps total duration in a reasonable range
// even at the slower end of that, converging proportionally faster
// under heavier load too instead of silently taking several extra
// seconds like the original EE-setting-derived value did (measured
// ~2.4s for a full 0-255 swing at TICKS=27 - the scheduler simply
// couldn't service that many ticks fast enough).
static const int SMOOTH_CHANGE_TICKS = 4;

static inline uint8_t dynamicInc(int distance) {
    if (distance <= 0) return 1;
    int inc = (distance + SMOOTH_CHANGE_TICKS - 1) / SMOOTH_CHANGE_TICKS;   // ceil
    return (uint8_t)((inc < 1) ? 1 : (inc > 255 ? 255 : inc));
}

bool TG_Step(uint8_t &current, uint8_t target, uint8_t inc) {
    if (current == target) return false;
    int diff = target - current;
    if (abs(diff) <= inc) current = target;
    else                  current += (diff > 0) ? inc : -(int)inc;
    return true;
}

/** Steps all three channels of `cur` toward (r,g,b) together, proportional
    to each channel's own remaining distance, instead of TG_Step()'s fixed
    `inc` per channel independently. Fixes a real visible artifact: with a
    fixed per-channel step, a channel with a smaller distance to travel
    reaches ITS target long before the dominant channel does and then just
    sits there - e.g. fading toward orange (255,165,0) from black, green
    hits 165 while red is still climbing from 0, so for several ticks the
    strip shows a colour that isn't anywhere on the black->orange line at
    all (too green/yellow).

    No persistent remainder is carried between calls (CRGB has no spare
    state for it), but none is needed: `maxDist` is recomputed fresh every
    call from the CURRENT remaining distances, and the dominant channel
    (the one defining maxDist) always moves by exactly `inc`, so maxDist
    strictly shrinks every tick it's called. A smaller channel whose
    rounded step is 0 this tick simply doesn't move yet - its distance
    stays fixed while maxDist keeps shrinking around it, so its own
    fraction-of-maxDist grows tick over tick until it naturally rounds up
    and starts moving too. This is the same self-correcting property a
    Bresenham line draw relies on, just derived from live state instead of
    a stored error term. (An earlier version of this forced a minimum
    +-1 step whenever the true fraction rounded to 0 - that seemed like a
    safety net but actually defeated the whole fix: it made every nonzero
    channel move every tick again, same as the bug this replaces.)
    Verified by simulation against 20000 random start/target/inc
    combinations: always converges, never overshoots (relies on C++'s
    truncating integer division - a floor-division port of this logic
    would round differently for negative diffs and does overshoot).

    `callerInc` is accepted but ignored - kept only so this stays a
    drop-in replacement for TG_COLOR()/TG_TEMPCOLOR()'s existing
    signatures, which ~90 call sites across Tv.cpp/Motion.cpp/Hb.cpp still
    pass an EE-setting-derived value into. Rewriting every one of those to
    stop computing a value this function no longer uses wasn't worth the
    blast radius for what's a purely internal implementation swap - see
    dynamicInc()'s comment for what actually governs the step size now. */
static bool stepColorProportional(CRGB &cur, int r, int g, int b, int callerInc) {
    (void)callerInc;
    int dr = r - cur.r, dg = g - cur.g, db = b - cur.b;
    if (dr == 0 && dg == 0 && db == 0) return false;

    int adr = abs(dr), adg = abs(dg), adb = abs(db);
    int maxDist = adr;
    if (adg > maxDist) maxDist = adg;
    if (adb > maxDist) maxDist = adb;
    const int inc = dynamicInc(maxDist);

    if (maxDist <= inc) {
        // Final tick - snap every channel to target together, not one at a
        // time, so the last step itself can't introduce a mismatch.
        cur.r = (uint8_t)r; cur.g = (uint8_t)g; cur.b = (uint8_t)b;
        return true;
    }

    if (dr != 0) cur.r = (uint8_t)(cur.r + (dr * inc + (dr > 0 ? maxDist / 2 : -(maxDist / 2))) / maxDist);
    if (dg != 0) cur.g = (uint8_t)(cur.g + (dg * inc + (dg > 0 ? maxDist / 2 : -(maxDist / 2))) / maxDist);
    if (db != 0) cur.b = (uint8_t)(cur.b + (db * inc + (db > 0 ? maxDist / 2 : -(maxDist / 2))) / maxDist);
    return true;
}

void H_writeStripPixel(int gIdx, uint8_t r, uint8_t g, uint8_t b) {
    if (gIdx < (LED_START_I_UCOM + LED_UCOM_NUM)) {
        stripFront.setPixelColor(gIdx, stripFront.Color(r, g, b));
    } else if (gIdx < LED_START_I_HB) {
        stripBack.setPixelColor(gIdx - LED_START_I_BED, stripBack.Color(r, g, b));
    } else {
        stripHB.setPixelColor(gIdx - LED_START_I_HB, stripHB.Color(r, g, b));
    }
}

CRGB H_readStripPixel(int gIdx) {
    uint32_t c;
    if (gIdx < (LED_START_I_UCOM + LED_UCOM_NUM)) c = stripFront.getPixelColor(gIdx);
    else if (gIdx < LED_START_I_HB)               c = stripBack.getPixelColor(gIdx - LED_START_I_BED);
    else                                          c = stripHB.getPixelColor(gIdx - LED_START_I_HB);
    return CRGB((uint8_t)(c >> 16), (uint8_t)(c >> 8), (uint8_t)c);
}

/* Gamma=1.3 table, 0-255 in, 0-255 out. PROGMEM (flash, not RAM) - RAM
   here is already tight (71% used per the build report), and this
   table's first attempt was a runtime-computed RAM array specifically to
   avoid hand-transcription errors, but a 256-byte static RAM addition
   pushed .stack_dummy into .heap at link time. Hand-typing has its own
   real risk though: an earlier attempt shipped with only 252 entries
   (missing the last 4, silently zero-filled by the compiler), which put
   the near-white/near-max-brightness end of every colour through a
   broken 0 instead of the correct near-255 value - i.e. full-brightness
   colours gamma-mapped to black. This table is generated by a script
   (round((i/255)^1.3 * 255) for i in 0..255) and its output pasted in
   verified, not hand-typed - gets the correctness of the formula without
   the RAM cost.

   Was 2.8 (the standard Adafruit_NeoPixel::gamma8() curve) until it was
   re-projected onto LED_BRIGHTNESS_MAX (100 output levels, shared by
   both the main strip and HB, instead of 256 - see applyGammaScaled()
   below) - a 2.8
   curve is steep enough that its near-zero derivative near black, once
   compressed onto a ~100-level output range, left the bottom ~20+
   brightness-dial steps all rounding to the exact same output value (a
   visible "dead zone" where the dial did nothing). 1.3 is gentle enough
   that the worst-case run of identical outputs is only 3 steps
   (mathematically some run is unavoidable: 101 dial positions can't all
   map to 101 distinct outputs while still following a curved, non-linear
   shape - only a straight line achieves zero repeats, which would drop
   the perceptual low-light shaping entirely), while still meaningfully
   softening the low end vs. a flat linear response. */
static const uint8_t GAMMA8[256] PROGMEM = {
    0,   0,   0,   1,   1,   2,   2,   2,   3,   3,   4,   4,   5,   5,   6,   6,
    7,   8,   8,   9,   9,  10,  11,  11,  12,  12,  13,  14,  14,  15,  16,  16,
   17,  18,  19,  19,  20,  21,  21,  22,  23,  24,  24,  25,  26,  27,  28,  28,
   29,  30,  31,  31,  32,  33,  34,  35,  36,  36,  37,  38,  39,  40,  41,  41,
   42,  43,  44,  45,  46,  47,  47,  48,  49,  50,  51,  52,  53,  54,  55,  56,
   57,  57,  58,  59,  60,  61,  62,  63,  64,  65,  66,  67,  68,  69,  70,  71,
   72,  73,  74,  75,  76,  76,  77,  78,  79,  80,  81,  82,  83,  84,  85,  86,
   88,  89,  90,  91,  92,  93,  94,  95,  96,  97,  98,  99, 100, 101, 102, 103,
  104, 105, 106, 107, 108, 109, 110, 112, 113, 114, 115, 116, 117, 118, 119, 120,
  121, 122, 124, 125, 126, 127, 128, 129, 130, 131, 132, 133, 135, 136, 137, 138,
  139, 140, 141, 143, 144, 145, 146, 147, 148, 149, 151, 152, 153, 154, 155, 156,
  157, 159, 160, 161, 162, 163, 164, 166, 167, 168, 169, 170, 172, 173, 174, 175,
  176, 178, 179, 180, 181, 182, 184, 185, 186, 187, 188, 190, 191, 192, 193, 194,
  196, 197, 198, 199, 201, 202, 203, 204, 206, 207, 208, 209, 210, 212, 213, 214,
  215, 217, 218, 219, 220, 222, 223, 224, 226, 227, 228, 229, 231, 232, 233, 234,
  236, 237, 238, 240, 241, 242, 243, 245, 246, 247, 249, 250, 251, 252, 254, 255,
};

/* Re-projects the gamma curve onto [0, brMax] instead of [0, 255], so
   v == brMax always maps back to exactly brMax - today's maximum-
   brightness output (LED_BRIGHTNESS_MAX=100, shared by the main strip
   and HB) is provably unchanged, only the shape between 0 and brMax is
   corrected. */
static inline uint8_t applyGammaScaled(uint8_t v, uint8_t brMax) {
    if (v == 0 || brMax == 0) return v;
    uint8_t g = pgm_read_byte(&GAMMA8[(uint16_t)v * 255 / brMax]);
    // Round instead of truncate, and never let a nonzero input collapse to
    // a fully-off channel - re-projecting the 0-255 gamma curve onto a
    // small brMax (100) means most low-end GAMMA8 entries are 0 or 1,
    // and floor(g*brMax/255) was quantizing all of those straight to 0,
    // producing a dead zone (no visible colour below ~brightness 20-24)
    // that was worse than the original hue-drift bug this table fixes.
    uint16_t out = ((uint16_t)g * brMax + 127) / 255;
    return (out == 0) ? 1 : (uint8_t)out;
}

/** Called by ~115 call sites - every effect that changes a pixel calls this
    right after TG_BRIGHTNESS()/TG_COLOR() report a step. */
void setPixel(int p, int r, int g, int b, int brVal, bool s) {
    if (p >= LED_NUM_TOTAL) return;

    // Hard cap: neither HB nor the main strip may exceed LED_BRIGHTNESS_MAX
    // (one shared ceiling for both), no matter what produced brVal upstream -
    // the backstop for any caller that writes brightness directly.
    uint8_t brMax = LED_BRIGHTNESS_MAX;
    if (brVal > brMax) brVal = brMax;

    // Gamma-correct the colour's HSV "value" (the dominant channel) ONCE,
    // then rescale all three channels proportionally so their ratio to each
    // other is preserved exactly - i.e. hue/saturation never change, only
    // perceived brightness does. Gamma-correcting each channel
    // independently (the previous approach) does NOT preserve ratios,
    // because gamma is nonlinear (gamma(k*x) != k*gamma(x)): it distorted
    // hue at every brightness, not just low ones (e.g. pink's true G/R
    // ratio 192/255=0.75 came out as 0.47 at full brightness), and at low
    // brightness the gamma table's coarse output resolution (0/1/2) made
    // most colours round to the SAME value on every channel independently
    // of their actual hue - any colour looked white/grey until brightness
    // was high enough for channels to fall into different gamma buckets by
    // chance. Ceiling-preserving by construction, same as before
    // (applyGammaScaled(brMax, brMax) == brMax).
    uint8_t vRaw = (uint8_t)r;
    if ((uint8_t)g > vRaw) vRaw = (uint8_t)g;
    if ((uint8_t)b > vRaw) vRaw = (uint8_t)b;

    uint8_t scaledR, scaledG, scaledB;
    if (vRaw == 0) {
        scaledR = scaledG = scaledB = 0;
    } else {
        uint8_t scaledV = (uint8_t)(((uint16_t)vRaw * brVal + 1) >> 8);
        // (v*brVal+1)>>8 truncates to 0 for any vRaw<255 at brVal=1 (e.g.
        // grey 128,128,128 -> 129>>8 = 0) - applyGammaScaled()'s own
        // nonzero-floor can't rescue that, it only guards against ITS OWN
        // output rounding to 0, not a pre-gamma input that's already 0.
        // Without this, any commanded colour whose brightest channel isn't
        // exactly 255 goes fully black at the lowest brightness step.
        if (scaledV == 0 && brVal > 0) scaledV = 1;
        uint8_t gammaV = applyGammaScaled(scaledV, brMax);
        scaledR = (uint8_t)(((uint16_t)r * gammaV + vRaw / 2) / vRaw);
        scaledG = (uint8_t)(((uint16_t)g * gammaV + vRaw / 2) / vRaw);
        scaledB = (uint8_t)(((uint16_t)b * gammaV + vRaw / 2) / vRaw);
    }

    // Per-pixel trace, off by default (Verbose only) - fires once per
    // setPixel() call (~115 call sites, every LED every tick of every
    // animation), same intentionally-chatty tradeoff as TG_BRIGHTNESS()/
    // TG_COLOR() above. r(scaledR) shows the commanded colour next to the
    // actual post-gamma value written to the strip.
    DLOGV_LED("p=[%d] r=[%d(%d)] g=[%d(%d)] b=[%d(%d)] brVal=[%d]",
        p, r, scaledR, g, scaledG, b, scaledB, brVal);

    uint8_t stR = (brVal > 0) ? (uint8_t)r : 0;
    uint8_t stG = (brVal > 0) ? (uint8_t)g : 0;
    uint8_t stB = (brVal > 0) ? (uint8_t)b : 0;

    // Colour-changed check deliberately ignores brightness-only steps - a
    // fade at constant hue shouldn't spam the app's colour view every tick;
    // stR/stG/stB already collapse to black at brVal==0 so on/off
    // transitions still register as a colour change here.
    bool changed = (LED::State.CurrentColor[p].r != stR || LED::State.CurrentColor[p].g != stG || LED::State.CurrentColor[p].b != stB);

    LED::State.CurrentColor[p]      = CRGB(stR, stG, stB);
    LED::State.CurrentBrightness[p] = brVal;

    if (p == LED_START_I_HB) { scaledR = 0; scaledG = 0; scaledB = 0; }

    LED::H_writeStripPixel(p, scaledR, scaledG, scaledB);

    if (changed) {
        int markIdx = (p >= LED_START_I_HB) ? LED_START_I_HB : p;
        MarkChanged(markIdx);
    }

    if (s) Show();
}

void setAll(int r, int g, int b, int br) {
    for (int i = 0; i < LED_NUM_TOTAL; i++) setPixel(i, r, g, b, br, false);
    Show();
}

void Select(int l, bool state) {
    if (l >= LED_NUM) return;
    if (state) BIT_SET(LED::State.Selected, l);
    else       BIT_CLEAR(LED::State.Selected, l);
}

/** Backstop: neither HB nor the main strip may exceed LED_BRIGHTNESS_MAX
    (mirrors setPixel()'s own cap, one shared ceiling for both) - without
    clamping here, a caller's lux-boosted target above the ceiling would step
    CurrentBrightness toward an unreachable value forever (this froze the
    TV-on HB Quad-Point/Center-Bloom effects partway through in production).

    `callerInc` is accepted but ignored, same reasoning as
    stepColorProportional()'s - the step size is now dynamicInc()'d from
    the actual distance to travel instead of a fixed EE-setting value. */
bool TG_BRIGHTNESS(int led, uint8_t brVal, uint8_t callerInc, bool lisensReset) {
    (void)callerInc;
    if (led >= LED_NUM_TOTAL) return false;
    {
        if (brVal > LED_BRIGHTNESS_MAX) brVal = LED_BRIGHTNESS_MAX;
    }
    const uint8_t before = LED::State.CurrentBrightness[led];
    const uint8_t inc = dynamicInc(abs((int)brVal - (int)before));
    bool changed = TG_Step(LED::State.CurrentBrightness[led], brVal, inc);

    // Per-tick trace, off by default (Verbose only) - this is the primitive
    // every brightness fade/animation steps through every frame, so turning
    // it on floods the console with one line per LED per tick by design,
    // same tradeoff the old firmware's base ENABLE_LOG_LED made.
    DLOGV_LED("led=[%d] target=[%d] inc=[%d] changed=[%d]", led, brVal, inc, (int)changed);

    if (changed) {
        if (led >= LED_START_I_HB) {
            // HB's representative slot backs AppLink.cpp's flushColorSync()
            // wire-60/61 injection (the app's live HB swatch) - mark on
            // every real step, not just an on/off edge, so the swatch
            // reflects HB's actual settled colour once a fade/effect
            // finishes, same as TG_COLOR() already does unconditionally.
            // Safe bandwidth-wise: flushColorSync() only ever sends the
            // coalesced, rate-limited *pending* flush, not one message per
            // tick.
            MarkChanged(LED_START_I_HB);
        } else {
            // Main strip: no per-LED "live brightness" view in the app, so
            // only the visibility edge (fully off <-> lit) is worth a sync -
            // colour moves are already marked separately by TG_COLOR().
            const bool wasOff = (before == 0);
            const bool isOff  = (LED::State.CurrentBrightness[led] == 0);
            if (wasOff != isOff) MarkChanged(led);
        }
    }
    if (lisensReset) LISENS::ResetTime();
    return changed;
}

bool TG_BRIGHTNESS_ToTargetColor(int led, uint8_t brVal, uint8_t inc, bool lisensReset) {
    if (TG_BRIGHTNESS(led, brVal, inc, lisensReset)) {
        setPixel(led, LED::State.TargetColor[led].r, LED::State.TargetColor[led].g, LED::State.TargetColor[led].b, LED::State.CurrentBrightness[led], false);
        return true;
    }
    return false;
}

bool TG_BRIGHTNESS_ToCurrentColor(int led, uint8_t brVal, uint8_t inc, bool lisensReset) {
    if (TG_BRIGHTNESS(led, brVal, inc, lisensReset)) {
        setPixel(led, LED::State.CurrentColor[led].r, LED::State.CurrentColor[led].g, LED::State.CurrentColor[led].b, LED::State.CurrentBrightness[led], false);
        return true;
    }
    return false;
}

bool TG_BRIGHTNESS_ToStoredColor(int led, uint8_t brVal, uint8_t inc, bool lisensReset) {
    if (TG_BRIGHTNESS(led, brVal, inc, lisensReset)) {
        setPixel(led, LED::State.StoredColor[led].r, LED::State.StoredColor[led].g, LED::State.StoredColor[led].b, LED::State.CurrentBrightness[led], false);
        return true;
    }
    return false;
}

bool TG_COLOR(int led, int r, int g, int b, int inc, bool lisensReset) {
    if (led >= LED_NUM_TOTAL) return false;
    inc = (inc > 0) ? inc : 1;
    bool changed = stepColorProportional(LED::State.CurrentColor[led], r, g, b, inc);

    // Per-tick trace, off by default (Verbose only) - see TG_BRIGHTNESS()'s
    // comment on why this is intentionally chatty when turned on.
    DLOGV_LED("led=[%d] target=[%d,%d,%d] inc=[%d] changed=[%d]", led, r, g, b, inc, (int)changed);

    if (changed) {
        int markIdx = (led >= LED_START_I_HB) ? LED_START_I_HB : led;
        MarkChanged(markIdx);
    }
    if (lisensReset) LISENS::ResetTime();
    return changed;
}

bool TG_TEMPCOLOR(int led, int r, int g, int b, int inc, bool lisensReset) {
    if (led >= LED_NUM_TOTAL) return false;
    inc = (inc > 0) ? inc : 1;
    bool changed = stepColorProportional(LED::State.TargetColor[led], r, g, b, inc);
    if (lisensReset) LISENS::ResetTime();
    return changed;
}

bool FadeAllToZero(uint8_t brInc) {
    bool anyChanged = false;
    for (int i = 0; i < LED_NUM_TOTAL; i++) {
        if (TG_BRIGHTNESS(i, 0, brInc, false)) {
            setPixel(i, LED::State.CurrentColor[i].r, LED::State.CurrentColor[i].g, LED::State.CurrentColor[i].b, LED::State.CurrentBrightness[i], false);
            anyChanged = true;
        }
    }
    return anyChanged;
}

/* -- change tracking ------------------------------------------------------ */

void MarkChanged(int ledIdx) {
    if (ledIdx >= 0 && ledIdx < LED_NUM) BIT_SET(LED::State.Changed, ledIdx);
}

void MarkChangedRange(int start, int end) {
    if (start < 0) start = 0;
    if (end >= LED_NUM) end = LED_NUM - 1;
    for (int i = start; i <= end; i++) BIT_SET(LED::State.Changed, i);
}

uint8_t getChangedCount() {
    int count = 0;
    int bytes = (LED_NUM + 7) >> 3;
    for (int i = 0; i < bytes; i++) count += __builtin_popcount(LED::State.Changed[i]);
    return count;
}

bool IsChanged(int ledIdx) {
    if (ledIdx >= 0 && ledIdx < LED_NUM) return BIT_TEST(LED::State.Changed, ledIdx);
    return false;
}

/* -- lux compensation ------------------------------------------------------ */

uint8_t getLuxBrightness(int b) {
    int baseBr    = map(b, 0, APP_BRIGHT, 3, LED_BRIGHTNESS_MAX);
    int luxIndex  = constrain(LISENS::State.Lux, 1, 4) - 1;
    int luxOffset = LUX_BRIGHTNESS_OFFSET[luxIndex];
    return (uint8_t)constrain(baseBr + luxOffset, 0, 255);
}

uint16_t getLuxAdaptFactor() {
    int f = LISENS::State.Lux;
    return (f < 1) ? 1 : (uint16_t)f;
}

uint16_t getLuxAdaptDelay(uint16_t del) {
    uint16_t d = del / getLuxAdaptFactor();
    return (d < 1) ? 1 : d;
}

uint16_t getLuxAdaptInc(uint16_t inc) {
    uint32_t v = (uint32_t)inc * getLuxAdaptFactor();
    return (v > 255) ? 255 : (uint16_t)v;
}

/* -- HB helpers ------------------------------------------------------------ */

/** Called by _debug_all, T_LUX_BR_CHANGE, and 13/14 idle HB effects. */
int HB_GetBaseBr() {
    int br = getLuxBrightness(LED::State.StoredBrightness[LED_START_I_HB]);
    return (br > LED_BRIGHTNESS_MAX) ? LED_BRIGHTNESS_MAX : br;
}

void HB_SetAll(uint8_t r, uint8_t g, uint8_t b, uint8_t br, bool show) {
    for (int i = 0; i < LED_HB_NUM; i++) setPixel(HB(i), r, g, b, br, false);
    if (show) Show();
}

void HB_SetFromPreColor(uint8_t br, bool show) {
    for (int i = 0; i < LED_HB_NUM; i++) {
        int p = HB(i);
        setPixel(p, LED::State.TargetColor[p].r, LED::State.TargetColor[p].g, LED::State.TargetColor[p].b, br, false);
    }
    if (show) Show();
}

void HB_SetPixelFromPreColor(int i, uint8_t br) {
    int p = HB(i);
    setPixel(p, LED::State.TargetColor[p].r, LED::State.TargetColor[p].g, LED::State.TargetColor[p].b, br, false);
}

/* -- misc -------------------------------------------------------------------- */

void HsvToRgb(uint8_t h, uint8_t &r, uint8_t &g, uint8_t &b) {
    if (h < 85)       { r = 255 - h * 3; g = h * 3;        b = 0; }
    else if (h < 170) { h -= 85;  r = 0; g = 255 - h * 3;  b = h * 3; }
    else              { h -= 170; r = h * 3; g = 0;        b = 255 - h * 3; }
}

void getHarmoniousPair(CHSV &outA, CHSV &outB) {
    static const uint8_t offsets[] = { 128, 96, 160, 85, 170, 64 };
    uint8_t hA  = random(256);
    uint8_t off = offsets[random(sizeof(offsets))];
    uint8_t hB  = hA + off;
    outA = CHSV(hA, random(180, 255), random(180, 240));
    outB = CHSV(hB, random(180, 255), random(180, 240));
}

uint32_t getRandomColor() {
    uint16_t randSeed16 = random(65536);
    uint8_t  rand8      = (uint8_t)((randSeed16 * 2053 + 13849 + (randSeed16 >> 8)) & 0xFF);
    uint8_t randIndex = 0, x = 0, y = 0, d = 0;
    while (d < 42) {
        randIndex = random(256);
        x = abs(rand8 - randIndex);
        y = 255 - x;
        d = (x < y) ? x : y;
    }
    randIndex = 255 - randIndex;
    if (randIndex < 85) {
        return ((uint32_t)(255 - randIndex * 3) << 16) | (uint32_t)(randIndex * 3);
    } else if (randIndex < 170) {
        randIndex -= 85;
        return ((uint32_t)(randIndex * 3) << 8) | (255 - randIndex * 3);
    } else {
        randIndex -= 170;
        return ((uint32_t)(randIndex * 3) << 16) | ((uint32_t)(255 - randIndex * 3) << 8);
    }
}

void setRandomColor(bool z) {
    EE::Set(EE_TV_RANDOM_COLOR_START, z);
}

void setColorToSelected(uint8_t r, uint8_t g, uint8_t b) {
    if (APP::State.SelectedCacheDirty) APP::RefreshSelectedCache();
    for (int i = 0; i < APP::State.SelectedCount; i++) {
        int idx = APP::State.SelectedLedCache[i];
        LED::State.TargetColor[idx].r = r;
        LED::State.TargetColor[idx].g = g;
        LED::State.TargetColor[idx].b = b;
    }
}

void setBrightnessToSelected(uint8_t br) {
    if (APP::State.SelectedCacheDirty) APP::RefreshSelectedCache();
    for (int i = 0; i < APP::State.SelectedCount; i++) {
        LED::State.StoredBrightness[APP::State.SelectedLedCache[i]] = br;
    }
}

uint16_t getFpsLimitMs() {
    uint8_t idx = EE::Get(EE_OTHER_LED_FPS);
    if (idx >= LED_FPS_OPTIONS_TOTAL) idx = LED_FPS_DEFAULT_INDEX;
    return pgm_read_byte(&LED_FPS_TABLE[idx]);
}

bool ShouldRefresh(uint32_t now) {
    return LED::State.NeedsUpdate && (LED::State.LastUpdateTime == 0 || (uint32_t)(now - LED::State.LastUpdateTime) >= getFpsLimitMs());
}

void shuffleArray(uint8_t *array, int size) {
    for (int n = size - 1; n > 0; n--) {
        uint8_t r = random(n + 1);
        uint8_t t = array[n];
        array[n]  = array[r];
        array[r]  = t;
    }
}

/* -- zone colour helpers ---------------------------------------------------- */

void MOTION_SetColor(int r, int g, int b, int br) {
    DLOGV_LED("MOTION_SetColor rgb=[%d,%d,%d] br=[%d]", r, g, b, br);
    const int  brVal   = getLuxBrightness(br);
    const bool skipCOM = (MOTION::State.Status == motBED);

    if (!skipCOM) for (int i = 0; i < LED_COM_NUM; i++) setPixel(COM(i), r, g, b, brVal, false);
    for (int i = 0; i < LED_BED_NUM; i++) setPixel(BED(i), r, g, b, brVal, false);
    HB_SetAll(r, g, b, brVal, false);
    Show();

    MOTION::State.Color.r = r;
    MOTION::State.Color.g = g;
    MOTION::State.Color.b = b;
    EE::MarkMotionChanged();
    EE::WriteTime();
}

void UDPRAW_SetColor(int r, int g, int b, int br) {
    const int brVal = getLuxBrightness(br);
    for (int i = 0; i < LED_COM_NUM;  i++) setPixel(COM(i),  r, g, b, brVal, false);
    for (int i = 0; i < LED_BED_NUM;  i++) setPixel(BED(i),  r, g, b, brVal, false);
    for (int i = 0; i < LED_LAMP_NUM; i++) setPixel(LAMP(i), r, g, b, brVal, false);
    HB_SetAll(r, g, b, brVal, false);

    // Show() alone wouldn't reach hardware here - Refresh() bails while
    // UDPRAW is active and this only fires on a discrete change, not per
    // packet, so an immediate push is cheap and correct.
    stripBack.show();
    stripHB.show();

    LED::State.StreamColor.r    = r;
    LED::State.StreamColor.g    = g;
    LED::State.StreamColor.b    = b;
    LED::State.StreamBrightness = br;
    EE::MarkUdpChanged();
    EE::WriteTime();
}

void setDualColorMapping(uint8_t r1, uint8_t g1, uint8_t b1, uint8_t r2, uint8_t g2, uint8_t b2) {
    struct ZoneInfo { int start; int count; int brIdx; };
    static const ZoneInfo zones[] = {
        { LED_START_I_TV,   LED_TV_NUM,   EE_TV_BR_TV   },
        { LED_START_I_COM,  LED_COM_NUM,  EE_TV_BR_COM  },
        { LED_START_I_UCOM, LED_UCOM_NUM, EE_TV_BR_UCOM },
        { LED_START_I_BED,  LED_BED_NUM,  EE_TV_BR_BED  },
        { LED_START_I_LAMP, LED_LAMP_NUM, EE_TV_BR_LAMP },
        // HB's own dual-color brightness (id 45, "HEARTBEAT" on the app's
        // Dual Color tab). Only the fake placeholder slot (count=1) gets
        // written here - T_DUAL_COLOR/T_SHAKE_DUAL_COLOR read it back via
        // StoredBrightness[LED_START_I_HB] for every real HB pixel; the
        // StoredColor write below is harmless/unused for HB (its actual
        // rendered colour is set separately, split red/blue by both
        // callers), same as every other zone's write here.
        { LED_START_I_HB,   LED_HB_NUM_FAKE, EE_HB_BRIGHTNESS },
    };
    static const int NUM_ZONES = sizeof(zones) / sizeof(zones[0]);

    for (int z = 0; z < NUM_ZONES; z++) {
        const ZoneInfo &zone = zones[z];
        const int       half = zone.count >> 1;
        const uint8_t   br   = EE::Get(zone.brIdx);
        for (int i = 0; i < zone.count; i++) {
            int n = (zone.start == LED_START_I_UCOM) ? UCOM(i) : (zone.start + i);
            const bool left = (i < half);
            LED::State.StoredColor[n]      = left ? CRGB(r1, g1, b1) : CRGB(r2, g2, b2);
            LED::State.StoredBrightness[n] = br;
            EE::MarkColorChanged(n);
        }
    }
}

/* -- transition tasks -------------------------------------------------------- */

void T_LUX_BR_CHANGE(SCHED::TaskId taskId) {
    (void)taskId;
    bool anyChanged = false;
    const int limit   = LED_NUM_TOTAL;
    const int brInc   = 1 /* was EE_TV_ON_BR_CL_INC - now dead, TG_COLOR/TG_BRIGHTNESS ignore this and compute their own dynamic step */;   // raw EE - lux change is NOT speed-adapted
    const int hbTgtBr = HB_GetBaseBr();

    for (int i = 0; i < limit; i++) {
        const int targetBr = IsHB(i) ? hbTgtBr : getLuxBrightness(LED::State.StoredBrightness[i]);
        if (TG_BRIGHTNESS(i, targetBr, brInc, false)) {
            // setPixel() forces CurrentColor to black at brVal==0 - this call
            // only intends to re-render the SAME colour at a new brightness,
            // so snapshot+restore it around the call (see 00_PLAN.md's
            // "setPixel black-at-zero" problem note).
            const CRGB steppedColor = LED::State.CurrentColor[i];
            setPixel(i, steppedColor.r, steppedColor.g, steppedColor.b, LED::State.CurrentBrightness[i], false);
            LED::State.CurrentColor[i] = steppedColor;
            anyChanged = true;
        }
    }

    if (anyChanged) {
        Show();
    } else {
        SCHED::KillAllUnlocked();
        HB::EndTask();
        HB::StartEffect(true, false, false);
    }
}

void T_SMOOTH_CHANGE(SCHED::TaskId taskId) {
    SCHED::Scratch &S = SCHED::ScratchFor(taskId);
    bool moving = false;
    const int  inc              = 1 /* was EE_TV_ON_BR_CL_INC - now dead, TG_COLOR/TG_BRIGHTNESS ignore this and compute their own dynamic step */;
    const int  animationMode    = S.paramA;
    const bool isBrightnessMode = (animationMode == 1);

    if (S.phase == 0) S.phase = 1;

    if (APP::State.SelectedCacheDirty) APP::RefreshSelectedCache();

    for (int cacheIdx = 0; cacheIdx < APP::State.SelectedCount; cacheIdx++) {
        const int ledN = APP::State.SelectedLedCache[cacheIdx];
        const bool isHB       = IsHB(ledN);
        const int  iterations = isHB ? LED_HB_NUM : 1;
        const int  targetBr   = isBrightnessMode ? getLuxBrightness(LED::State.StoredBrightness[ledN]) : 0;
        const bool  hbDual = isHB && isBrightnessMode && EE::Get(EE_HB_DUAL_COLOR);
        const int   halfPt = LED_HB_NUM >> 1;

        for (int i = 0; i < iterations; i++) {
            const int idx       = isHB ? HB(i) : ledN;
            bool      ledChanged = false;

            if (isBrightnessMode) {
                ledChanged = TG_BRIGHTNESS(idx, targetBr, inc, false);
            } else {
                ledChanged = TG_COLOR(idx, LED::State.TargetColor[ledN].r, LED::State.TargetColor[ledN].g, LED::State.TargetColor[ledN].b, inc);
            }

            if (ledChanged) {
                CRGB renderColor;
                if (hbDual) {
                    const int ref = (i < halfPt) ? UCOM(0) : UCOM(1);
                    renderColor = LED::State.StoredColor[ref];
                } else {
                    renderColor = isBrightnessMode ? LED::State.StoredColor[ledN] : LED::State.CurrentColor[idx];
                }
                const CRGB steppedColor = LED::State.CurrentColor[idx];
                setPixel(idx, renderColor.r, renderColor.g, renderColor.b, LED::State.CurrentBrightness[idx], false);
                if (!isBrightnessMode) LED::State.CurrentColor[idx] = steppedColor;
                moving = true;
            }
        }
    }

    if (moving) {
        Show();
        return;
    }

    SCHED::KillAllUnlocked();
    DLOG_LED("T_SMOOTH_CHANGE done, mode=[%s] selected=[%d] ambient=[%d]", isBrightnessMode ? "brightness" : "color", APP::State.SelectedCount, (int)APP::Am.Status);

    if (APP::Am.Status) {
        // Copy only the LEDs actually in THIS fade - a blanket copy would
        // silently confirm a transiently-wrong CurrentColor (e.g. from
        // T_LUX_BR_CHANGE's brightness-0 self-refresh) into permanent storage.
        for (int cacheIdx = 0; cacheIdx < APP::State.SelectedCount; cacheIdx++) {
            const int ledN = APP::State.SelectedLedCache[cacheIdx];
            LED::State.AmbientBackgroundColor[ledN]      = LED::State.CurrentColor[ledN];
            LED::State.AmbientBackgroundBrightness[ledN] = LED::State.CurrentBrightness[ledN];
            BIT_SET(EE_AmbientChanged, ledN);
        }
    } else if (!isBrightnessMode) {
        for (int cacheIdx = 0; cacheIdx < APP::State.SelectedCount; cacheIdx++) {
            const int ledN = APP::State.SelectedLedCache[cacheIdx];
            LED::State.StoredColor[ledN] = LED::State.CurrentColor[ledN];
            BIT_SET(EE_ColorChanged, ledN);
        }
        if (LED_NUM > LED_START_I_HB) {
            CRGB hbColor = LED::State.CurrentColor[LED_NUM - 1];
            for (int j = 0; j < LED_HB_NUM; j++) LED::State.TargetColor[HB(j)] = hbColor;
        }
    } else {
        for (int cacheIdx = 0; cacheIdx < APP::State.SelectedCount; cacheIdx++) {
            EE::MarkColorChanged(APP::State.SelectedLedCache[cacheIdx]);
        }
    }

    if (APP::Am.Status) {
        S.phase = 3;
        SCHED::AddTask("T_SMOOTH_CHANGE", "T_AMBIENT_MODE_ON", T_AMBIENT_MODE_ON, SCHED::Unit::MS,
                     SMOOTH_CHANGE_TICK_MS * 3,
                     (uint32_t)EE::Get(EE_OTHER_AMBIENT_MODE_TIME) * 60000, false);
    } else if (!TV::State.Status) {
        SCHED::AddTask("T_SMOOTH_CHANGE", "T_LEDS_TO_OFF", T_LEDS_TO_OFF, SCHED::Unit::MS,
                     SMOOTH_CHANGE_TICK_MS * 3,
                     S_TO_MS(EE::Get(EE_OTHER_TO_OFF_TIME)), false);
    }

    EE::WriteTime();
    APP::updDeltaColors();
    HB::StartEffect(true, false, false);
}

void T_DUAL_COLOR(SCHED::TaskId taskId) {
    SCHED::Scratch &S = SCHED::ScratchFor(taskId);

    if (S.phase == 1) {
        if (FadeAllToZero(1 /* was EE_TV_ON_BR_CL_INC - now dead, TG_COLOR/TG_BRIGHTNESS ignore this and compute their own dynamic step */)) {
            Show();
            return;
        }
        uint8_t r1 = LED::State.TargetColor[0].r, g1 = LED::State.TargetColor[0].g, b1 = LED::State.TargetColor[0].b;
        uint8_t r2 = LED::State.TargetColor[1].r, g2 = LED::State.TargetColor[1].g, b2 = LED::State.TargetColor[1].b;
        setDualColorMapping(r1, g1, b1, r2, g2, b2);

        const int halfHb = LED_HB_NUM >> 1;
        for (int i = 0; i < LED_HB_NUM; i++) {
            LED::State.CurrentColor[HB(i)].r = LED::State.TargetColor[(i < halfHb) ? 0 : 1].r;
            LED::State.CurrentColor[HB(i)].g = LED::State.TargetColor[(i < halfHb) ? 0 : 1].g;
            LED::State.CurrentColor[HB(i)].b = LED::State.TargetColor[(i < halfHb) ? 0 : 1].b;
        }

        APP::updDeltaColors();
        S.phase = 2;
        SCHED::SetInterval(taskId, SCHED::Unit::MS, SMOOTH_CHANGE_TICK_MS);
        return;
    }

    if (S.phase == 2) {
        bool      moving    = false;
        const int fadeInc   = 1 /* was EE_TV_ON_BR_CL_INC - now dead, TG_COLOR/TG_BRIGHTNESS ignore this and compute their own dynamic step */;
        const int hbTgtBr   = getLuxBrightness(LED::State.StoredBrightness[LED_START_I_HB]);

        for (int i = 0; i < LED_NUM_TOTAL; i++) {
            const bool isHB    = IsHB(i);
            const int  targetBr = isHB ? hbTgtBr : getLuxBrightness(LED::State.StoredBrightness[i]);
            if (TG_BRIGHTNESS(i, targetBr, fadeInc, false)) {
                uint8_t r = isHB ? LED::State.CurrentColor[i].r : LED::State.StoredColor[i].r;
                uint8_t g = isHB ? LED::State.CurrentColor[i].g : LED::State.StoredColor[i].g;
                uint8_t b = isHB ? LED::State.CurrentColor[i].b : LED::State.StoredColor[i].b;
                setPixel(i, r, g, b, LED::State.CurrentBrightness[i], false);
                moving = true;
            }
        }

        if (moving) { Show(); return; }

        SCHED::KillAllUnlocked();
        DLOG_LED("T_DUAL_COLOR done, tvOn=[%d]", (int)TV::State.Status);
        if (!TV::State.Status) {
            SCHED::AddTask("T_DUAL_COLOR", "T_LEDS_TO_OFF", T_LEDS_TO_OFF, SCHED::Unit::MS,
                         SMOOTH_CHANGE_TICK_MS * 3, S_TO_MS(EE::Get(EE_OTHER_TO_OFF_TIME)), false);
        }
        EE::WriteTime();
        APP::updDeltaColors();
        memcpy(LED::State.TargetColor, LED::State.CurrentColor, LED_NUM_TOTAL * sizeof(CRGB));
        HB::StartEffect(true, false, false);
    }
}

void T_SHAKE_DUAL_COLOR(SCHED::TaskId taskId) {
    SCHED::Scratch &S = SCHED::ScratchFor(taskId);
    const int totalLeds = LED_NUM - LED_HB_NUM_FAKE;
    const int halfHb   = LED_HB_NUM >> 1;

    if (S.phase == 1) {
        if (S.paramB < 20) {
            byte randR[2] = { (byte)random(256), (byte)random(256) };
            byte randG[2] = { (byte)random(256), (byte)random(256) };
            byte randB[2] = { (byte)random(256), (byte)random(256) };

            uint8_t tvSide[LED_NUM];
            for (int i = 0; i < LED_NUM; i++) tvSide[i] = 0;
            for (int i = 0; i < LED_TV_NUM; i++) {
                int ledIdx = TV(i);
                tvSide[ledIdx] = (i < (LED_TV_NUM >> 1)) ? 0 : 1;
            }

            for (int ledN = 0; ledN < totalLeds; ledN++) {
                int side = tvSide[ledN];
                setPixel(ledN, randR[side], randG[side], randB[side], LED::State.CurrentBrightness[ledN], false);
            }
            for (int i = 0; i < LED_HB_NUM; i++) {
                int hIdx = HB(i);
                int side = (i < halfHb) ? 0 : 1;
                setPixel(hIdx, randR[side], randG[side], randB[side], LED::State.CurrentBrightness[hIdx], false);
            }

            Show();
            S.paramB++;
            SCHED::SetInterval(taskId, SCHED::Unit::MS, 50);
        } else {
            S.phase = 2; S.paramB = 0;
            SCHED::SetInterval(taskId, SCHED::Unit::MS, 1);
        }
        return;
    }

    if (S.phase == 2) {
        setDualColorMapping(
            LED::State.TargetColor[0].r, LED::State.TargetColor[0].g, LED::State.TargetColor[0].b,
            LED::State.TargetColor[1].r, LED::State.TargetColor[1].g, LED::State.TargetColor[1].b);
        S.phase = 3;
        SCHED::SetInterval(taskId, SCHED::Unit::MS, SMOOTH_CHANGE_TICK_MS);
        return;
    }

    if (S.phase == 3) {
        bool moving = false;
        const int brInc = 1 /* was EE_TV_ON_BR_CL_INC - now dead, TG_COLOR/TG_BRIGHTNESS ignore this and compute their own dynamic step */;
        const int hbTgtBr = getLuxBrightness(LED::State.StoredBrightness[LED_START_I_HB]);

        for (int i = 0; i < LED_NUM_TOTAL; i++) {
            int tarR, tarG, tarB, targetBr;
            if (i >= LED_START_I_HB && i < LED_START_I_HB + LED_HB_NUM) {
                const int hLocal = i - LED_START_I_HB;
                const int side   = (hLocal < halfHb) ? 0 : 1;
                tarR = LED::State.TargetColor[side].r;
                tarG = LED::State.TargetColor[side].g;
                tarB = LED::State.TargetColor[side].b;
                targetBr = hbTgtBr;
            } else {
                tarR = LED::State.StoredColor[i].r;
                tarG = LED::State.StoredColor[i].g;
                tarB = LED::State.StoredColor[i].b;
                targetBr = getLuxBrightness(LED::State.StoredBrightness[i]);
            }
            bool cC = TG_COLOR(i, tarR, tarG, tarB, brInc);
            bool cB = TG_BRIGHTNESS(i, targetBr, brInc, false);
            if (cC || cB) {
                setPixel(i, LED::State.CurrentColor[i].r, LED::State.CurrentColor[i].g, LED::State.CurrentColor[i].b, LED::State.CurrentBrightness[i], false);
                moving = true;
            }
        }

        if (moving) { Show(); return; }

        SCHED::KillAllUnlocked();
        DLOG_LED("T_SHAKE_DUAL_COLOR done, tvOn=[%d]", (int)TV::State.Status);
        if (!TV::State.Status) {
            SCHED::AddTask("T_SHAKE_DUAL_COLOR", "T_LEDS_TO_OFF", T_LEDS_TO_OFF, SCHED::Unit::MS,
                         SMOOTH_CHANGE_TICK_MS * 3, S_TO_MS(EE::Get(EE_OTHER_TO_OFF_TIME)), false);
        }
        EE::WriteTime();
        APP::updDeltaColors();
        memcpy(LED::State.TargetColor, LED::State.CurrentColor, LED_NUM_TOTAL * sizeof(CRGB));
        HB::StartEffect(true, false, false);
    }
}

void T_AMBIENT_MODE_ON(SCHED::TaskId taskId) {
    SCHED::Scratch &S = SCHED::ScratchFor(taskId);
    const int phase = S.phase;
    const int inc = 1 /* was EE_OTHER_BR_CL_INC - now dead, see dynamicInc() */;
    bool active = false;

    if (phase == 1 || phase == 3) {
        for (int i = 0; i < LED_NUM_TOTAL; i++) {
            if (LED::TG_BRIGHTNESS_ToCurrentColor(i, 0, inc, false)) active = true;
        }
        if (active) { LED::Show(); return; }

        if (phase == 1) {
            DLOG_LED("T_AMBIENT_MODE_ON phase 1->2 (faded to black, now restoring background)");
            S.phase = 2;
            SCHED::SetInterval(taskId, SCHED::Unit::MS, SMOOTH_CHANGE_TICK_MS);
        } else {
            DLOG_LED("T_AMBIENT_MODE_ON exiting (timer elapsed)");
            APP::Am.Status = false;
            MOTION::State.Status = motON;
            TV::State.Status = false;
            SCHED::KillAllUnlocked();
            LED::setAll(0, 0, 0, 0);
            LED::Show();
            APP::updStatus("LED::T_AMBIENT_MODE_ON");
            APP::updDeltaColors();
            DIF::AutoOff();
        }
        return;
    }

    if (phase == 2) {
        for (int i = 0; i < LED_NUM; i++) {
            const bool isHB = LED::IsHB(i);
            const int subLoop = isHB ? LED_HB_NUM : 1;
            const int targetBr = LED::getLuxBrightness(LED::State.AmbientBackgroundBrightness[i]);
            for (int j = 0; j < subLoop; j++) {
                const int idx = isHB ? LED::HB(j) : i;
                if (LED::TG_BRIGHTNESS(idx, targetBr, inc, false)) {
                    LED::setPixel(idx, LED::State.AmbientBackgroundColor[i].r, LED::State.AmbientBackgroundColor[i].g, LED::State.AmbientBackgroundColor[i].b, LED::State.CurrentBrightness[idx], false);
                    active = true;
                }
            }
        }

        if (active) { LED::Show(); return; }

        SCHED::KillAllUnlocked();
        S.phase = 3;
        uint32_t delayMs = (uint32_t)EE::Get(EE_OTHER_AMBIENT_MODE_TIME) * 60000;
        DLOG_LED("T_AMBIENT_MODE_ON phase 2->3, background restored, holding for [%lu] ms", (unsigned long)delayMs);
        SCHED::AddTask("T_AMBIENT_MODE_ON", "T_AMBIENT_MODE_ON", T_AMBIENT_MODE_ON, SCHED::Unit::MS, SMOOTH_CHANGE_TICK_MS, delayMs, false);
        APP::updStatus("LED::T_AMBIENT_MODE_ON");
        APP::updDeltaColors();
    }
}

void T_LEDS_TO_OFF(SCHED::TaskId taskId) {
    (void)taskId;
    if (FadeAllToZero(1 /* was EE_TV_ON_BR_CL_INC - now dead, TG_COLOR/TG_BRIGHTNESS ignore this and compute their own dynamic step */)) {
        Show();
    } else {
        DLOG_LED("T_LEDS_TO_OFF done - all LEDs at 0");
        MOTION::State.Status = motON;
        APP::updStatus("LED::T_LEDS_TO_OFF");
        APP::updColors_Force();
        ForceOffAndKillTasks("T_LEDS_TO_OFF");
    }
}

} // namespace LED
