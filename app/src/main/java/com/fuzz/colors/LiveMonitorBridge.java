package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import com.fuzz.colors.protocol.ProtocolOpcodes;                      // TelemLiveMonitorPayload

/**
 * File:        LiveMonitorBridge.java
 * Description: Tiny pub/sub bridge between DataReceive's transport-
 *              agnostic frame dispatch and the DBG > REALTIME popup - at
 *              most one listener at a time (the popup, while open),
 *              deliberately NOT routed through StatusManager since this
 *              is ephemeral live-debugging data with no reason to be
 *              cached or observed by the rest of the app the way real
 *              device state is. DataReceive calls dispatch() on whatever
 *              thread the frame arrived on (UDP receive thread or MQTT
 *              callback thread, never the UI thread) - the listener is
 *              responsible for hopping to the UI thread itself if it
 *              needs to touch views.
 * Author:      FuzzBC
 * Date:        2026-09-12
 */
class LiveMonitorBridge {                                             // pub/sub bridge for TELEM_LIVE_MONITOR frames

    /** Implemented by whoever wants to observe live TELEM_LIVE_MONITOR frames while registered. */
    interface Listener {                                              // callback shape for a registered observer
        /**
         * Called once per TELEM_LIVE_MONITOR frame received.
         *
         * @param p Decoded payload - tv_pin_raw/tv_pin_state/motion_com/motion_bed/light_raw/light_bracket/rssi_dbm/free_ram.
         * @returns void — the listener applies the values as a side effect (e.g. updates popup UI).
         */
        void onLiveMonitorFrame(ProtocolOpcodes.TelemLiveMonitorPayload p); // one frame's decoded fields
    }

    private static volatile Listener sListener = null;                // the single currently-registered listener, if any

    /**
     * Registers the given listener, replacing any previous one - only
     * one popup can meaningfully be "the" live observer at a time.
     *
     * @param l Listener to register; every dispatch()ed frame reaches this until unregister() or another register().
     * @returns void — replaces the registered listener as a side effect.
     */
    static void register(Listener l) {                               // registers the (single) live-monitor observer
        sListener = l;                                                  // replace whatever was registered before
    }

    /**
     * Unregisters a listener, but only if it's still the currently
     * registered one - guards against a stale popup's onDestroy()
     * accidentally clearing a newer popup's registration.
     *
     * @param l The listener to remove.
     * @returns void — clears the registration if it matches, as a side effect.
     */
    static void unregister(Listener l) {                              // unregisters, only if still the current listener
        if (sListener == l) sListener = null;                          // only clear if nothing else re-registered since
    }

    /**
     * Forwards one decoded frame to the currently-registered listener,
     * if any. No-op (frame silently dropped) when nothing is registered -
     * the board may still be mid-lease-expiry after a popup closes, so a
     * few frames arriving with nobody listening is expected, not an error.
     *
     * @param p Decoded TELEM_LIVE_MONITOR payload.
     * @returns void — invokes the listener as a side effect.
     */
    static void dispatch(ProtocolOpcodes.TelemLiveMonitorPayload p) {  // forwards one frame to the registered listener, if any
        Listener l = sListener;                                         // snapshot once - avoids a race against a concurrent unregister()
        if (l != null) l.onLiveMonitorFrame(p);                         // forward, if anyone's listening
    }
}
