/**
 * File:        Net.cpp
 * Description: WiFi + NTP/RTC network layer. Owns the WiFi connect/
 *              reconnect state machine (Setup/Connect/Check/Reconnect),
 *              the cached connectivity check other modules poll every
 *              loop, the fixed per-deployment MQTT device id, and the
 *              NTP-backed RTC (RTC_Begin/RTC_Parse/RTC_Resync/
 *              RTC_RetryTask) that keeps NET::Date.time[] current.
 * Author:      FuzzBC
 * Date:        2026-08-27
 */
#include "Net.h"                                                     // this file's own declarations
#include "Globals.h"                                                 // NET_WifiSt, NET::Wifi, NET::Date, RTC_TimeClient, TimeNow
#include "Udpraw.h"                                                  // UDPRAW::State.Status, UDPRAW::UdpSet()
#include "AppLink.h"                                                 // APP::UdpSet(), APP::termMsgLog
#include "DifLink.h"                                                 // DIF::UdpSet()
#include "Debug.h"                                                   // DLOG_NET/DLOGV_NET macros

namespace NET {                                                      // WiFi + NTP/RTC network namespace

/**
 * Pauses for a short interval while allowing background tasks to run
 * (yield() in a tight loop) - used for network retry/DHCP polling delays.
 *
 * @param ms Milliseconds to wait.
 * @returns void — blocks for ms milliseconds, yielding, as a side effect.
 */
static void WaitWithYield(uint32_t ms) {                            // busy-waits for ms while yielding to background tasks
    unsigned long start = millis();                                  // start timestamp
    while ((millis() - start) < ms) {                                 // loop until the requested duration has elapsed
        yield();                                                       // let background tasks (WiFi stack, etc.) run
    }
}

/**
 * Initialises the network stack: starts the WiFi handshake, blocks up to
 * NET_CONNECT_TIMEOUT s for WL_CONNECTED, and on success stamps the
 * connect time and triggers the first RTC_Begin(). On failure, schedules
 * a one-shot Reconnect after NET_RETRY_DELAY s. Registers Check() as a
 * locked repeating health-check task regardless of outcome, so the
 * system self-heals after setup. Call once in setup().
 *
 * @returns void — initializes WiFi/NTP and schedules the health-check task as a side effect.
 */
void Setup() {                                                        // initializes the network stack at boot
    Connect();                                                         // start the WiFi handshake

    uint8_t ticks = (uint8_t)(NET_CONNECT_TIMEOUT * 2);                // 500ms ticks within the connect timeout
    uint8_t elapsed = 0;                                               // ticks actually consumed (diagnostic only)

    while (!IsConnected() && ticks > 0) {                              // block until connected or timeout
        WaitWithYield(500);                                            // wait one tick, yielding
        ticks--;                                                        // consume one tick
        elapsed++;                                                      // track elapsed ticks
    }
    (void)elapsed;                                                     // unused beyond tracking, silence the warning

    if (IsConnected()) {                                               // WiFi came up within the timeout
        NET_WifiSt = netWifiOK;                                        // mark WiFi state as OK
        IPAddress ip = getIP();                                        // wait for a DHCP-assigned IP
        APP::termMsgLog(APP_LOG_INF, APP_SRC_NET, "NET", "Setup", "WiFi connected, IP [%d.%d.%d.%d] RSSI [%d] dBm",
            ip[0], ip[1], ip[2], ip[3], (int)WiFi.RSSI());             // log the successful connection

        RTC_Begin();                                                    // start the NTP sync
        setConnectTime(false);                                         // stamp the connect time
    } else {                                                            // WiFi did not connect within the timeout
        NET_WifiSt = netWifiRetrying;                                  // mark WiFi state as retrying
        APP::termMsgLog(APP_LOG_WRN, APP_SRC_NET, "NET", "Setup", "WiFi connect FAILED after [%d] s - retrying in background", NET_CONNECT_TIMEOUT); // log the failure

        SCHED::AddTask("NET_Setup", "Reconnect", Reconnect, SCHED::Unit::S, NET_RETRY_DELAY, NET_RETRY_DELAY, false); // schedule a one-shot retry
    }

    SCHED::AddTask("NET_Setup", "NET_Check", Check, SCHED::Unit::S, NET_CHECK_TIME, 0, true); // register the locked repeating health check
}

/**
 * Periodic background health check, locked (survives KillAllUnlocked()).
 * Skips entirely while UDPRAW is streaming. On disconnect: issues an
 * immediate Connect(), clears the connect stamp, and schedules a one-shot
 * unlocked Reconnect. On regain (ConnectTime[_YY] == 0 sentinel):
 * restores UDPRAW/APP/DIF ports, re-arms NTP if it was retrying, and
 * saves the connect stamp.
 *
 * @param taskId Scheduler task id (unused, required by the task signature).
 * @returns void — reacts to WiFi drop/regain as a side effect.
 */
void Check(SCHED::TaskId taskId) {                                   // periodic WiFi health check, detects drop/regain
    (void)taskId;                                                      // unused parameter, silence the warning
    DLOGV_NET("tick, WifiSt=[%d] connected=[%d]", (int)NET_WifiSt, (int)IsConnected()); // verbose log of this tick's state
    if (UDPRAW::State.Status) return;                                  // skip entirely while ambilight is streaming

    if (!IsConnected()) {                                              // WiFi is currently down
        if (NET_WifiSt != netWifiRetrying) {                           // not already retrying - a fresh drop
            DLOG_NET("WiFi drop detected - issuing Connect() and scheduling Reconnect in [%d] s", NET_RETRY_DELAY); // log the drop
            NET_WifiSt = netWifiRetrying;                              // mark WiFi state as retrying
            Connect();                                                  // issue an immediate reconnect attempt
            setConnectTime(true);                                      // clear the connect stamp (sentinel for "not yet regained")

            SCHED::AddTask("NET_Check", "Reconnect", Reconnect, SCHED::Unit::S, NET_RETRY_DELAY, NET_RETRY_DELAY, false); // schedule a one-shot unlocked retry
        }
    } else {                                                            // WiFi is currently up
        if (NET::Wifi.ConnectTime[_YY] == 0) {                         // sentinel: connect stamp not yet saved - a fresh regain
            DLOG_NET("WiFi regained - restoring UDP ports%s", (RTC_Status == rtcRETRY) ? " and re-arming NTP" : ""); // log the regain
            NET_WifiSt = netWifiOK;                                    // mark WiFi state as OK
            UDPRAW::UdpSet();                                           // restore the ambilight UDP port
            APP::UdpSet();                                              // restore the app UDP port
            DIF::UdpSet();                                              // restore the diffuser UDP port

            if (RTC_Status == rtcRETRY) {                               // NTP was waiting on WiFi to come back
                RTC_Begin();                                            // re-arm the NTP sync
            }

            setConnectTime(false);                                     // save the fresh connect stamp
        }
    }
}

/**
 * Disconnects then re-issues WiFi.begin(). Non-blocking.
 *
 * @returns void — restarts the WiFi connection attempt as a side effect.
 */
void Connect() {                                                      // disconnects and re-issues WiFi.begin(), non-blocking
    WiFi.disconnect();                                                 // drop any existing association first
    char ssidBuf[64], passBuf[64];                                     // decoded PROGMEM credential buffers
    strcpy_P(ssidBuf, WIFI_SSID);                                      // copy the SSID out of PROGMEM
    strcpy_P(passBuf, WIFI_PASS);                                      // copy the password out of PROGMEM
    DLOG_NET("WiFi.begin(\"%s\")", ssidBuf);                          // log the connect attempt (SSID only, never the password)
    WiFi.begin(ssidBuf, passBuf);                                      // start the WiFi handshake
}

/**
 * Shared WiFi status cache, refreshed at most once per NET_CHECK_INTERVAL
 * ms - avoids APP::Loop()/DIF::Loop()/UDPRAW::Loop() each polling
 * IsConnected() independently (up to 3 calls/cycle instead of 1).
 *
 * @returns Cached WiFi connectivity state.
 */
bool Connected_Cached() {                                            // throttled, shared WiFi connectivity check
    if (TimeNow - NET_LastCheck >= NET_CHECK_INTERVAL) {               // cache expired - due for a refresh
        NET_Connected = IsConnected();                                 // refresh the cached value
        NET_LastCheck = TimeNow;                                       // record the refresh timestamp
    }
    return NET_Connected;                                              // the cached (possibly just-refreshed) value
}

/**
 * Polls WiFi.localIP() until a valid (non-zero) address is assigned - the
 * DHCP lease may take a second or two after WL_CONNECTED. Polls every
 * 500ms for up to NET_IP_TIMEOUT seconds.
 *
 * @returns Assigned IPAddress, or (0,0,0,0) on timeout.
 */
IPAddress getIP() {                                                  // polls for a valid DHCP-assigned IP, with timeout
    uint8_t ticks = (uint8_t)(NET_IP_TIMEOUT * 2);                     // 500ms ticks within the IP timeout
    IPAddress ip  = WiFi.localIP();                                    // current (possibly still zero) IP

    while (ip == IPAddress(0, 0, 0, 0) && ticks > 0) {                 // block until a real IP appears or timeout
        WaitWithYield(500);                                            // wait one tick, yielding
        ticks--;                                                        // consume one tick
        ip = WiFi.localIP();                                            // re-check the IP
    }

    return ip;                                                          // the resolved IP, or still-zero on timeout
}

/**
 * WiFi connectivity test - use in all modules.
 *
 * @returns true if WiFi.status() == WL_CONNECTED.
 */
bool IsConnected() { return WiFi.status() == WL_CONNECTED; }        // raw WiFi connectivity test, used throughout

/**
 * Fixed per-deployment id (MQTT_DEVICE_ID_VALUE, WiFiCredentials.h), cached
 * after the first call. Used to build this board's MQTT topic path (see
 * Globals.h) - see Net.h's DeviceId() comment for why this isn't derived
 * from the WiFi MAC.
 *
 * @returns The cached fixed per-deployment device id string.
 */
const char* DeviceId() {                                            // returns the cached fixed per-deployment MQTT device id
    static char id[MQTT_DEVICE_ID_MAX];                                // cached id buffer, persists across calls
    static bool have = false;                                          // true once the buffer has been populated
    if (!have) {                                                        // first call this boot
        strcpy_P(id, MQTT_DEVICE_ID);                                  // copy the id out of PROGMEM
        have = true;                                                    // mark as populated
    }
    return id;                                                          // the cached id string
}

/**
 * One-shot retry task: self-kills immediately, then blocks up to
 * NET_CONNECT_TIMEOUT s (or just 1 tick if UDPRAW is streaming, so an
 * active ambilight stream isn't starved - WaitWithYield() never services
 * UDPRAW::Loop()) for reconnect. On success, restores every UDP port and
 * re-syncs NTP; on failure, re-arms itself after NET_RETRY_DELAY s.
 *
 * @param taskId This task's own scheduler id, killed immediately (one-shot).
 * @returns void — attempts a blocking reconnect and restores state on success as a side effect.
 */
void Reconnect(SCHED::TaskId taskId) {                               // one-shot blocking WiFi reconnect retry
    SCHED::KillId(taskId);                                             // self-kill immediately - this task never repeats itself

    Connect();                                                         // issue the reconnect attempt

    uint8_t ticks = (uint8_t)(NET_CONNECT_TIMEOUT * 2);                 // 500ms ticks within the connect timeout
    if (UDPRAW::State.Status) ticks = 1;                                // don't starve an active ambilight stream - just 1 tick
    while (!IsConnected() && ticks > 0) {                               // block until connected or timeout
        WaitWithYield(500);                                             // wait one tick, yielding
        ticks--;                                                         // consume one tick
    }

    if (IsConnected()) {                                                // reconnect succeeded
        DLOG_NET("reconnected after retry");                            // log the success
        NET_WifiSt = netWifiOK;                                         // mark WiFi state as OK
        getIP();                                                         // wait for a fresh DHCP-assigned IP

        RTC_Begin();                                                    // re-sync NTP
        setConnectTime(false);                                          // save the fresh connect stamp
        UDPRAW::UdpSet();                                                // restore the ambilight UDP port
        APP::UdpSet();                                                  // restore the app UDP port
        DIF::UdpSet();                                                  // restore the diffuser UDP port
    } else {                                                             // reconnect failed within the timeout
        DLOG_NET("retry timed out - re-arming in [%d] s", NET_RETRY_DELAY); // log the failure
        SCHED::AddTask("Reconnect", "Reconnect", Reconnect, SCHED::Unit::S, NET_RETRY_DELAY, NET_RETRY_DELAY, false); // re-arm itself
    }
}

/**
 * Performs a blocking NTP sync (NET_CONNECT_TIMEOUT s ceiling, or 1 tick
 * while UDPRAW is streaming) and arms the parse/resync tasks. Guarded
 * against re-entrancy and skipped entirely if the time is already set
 * (NTPClient throttles updates at 60s anyway). On success: applies the
 * timezone offset, parses immediately, registers a 1s RTC_Parse ticker
 * and a 6h RTC_Resync, both locked. On failure: schedules RTC_RetryTask
 * after NET_RTC_RETRY s.
 *
 * @returns void — performs the NTP sync and arms follow-up tasks as a side effect.
 */
void RTC_Begin() {                                                    // performs a blocking NTP sync and arms follow-up tasks
    static bool syncing = false;                                       // re-entrancy guard, persists across calls
    if (syncing) return;                                                // already syncing - don't re-enter

    if (NET::Date.time[_YY] > 0 && RTC_Status == rtcOK) {              // already synced and healthy
        return;                                                         // nothing to do
    }

    if (!IsConnected()) {                                               // can't sync without WiFi
        RTC_Status = rtcRETRY;                                          // mark as waiting to retry
        SCHED::AddTask("NET_RTC_Begin", "RTC_RetryTask", RTC_RetryTask, SCHED::Unit::S, NET_RTC_RETRY, NET_RTC_RETRY, false); // schedule a retry
        return;                                                         // nothing more to do without WiFi
    }

    syncing = true;                                                     // enter the guarded section

    RTC_TimeClient.begin();                                             // start the NTP client

    bool ok      = false;                                               // whether the sync succeeded
    uint8_t ticks = (uint8_t)(NET_CONNECT_TIMEOUT * 2);                  // 500ms ticks within the connect timeout
    if (UDPRAW::State.Status) ticks = 1;                                // don't starve an active ambilight stream - just 1 tick

    while (ticks-- > 0) {                                                // poll for a valid NTP update
        if (RTC_TimeClient.update() &&
            RTC_TimeClient.getEpochTime() > 100000UL) {                // update succeeded and the epoch looks sane
            ok = true;                                                  // mark as successful
            break;                                                      // stop polling
        }
        WaitWithYield(500);                                             // wait one tick, yielding
    }

    if (!ok) {                                                          // sync failed within the timeout
        NET::Date.time[_HH] = NET::Date.time[_MI] = NET::Date.time[_SS] = 0; // clear the time fields
        NET::Date.time[_DD] = NET::Date.time[_MM] = NET::Date.time[_YY] = 0; // clear the date fields

        RTC_Status = rtcRETRY;                                          // mark as waiting to retry
        syncing    = false;                                             // exit the guarded section
        APP::termMsgLog(APP_LOG_WRN, APP_SRC_RTC, "NET", "RTC_Begin", "NTP sync FAILED - retrying in [%d] s", NET_RTC_RETRY); // log the failure
        SCHED::AddTask("NET_RTC_Begin", "RTC_RetryTask", RTC_RetryTask, SCHED::Unit::S, NET_RTC_RETRY, NET_RTC_RETRY, false); // schedule a retry
        return;                                                         // nothing more to do
    }

    RTC_Status = rtcOK;                                                 // mark as synced and healthy
    RTC_TimeClient.setTimeOffset(NET_TIMEZONE * 3600L);                 // apply the configured timezone offset
    RTC_Parse(SCHED::TASK_ID_NONE);                                     // parse the epoch into NET::Date.time[] immediately

    if (NET::Date.time[_YY] > 0) {                                      // the parse produced a sane year
        SCHED::KillAllUnlocked();                                       // clear any stale unlocked tasks before re-arming
        SCHED::AddTask("NET_RTC_Begin", "RTC_Parse", RTC_Parse, SCHED::Unit::S, 1UL, 0, true); // register the 1s locked parse ticker
        SCHED::AddTask("NET_RTC_Begin", "RTC_Resync", RTC_Resync, SCHED::Unit::S, NET_RTC_RESYNC, NET_RTC_RESYNC, true); // register the periodic locked resync

        setConnectTime(false);                                          // save the fresh connect stamp
        APP::termMsgLog(APP_LOG_INF, APP_SRC_RTC, "NET", "RTC_Begin", "NTP synced, date [%02d/%02d/%d] time [%02d:%02d:%02d]",
            NET::Date.time[_DD], NET::Date.time[_MM], NET::Date.time[_YY],
            NET::Date.time[_HH], NET::Date.time[_MI], NET::Date.time[_SS]); // log the successful sync
    }

    syncing = false;                                                    // exit the guarded section
}

/**
 * True UTC epoch, local offset removed. Kept for the fault-detection NTP
 * check.
 *
 * @returns Seconds since the Unix epoch in UTC, or 0 when never synced.
 */
uint32_t RTC_EpochUTC() {                                             // returns the true UTC epoch, local offset removed
    const uint32_t local = RTC_TimeClient.getEpochTime();               // locally-offset epoch from the NTP client
    if (local < (uint32_t)RTC_EPOCH_SANE) return 0;                     // not yet synced (sanity floor not met)
    return local - (uint32_t)(NET_TIMEZONE * 3600L);                    // remove the timezone offset to get true UTC
}

/**
 * 1-second repeating task: unpacks the NTP epoch into NET::Date.time[].
 *
 * @param taskId Scheduler task id (unused, required by the task signature).
 * @returns void — updates NET::Date.time[] as a side effect.
 */
void RTC_Parse(SCHED::TaskId taskId) {                                // unpacks the current NTP epoch into NET::Date.time[]
    (void)taskId;                                                       // unused parameter, silence the warning
    const time_t raw = RTC_TimeClient.getEpochTime();                   // current locally-offset epoch

    NET::Date.time[_HH] = hour(raw);                                    // extract the hour
    NET::Date.time[_MI] = minute(raw);                                  // extract the minute
    NET::Date.time[_SS] = second(raw);                                  // extract the second
    NET::Date.time[_DD] = day(raw);                                     // extract the day of month
    NET::Date.time[_MM] = month(raw);                                   // extract the month
    NET::Date.time[_YY] = (uint8_t)(year(raw) - 2000);                  // extract the year, stored as an offset from 2000
}

/**
 * 6-hour repeating task: forces an NTP re-sync to prevent drift, then
 * refreshes the WiFi connect timestamp.
 *
 * @param taskId Scheduler task id (unused, required by the task signature).
 * @returns void — forces an NTP resync and refreshes the connect stamp as a side effect.
 */
void RTC_Resync(SCHED::TaskId taskId) {                               // forces a periodic NTP resync to prevent clock drift
    (void)taskId;                                                       // unused parameter, silence the warning
    if (!IsConnected()) return;                                        // can't resync without WiFi

    DLOGV_NET("forcing periodic NTP resync (anti-drift)");             // verbose log of the forced resync
    RTC_TimeClient.forceUpdate();                                       // force an immediate NTP update
    setConnectTime(false);                                              // refresh the connect stamp
}

/**
 * One-shot retry task that re-attempts NTP sync.
 *
 * @param taskId This task's own scheduler id, killed immediately (one-shot).
 * @returns void — self-kills and retries RTC_Begin() as a side effect.
 */
void RTC_RetryTask(SCHED::TaskId taskId) {                            // one-shot NTP retry, re-attempts RTC_Begin()
    SCHED::KillId(taskId);                                              // self-kill immediately - this task never repeats itself
    DLOG_NET("NTP retry firing");                                       // log the retry attempt
    RTC_Status = rtcOK;                                                 // optimistically clear the retry status before re-attempting
    RTC_Begin();                                                        // re-attempt the sync
}

/**
 * Saves or clears the WiFi connect timestamp in NET::Wifi.ConnectTime[].
 *
 * @param reset true zeroes every field; false copies NET::Date.time[] only
 *              if the RTC is synced (NET::Date.time[_YY] > 0), otherwise
 *              also zeroes - ConnectTime[_YY] == 0 is the sentinel Check()
 *              uses to detect a fresh reconnect requiring port re-init.
 * @returns void — updates NET::Wifi.ConnectTime[] as a side effect.
 */
void setConnectTime(bool reset) {                                    // saves or clears the WiFi connect timestamp
    const bool synced = (NET::Date.time[_YY] > 0);                     // whether the RTC currently holds a synced time
    const bool set    = (!reset && synced);                            // whether to actually copy the current time

    DLOGV_NET("reset=[%d] synced=[%d] -> ConnectTime[_YY]=[%d] (0 = Check() will treat as fresh reconnect)", (int)reset, (int)synced, set ? NET::Date.time[_YY] : 0); // verbose log of the decision

    NET::Wifi.ConnectTime[_HH] = set ? NET::Date.time[_HH] : 0;        // save or clear the hour
    NET::Wifi.ConnectTime[_MI] = set ? NET::Date.time[_MI] : 0;        // save or clear the minute
    NET::Wifi.ConnectTime[_SS] = set ? NET::Date.time[_SS] : 0;        // save or clear the second
    NET::Wifi.ConnectTime[_DD] = set ? NET::Date.time[_DD] : 0;        // save or clear the day
    NET::Wifi.ConnectTime[_MM] = set ? NET::Date.time[_MM] : 0;        // save or clear the month
    NET::Wifi.ConnectTime[_YY] = set ? NET::Date.time[_YY] : 0;        // save or clear the year (the Check() sentinel field)
}

} // namespace NET
