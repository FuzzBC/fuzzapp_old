/**
 * File:        WifiFx.cpp
 * Description: "Connecting to WiFi" light effect (centre fill) on the COM
 *              LEDs. Light grows from the middle pair to both ends, fades
 *              and starts again: blue until the first connection since
 *              power-on, orange when a lost link is being restored. Two
 *              green blinks follow once the link is up.
 *
 *              The effect owns the COM LEDs while it runs. LED::
 *              H_writeStripPixel(), the only way to the strip buffers, asks
 *              Locked() and drops writes to them. LED::setPixel() still
 *              records colour and brightness, so whatever other effects or
 *              the app did meanwhile appears when the lock ends.
 *
 *              It is not a scheduler task, because setup() and the waits in
 *              Net.cpp must be able to draw it before and between loop()
 *              passes. With the lights switched off in the app it stays dark.
 * Author:      FuzzBC
 * Date:        2026-12-22
 */
#include "WifiFx.h"                                                   // this file's own declarations
#include "Globals.h"                                                  // stripFront, LED::State, zone constants, WIFIFX_* timing
#include "Led.h"                                                      // LED::COM, LED::setPixel, LED::getLuxBrightness
#include "Net.h"                                                      // NET::Connected_Cached

namespace WIFIFX {                                                    // WiFi connecting effect

enum Phase : uint8_t { fxOff, fxConnecting, fxDone };                 // not running, link is down, link just came up

static uint8_t  g_phase     = fxOff;                                  // what the effect is doing now
static bool     g_wasLinked = false;                                  // true after the first connection since power-on
static bool     g_down      = false;                                  // link state seen by the previous Tick()
static uint32_t g_downSince = 0;                                      // millis() when the link was first seen down
static uint32_t g_start     = 0;                                      // millis() when the current phase started
static uint32_t g_lastFrame = 0;                                      // millis() of the last frame drawn

/**
 * Tells whether the effect owns a LED right now.
 *
 * @param gIdx Global LED index.
 * @returns True for a COM LED while the effect runs.
 */
bool Locked(int gIdx) {                                               // true while nobody else may draw this LED
    return g_phase != fxOff && gIdx >= LED_START_I_COM && gIdx < LED_START_I_COM + LED_COM_NUM; // running, and inside the COM zone
}

/**
 * Tells whether the closing green blinks are being shown.
 *
 * @returns True during the green blinks.
 */
bool Finishing() {                                                    // true during the green blinks
    return g_phase == fxDone;                                         // the link is up, the blinks are not over yet
}

/**
 * Draws one COM LED straight into the strip buffer, past the lock.
 *
 * @param i     COM LED, 0..LED_COM_NUM-1.
 * @param r     Red at full level.
 * @param g     Green at full level.
 * @param b     Blue at full level.
 * @param level Level, 0-255.
 * @returns void.
 */
static void draw(int i, uint8_t r, uint8_t g, uint8_t b, uint8_t level) { // writes one LED of the effect
    const uint32_t k = (uint32_t)LED::getLuxBrightness(WIFIFX_BRIGHTNESS) * level; // room-light brightness times effect level
    stripFront.setPixelColor(LED::COM(i), stripFront.Color(LED::Limit(r * k / 65025, EE_TV_MAX), // scale each channel, 65025 = 255 * 255
        LED::Limit(g * k / 65025, EE_TV_MAX), LED::Limit(b * k / 65025, EE_TV_MAX))); // and keep to the strip's maximum
}

/**
 * Starts a phase of the effect.
 *
 * @param phase New phase.
 * @returns void.
 */
static void enter(uint8_t phase) {                                    // switches to another phase
    g_phase     = phase;                                              // remember it
    g_start     = millis();                                           // its clock starts now
    g_lastFrame = g_start - WIFIFX_FRAME_MS;                          // draw the first frame at once
}

/**
 * Ends the effect: unlocks the COM LEDs and puts back what they should show.
 *
 * @returns void.
 */
static void release() {                                               // gives the COM LEDs back
    g_phase = fxOff;                                                  // unlock first, otherwise the writes below are dropped
    for (int i = 0; i < LED_COM_NUM; i++) {                           // walk the COM LEDs
        const int  p = LED::COM(i);                                   // global index of this LED
        const CRGB c = LED::State.CurrentColor[p];                    // colour recorded while it was locked
        LED::setPixel(p, c.r, c.g, c.b, LED::State.CurrentBrightness[p], false); // draw it for real
    }
    stripFront.show();                                                // show it now, also during an ambilight stream
}

/**
 * Draws one frame of the current phase.
 *
 * @param t Milliseconds since the phase started.
 * @returns void.
 */
static void frame(uint32_t t) {                                       // draws one frame
    if (g_phase == fxDone) {                                          // link is up: blink green
        const uint8_t level = (t % WIFIFX_BLINK_MS < WIFIFX_BLINK_ON_MS) ? 255 : 0; // lit in the first part of each blink
        for (int i = 0; i < LED_COM_NUM; i++) draw(i, 0, 220, 90, level); // all LEDs together
    } else {                                                          // link is down: fill from the centre
        const int32_t half = LED_COM_NUM / 2;                         // LED pairs from the centre to one end
        const int32_t fill = WIFIFX_FILL_MS;                          // length of the fill part
        const int32_t rest = WIFIFX_CYCLE_MS - WIFIFX_FILL_MS;        // length of the fade part
        const int32_t c    = t % WIFIFX_CYCLE_MS;                     // position inside one fill-and-fade cycle
        const int32_t fade = (c < fill) ? 255 : 255 * (fill + rest - c) / rest; // full while filling, then down to 0
        const int32_t head = ((c < fill) ? c : fill) * half * 255 / fill; // how far the light has grown, 255 per pair
        const uint8_t r = g_wasLinked ? 255 : 30;                     // orange for a reconnect, blue for the first connect
        const uint8_t g = 120;                                        // the same in both colours
        const uint8_t b = g_wasLinked ? 0 : 255;                      // blue only for the first connect
        for (int32_t k = 0; k < half; k++) {                          // pair 0 is the middle one
            const int32_t grown = head - k * 255;                     // how much of this pair is lit
            const uint8_t level = ((grown < 0) ? 0 : (grown > 255) ? 255 : grown) * fade / 255; // the pair at the edge is only partly lit
            draw(half - 1 - k, r, g, b, level);                       // LED towards the first end
            draw(half + k, r, g, b, level);                           // its mirror towards the other end
        }
    }
    stripFront.show();                                                // push the front strip only, this takes about 1.3 ms
}

/**
 * Follows the WiFi link and draws the effect. Never waits.
 * A link that was up must be down for WIFIFX_DEBOUNCE_MS before the effect
 * starts, so one failed status question to the WiFi chip shows nothing.
 *
 * @returns void.
 */
void Tick() {                                                         // starts, draws and ends the effect
    const bool     up  = NET::Connected_Cached();                     // link state, refreshed twice a second by loop()
    const uint32_t now = millis();                                    // own clock, TimeNow stands still in setup() and in waits

    if (!up && !g_down) g_downSince = now;                            // the link has just gone down
    g_down = !up;                                                     // remember for the next call

    if (!LED::State.Enabled) {                                        // lights are switched off in the app
        if (g_phase != fxOff) release();                              // give the LEDs back
        if (up) g_wasLinked = true;                                   // the next drop is a reconnect
        return;                                                       // stay dark
    }

    if (up) {                                                         // the link is up
        if (g_phase == fxConnecting) enter(fxDone);                   // it has just come up: start the green blinks
        g_wasLinked = true;                                           // the next drop is a reconnect
    } else if (g_phase != fxConnecting && (!g_wasLinked || now - g_downSince >= WIFIFX_DEBOUNCE_MS)) { // never connected yet, or really down
        enter(fxConnecting);                                          // lock the LEDs and start filling
    }

    const uint32_t t = millis() - g_start;                            // age of the phase, enter() may have just restarted it
    if (g_phase == fxDone && t >= WIFIFX_BLINKS * WIFIFX_BLINK_MS) release(); // blinks are over
    if (g_phase == fxOff || millis() - g_lastFrame < WIFIFX_FRAME_MS) return; // nothing to draw yet

    g_lastFrame = millis();                                           // stamp this frame
    frame(t);                                                         // draw it
}

/**
 * Waits like delay(), but keeps the effect moving.
 *
 * @param ms Milliseconds to wait.
 * @returns void.
 */
void Wait(uint32_t ms) {                                              // blocking wait with a moving effect
    const uint32_t start = millis();                                  // start of the wait
    while (millis() - start < ms) {                                   // until the time is over
        Tick();                                                       // next frame, if due
        yield();                                                      // let the core do its background work
    }
}

} // namespace WIFIFX
