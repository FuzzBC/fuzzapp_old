# Project Checklist: FuZz RMK Codebase Inventory

* **Project Name:** FuZz Home Automation Suite (`_rmk_` branch)
* **Author:** FuzzBC
* **Date Created:** 2026-08-23
* **Last Updated:** 2026-08-27
* **Overall Comment-Work Progress:** 100% (~1,370/~1,370 functions commented — Projects A, B, C, D, E & F all finished)

This file is a full function-level inventory of the RMK codebase, tracking
the 3-tier documentation pass (file headers, Doxygen/Javadoc/JSDoc/docstring
function headers, and line-by-line trailing comments) across every
sub-project. All six sub-projects are now finished — see the summary below.

---

## Sub-Projects

- [x] **Project A — Android App** (`app/src/main/java/com/fuzz/colors/`) — 34 files, ~450 functions. **Finished** — all 34 files fully commented.
- [x] **Project B — SmartTV_R4 Firmware** (`_rmk_ArduinoSide/_rmk_SmartTV_R4/src/`) — 38 files, ~230 functions. **Finished** — all files fully commented.
- [x] **Project C — Shared Protocol** (`_rmk_ArduinoSide/_rmk_Shared/`) — 6 files, ~150 functions/declarations. **Finished** — all files fully commented (protocol_opcodes.h/.cpp are generated files, hand-commented post-generation).
- [x] **Project D — LEDsTools_HTA** (`_rmk_ArduinoSide/_rmk_LEDsTools_HTA/`) — 13 files, ~370 functions. **Finished** — all files fully commented (protocol_opcodes.js is a generated file, hand-commented post-generation).
- [x] **Project E — Compiler / Flash Console** (`_rmk_ArduinoSide/_rmk_Compiler/`) — 3 files, ~90 functions. **Finished** — all files fully commented.
- [x] **Project F — Diffuser Firmware** (`_rmk_ArduinoSide/_rmk_Diffuser/`) — 18 files, ~70 functions. **Finished** — all files fully commented.

---

## Project A — Android App

### `app/src/main/java/com/fuzz/colors/CategoryInfo.java`
- [x] **File Status: Finished**
  - [x] `CategoryInfo(int, String)` / `CategoryInfo(int, String, String)` — constructors
    - [x] Full Javadoc headers with @param
    - [x] File header block added
    - [x] Line-by-line trailing comments added
  - [x] `id()` / `title()` / `icon()` — accessors
    - [x] Full Javadoc headers with @returns
    - [x] Line-by-line trailing comments added

### `app/src/main/java/com/fuzz/colors/ChipSpan.java`
- [x] **File Status: Finished**
  - [x] `ChipSpan(String, int, int, float)` — constructor storing label/colors/density
  - [x] `getSize(Paint, CharSequence, int, int, FontMetricsInt)` — measures pill width, fills line metrics
  - [x] `draw(Canvas, CharSequence, int, int, float, int, int, int, Paint)` — draws pill background and label text
    - [x] Full Javadoc headers with @param/@returns
    - [x] File header block added
    - [x] Line-by-line trailing comments added

### `app/src/main/java/com/fuzz/colors/ConsoleAdapter.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `ConsoleAdapter()` / `ConsoleAdapter(int)` — constructors
  - [x] `appendLog(int, int, String, String)` — appends framed log line, notifies RecyclerView
  - [x] `appendLine(String)` — appends raw telnet line, no filter/notify
  - [x] `clear()` — wipes all console lines
  - [x] `getItemCount()` / `onCreateViewHolder(ViewGroup, int)` / `onBindViewHolder(VH, int)` — RecyclerView.Adapter overrides
  - [x] `VH(View)` — ViewHolder constructor binding child views
  - [x] `_clampLevel(int)` — guards palette lookup index against malformed level
  - [x] `_build(int, int, String, String)` — splits raw line into time/tag/message columns
  - [x] `_pad(String, int)` — truncates or right-pads string to exact width
  - [x] `_plain(String)` — strips {#X} markup, returns plain text only
  - [x] `_appendSpanned(SpannableStringBuilder, String, int)` — appends text with color spans and chip spans
  - [x] `_overlaps(List<int[]>, int, int)` — checks if range touches any claimed chip range
  - [x] `_chipPalette(int, String)` — resolves chip palette for a promoted {#X} run
  - [x] `_nextOpen(String, int)` — finds index of next '[' or '{'
  - [x] `_chipColors(String)` — classifies chip value, returns bg/fg palette
  - [x] `_isNumeric(String)` — checks if string is a plain number
  - [x] `_parseRgb(String)` — parses "r,g,b" triplet into int array
  - [x] `_stripColorTags(String, List<int[]>)` — strips {#X}/{##} markup, collects color spans

### `app/src/main/java/com/fuzz/colors/HeartbeatPatternView.java`
- [x] **File Status: Finished**
  - [x] `HeartbeatPatternView(Context)` / `(Context, AttributeSet)` / `(Context, AttributeSet, int)` — constructors
  - [x] `init()` — initializes paints and default segment colors
  - [x] `createSegmentPaths()` — builds the 18 segment Path objects (SVG-matched)
  - [x] `onDraw(Canvas)` — draws select-stroke outline then all segments
  - [x] `setSegmentColor(int, int)` — sets color of one segment, invalidates
  - [x] `setStaticColor(int)` — sets all 18 segments to one color
  - [x] `setDualColor(int, int)` — splits segments 9/9 left/right colors
  - [x] `setSelected(boolean)` — toggles selection outline visibility
  - [x] `setSelectStroke(int, float)` — updates pulse outline color/width per frame
    - [x] Full Javadoc headers with @param/@returns on every method
    - [x] File header block added
    - [x] Line-by-line trailing comments added

### `app/src/main/java/com/fuzz/colors/ThemeManager.java`
- [x] **File Status: Finished**
  - [x] `ThemeManager()` — private no-op constructor (static-only class)
  - [x] `getCurrentTheme(Context)` / `setCurrentTheme(Context, Theme)` — theme load/persist
  - [x] `getColor(Context, int)` — drop-in getColor() replacement honoring active theme
  - [x] `rotate(Context, int, float)` — resolves resource color, replaces hue only
  - [x] `tintFrameStroke(Context, View, int)` — retints a view's GradientDrawable stroke
  - [x] `_findGradient(Drawable)` — recursively unwraps InsetDrawable to find GradientDrawable
  - [x] `Theme(float, String)` / `Theme(float, float, String)` — enum constructors
  - [x] `label()` / `isPalette()` / `accent(Context)` — Theme enum accessors
    - [x] Full Javadoc headers with @param/@returns on every method
    - [x] File header block added
    - [x] Line-by-line trailing comments added

### `app/src/main/java/com/fuzz/colors/ButtonGuidePopup.java`
- [x] **File Status: Finished**
  - [x] `Row(String, String, String)` / `Section(String, Row...)` — inner data constructors
  - [x] `ButtonGuidePopup(Context)` — constructor
  - [x] `show(View)` — builds and shows the reference card popup
  - [x] `_wrapScroll(LinearLayout, float)` — wraps section list in height-capped ScrollView
  - [x] `_buildRow(Row, float, int, int, int)` — builds one tap/hold description block
  - [x] `_dimBehind(PopupWindow)` — dims the window behind the card
  - [x] `_animateIn(View)` — scale+fade entrance animation
    - [x] Full Javadoc headers with @param/@returns on every method
    - [x] File header block added
    - [x] Line-by-line trailing comments added

### `app/src/main/java/com/fuzz/colors/RgbChannelPopup.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `RgbChannelPopup(Context)` — constructor
  - [x] `show(View, int, int[], OnLiveChange)` / `dismiss()` — popup lifecycle
  - [x] `SliderView(Context, int, int[], OnLiveChange)` — inner slider view constructor
  - [x] `onSizeChanged(int, int, int, int)` — lays out card geometry from view size
  - [x] `_lighten(int, float)` — lightens a color by an HSV amount
  - [x] `onDraw(Canvas)` / `_drawShadow(Canvas)` — draws card, badge, value, track, thumb, shadow
  - [x] `thumbX()` — computes thumb's x position from value
  - [x] `onTouchEvent(MotionEvent)` / `performClick()` — handles tap-to-jump and drag
  - [x] `_setValueFromX(float)` — updates value/preview from touch x
  - [x] `clamp(int)` — clamps int to 0-255
  - [x] `_animateThumbScale(float)` — animates thumb press bounce
  - [x] `_startBreathing()` / `onDetachedFromWindow()` — ambient glow animation start/cleanup

### `app/src/main/java/com/fuzz/colors/ThemePopup.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `ThemePopup(Context)` — constructor
  - [x] `show(View, OnThemePicked)` — builds and shows the sunburst wheel popup
  - [x] `_buildCentre(float, float)` / `_updateCentre(Theme)` — build/morph live centre preview disc
  - [x] `_buildRay(Theme, int, int, float, float, float, float)` — builds one positioned/rotated ray view
  - [x] `_pickTheme(View, Theme, OnThemePicked)` — applies a newly picked theme, fires callback
  - [x] `_findNearestRay(ViewGroup, float, float)` — finds ray nearest a touch point
  - [x] `_setRaySelected(View, boolean)` — toggles a ray's selected ring/scale
  - [x] `_pulseCentre()` — scale-bounce feedback on centre disc
  - [x] `_animatePopupBg(Theme, Theme)` — cross-fades panel background between themes
  - [x] `_dimBehind(PopupWindow)` / `dismiss()` — popup lifecycle

### `app/src/main/java/com/fuzz/colors/TestModePopup.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `TestModePopup(Context)` — constructor
  - [x] `show(View, String, String[], int[], int, OnOptionPicked)` — shows single-list option popup
  - [x] `Tab(String, String[], int[])` — inner tab data constructor
  - [x] `showTabs(View, Tab[], int, OnTabOptionPicked)` — shows tabbed option popup with pinned CANCEL
  - [x] `_buildOption(String, boolean, int, int, boolean, int, Runnable)` — builds one tappable option row
  - [x] `_buildDivider(float)` — hairline divider before destructive section
  - [x] `_idealInk(int)` / `_blend(int, int, float)` — luminance-based ink pick, ARGB blend
  - [x] `_dimBehind(PopupWindow)` / `_animateIn(View)` — popup chrome

### `app/src/main/java/com/fuzz/colors/BackgroundPopup.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `BackgroundPopup(MainActivity)` — constructor
  - [x] `show(View, String)` — builds and shows GIF selector list popup
  - [x] `_buildRow(DocumentFile, String, boolean, float, int, int, int, int)` — builds one thumbnail/name list row
  - [x] `_loadThumb(ImageView, DocumentFile, int)` / `_decodeThumb(DocumentFile, int)` — thumbnail load/decode
  - [x] `_buildAction(String, float, int, int, Runnable)` — builds outlined footer action row
  - [x] `_buildDivider(float)` / `_idealInk(int)` / `_blend(int, int, float)` — layout/color helpers
  - [x] `_dimBehind(PopupWindow)` / `_animateIn(View)` — popup chrome

### `app/src/main/java/com/fuzz/colors/DualColorPillDrawable.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `DualColorPillDrawable(int, int)` — constructor with two fill colors
  - [x] `setStroke(float, int)` / `setColors(int, int)` — border/fill setters
  - [x] `onBoundsChange(Rect)` / `draw(Canvas)` — bounds capture, split-half pill draw
  - [x] `setAlpha(int)` / `setColorFilter(ColorFilter)` / `getOpacity()` — Drawable overrides

### `app/src/main/java/com/fuzz/colors/DualColorDrawable.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `DualColorDrawable(float)` — constructor with split angle
  - [x] `setStroke(float, int)` / `setColors(int, int)` / `setVennMode(boolean)` — appearance setters
  - [x] `onBoundsChange(Rect)` / `_rebuildShader()` — bounds update, hard-edge gradient rebuild
  - [x] `draw(Canvas)` — draws oval split or overlapping venn circles
  - [x] `setAlpha(int)` / `setColorFilter(ColorFilter)` / `getOpacity()` — Drawable overrides

### `app/src/main/java/com/fuzz/colors/RunningStrokeDrawable.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `RunningStrokeDrawable(int, int, float, float, float)` — constructor with fill/stroke/dash params
  - [x] `getCycleLengthPx()` — returns one dash+gap cycle length
  - [x] `setColors(int, int)` / `setDashPhase(float)` — retint, advance dash phase
  - [x] `onBoundsChange(Rect)` / `draw(Canvas)` — bounds inset, filled+dashed-border draw
  - [x] `setAlpha(int)` / `setColorFilter(ColorFilter)` / `getOpacity()` — Drawable overrides

### `app/src/main/java/com/fuzz/colors/ColorWheelPopup.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `ColorWheelPopup(Context)` — constructor
  - [x] `show(View, int, int, OnLiveChange, OnClosed)` / `dismiss()` — popup lifecycle
  - [x] `WheelView(Context, int, int, OnLiveChange, Runnable)` — inner wheel view constructor
  - [x] `getColor1()` / `getColor2()` / `isCommitted()` — accessors
  - [x] `onSizeChanged(int, int, int, int)` — computes ring geometry, builds sweep gradient
  - [x] `onDraw(Canvas)` / `drawMarker(Canvas, float)` — draws ring/hole/split centre/markers
  - [x] `markerPos(float)` — computes marker screen position from angle
  - [x] `onTouchEvent(MotionEvent)` — handles marker drag and SPIN/SET taps
  - [x] `distToMarker(float, float, float)` / `norm(float)` — geometry helpers
  - [x] `spin()` — animates a random spin of both hue markers
  - [x] `notifyLive()` — fires the live-change callback with current colors

### `app/src/main/java/com/fuzz/colors/DiffuserUsagePopup.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `DiffuserUsagePopup(Context)` — constructor
  - [x] `show(View, int, int, int, int, int, boolean, int, boolean)` — builds and shows refill/parfum dialog
  - [x] `ContextCompat_getColor(int)` — thin color resolution wrapper
  - [x] `_startRefillHold(View, TextView)` / `_cancelRefillHold(View, TextView)` — hold-to-confirm fill animation
  - [x] `_buildStepButton(String, int, int, int, float, Runnable)` — builds small +/- minutes stepper
  - [x] `_setParfumMinutes(int, int[], TextView, SeekBar)` — clamps/commits new minutes value
  - [x] `_refreshParfumModeChips(TextView[], int, int, int, int, int, float)` — repaints mode chip selection
  - [x] `_loadLastParfumSettings()` / `_saveLastParfumSettings(int, int)` — persist last-sent minutes/mode
  - [x] `_fmtDuration(int)` — formats minutes as "Xh Ym" string
  - [x] `_statRow(String, String, int, float)` / `_statRow(String, String, int, int, float)` — builds label/value stat rows
  - [x] `_buildDivider(float, int)` / `_dimBehind(PopupWindow)` / `_animateIn(View)` — layout/popup chrome
  - [x] `_blend(int, int, float)` — linear ARGB blend of two colors

### `app/src/main/java/com/fuzz/colors/UpdateChecker.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `check(Context, Callback)` — queries GitHub releases API for newer version
  - [x] `getLocalVersionCode(Context)` — reads installed app's versionCode
  - [x] `findApkUrl(JSONArray)` — finds the .apk asset download URL
  - [x] `parseVersionCode(String)` — extracts numeric versionCode from a release tag
  - [x] `readAll(InputStream)` — reads an input stream fully to string
  - [x] `postAvailable(Callback, String, int, String, String)` / `postUpToDate(Callback)` / `postError(Callback, String)` — post results to main thread

### `app/src/main/java/com/fuzz/colors/UpdateInstaller.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `UpdateInstaller(Context)` — constructor
  - [x] `download(String, String, ProgressListener)` — enqueues APK download via DownloadManager
  - [x] `cancel()` — aborts the in-flight download
  - [x] `poll()` — polls DownloadManager for progress/status
  - [x] `registerReceiver()` / `unregister()` — download-complete broadcast receiver lifecycle
  - [x] `promptInstall()` — launches system installer intent for downloaded APK

### `app/src/main/java/com/fuzz/colors/TelnetConsole.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `TelnetConsole(MainActivity, RecyclerView, TextView, RecyclerView, TextView)` — constructor, wires both panes
  - [x] `isEnabled()` / `isSmartTvEnabled()` / `setEnabled(boolean)` / `setSmartTvEnabled(boolean)` — pane on/off state
  - [x] `clear()` / `clearSmartTv()` — wipe terminal panes
  - [x] `PingReplyInputStream(InputStream, OutputStream)` — inner stream constructor
  - [x] `replyPong()` — writes pong byte back on ping
  - [x] `read()` / `read(byte[], int, int)` — single-byte/bulk read stripping ping bytes
  - [x] `Session(String, String, RecyclerView, TextView)` — inner per-target session constructor
  - [x] `setEnabled(boolean)` — session-level on/off toggle
  - [x] `startPane()` / `stopPane()` — spawn/stop connect-read-retry loop thread
  - [x] `closeAsync(Socket)` — off-thread QUIT-then-close of socket
  - [x] `appendLine(String)` — UI-thread append plus autoscroll
  - [x] `postStatus(int, String, int)` / `setStatus(String, int)` — status chip update (worker/UI thread)
  - [x] `sanitize(String)` — strips control bytes from a raw line


### `app/src/main/java/com/fuzz/colors/FuzzWidgetProvider.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `onUpdate(Context, AppWidgetManager, int[])` / `onEnabled(Context)` / `onDisabled(Context)` / `onReceive(Context, Intent)` — AppWidgetProvider lifecycle
  - [x] `updateAllWidgets(Context)` — pushes cached data to every placed instance
  - [x] `_safeUpdate(Context, AppWidgetManager, int, boolean)` — guarded widget update with error fallback
  - [x] `buildViews(Context, boolean)` — builds RemoteViews from cached telemetry
  - [x] `_formatTime(long)` — formats a timestamp as HH:mm

### `app/src/main/java/com/fuzz/colors/FuzzWidgetStackProvider.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `onUpdate(Context, AppWidgetManager, int[])` / `onEnabled(Context)` / `onDisabled(Context)` / `onReceive(Context, Intent)` — AppWidgetProvider lifecycle
  - [x] `updateAllWidgets(Context)` — pushes cached data to every placed instance
  - [x] `_safeUpdate(Context, AppWidgetManager, int, boolean)` — guarded widget update with error fallback
  - [x] `buildViews(Context, boolean)` — builds stacked-layout RemoteViews
  - [x] `_formatTime(long)` — formats a timestamp as HH:mm

### `app/src/main/java/com/fuzz/colors/MqttTransport.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `MqttTransport(MainActivity, DataReceive)` — constructor
  - [x] `_prefs()` — returns credential SharedPreferences
  - [x] `hasCredentials()` / `getUser()` / `getPass()` / `getDeviceId()` — credential accessors
  - [x] `setDeviceId(String)` — overrides device id, reconnects if live
  - [x] `setCredentials(String, String)` — caches a verified user/pass pair
  - [x] `isPromptDeclined()` / `setPromptDeclined(boolean)` — declined-prompt flag
  - [x] `connect()` — connects/subscribes using cached credentials
  - [x] `tryConnect(String, String, ConnectCallback)` — attempts a fresh session with candidate creds
  - [x] `publish(byte[])` — publishes one frame to the c2d topic
  - [x] `isConnected()` / `disconnect()` — live session state / teardown
  - [x] `_clientId()` — thin wrapper over sharedClientId()
  - [x] `isLiveSessionUp()` / `markLiveSessionUp()` / `markLiveSessionDown()` — shared session flag
  - [x] `sharedClientId(Context)` — builds stable MQTT client id from ANDROID_ID
  - [x] `connectComplete(boolean, String)` / `messageArrived(String, MqttMessage)` / `connectionLost(Throwable)` / `deliveryComplete(IMqttDeliveryToken)` — Paho MqttCallback overrides

### `app/src/main/java/com/fuzz/colors/StatusManager.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `StatusManager(MainActivity, LEDManager, SettingsManager, DataSend)` — constructor
  - [x] `setDependencies(LEDManager, SettingsManager)` — late-injects LED/SET references
  - [x] `init()` / `applyThemeColors()` — view binding, theme retint
  - [x] `applyStatus(int, int, int, int, int)` — parses/applies core status packet fields
  - [x] `applyClimate(int, int)` — applies animated temperature+humidity update
  - [x] `applyEnable(boolean)` — applies LED strip enable/disable state
  - [x] `applyLux(int)` — animates lux level display
  - [x] `_startAmbilightEffect()` / `_stopAmbilightEffect()` — rainbow comet animation start/stop
  - [x] `_startAmbientModeEffect()` / `_stopAmbientModeEffect()` — breathing pulse start/stop
  - [x] `applyParfumRemaining(int)` — stores parfum-mode remaining minutes
  - [x] `applyDiffuserUsage(int, int, int, int)` — updates diffuser refill badge state
  - [x] `applyDiffuserHistory(int, int[])` — stores full refill-cycle history
  - [x] `_glowDiffuserIcon()` / `_vibrateNoWater()` — NO_WATER feedback (visual/haptic)
  - [x] `_updateAmbientStatusText(STS_AmbientMode)` — writes AmbientMode badge label
  - [x] `_animateTempHum(TextView, int, int, String, int)` / `_animateLux(int, int)` — animated text transitions
  - [x] `getLuxRating(int)` — converts lux level to bar-glyph rating string
  - [x] `isAmbilightOn()` / `isTvOn()` / `isEnabled()` / `getEnableDisable()` — state accessors

### `app/src/main/java/com/fuzz/colors/WidgetStatusFetcher.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `Result(Integer, Integer, Integer, Boolean, String)` — inner result-data constructor
  - [x] `fetch(Context)` — tries local UDP then MQTT cloud for status
  - [x] `_fetchLocalUdp(StringBuilder)` — queries board directly over local UDP
  - [x] `_fetchMqttCloud(Context, StringBuilder)` — queries board over MQTT cloud with retry
  - [x] `_mqttAttempt(String, String, String, String, String, int, StringBuilder)` — one connect/publish/await MQTT attempt
  - [x] `_mqttReasonText(int)` — glosses a Paho MQTT reason code
  - [x] `_fromPayload(TelemWidgetStatusPayload, String)` — converts wire payload to Result

### `app/src/main/java/com/fuzz/colors/WidgetUpdateWorker.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `WidgetUpdateWorker(Context, WorkerParameters)` — constructor
  - [x] `_promoteToForeground()` — promotes worker to a foreground service
  - [x] `doWork()` — fetches status, caches it, refreshes both widget types

### `app/src/main/java/com/fuzz/colors/UpdatePopup.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `UpdatePopup(Context)` — constructor
  - [x] `showAvailable(View, String, String, Runnable)` — shows update-available prompt card
  - [x] `showProgress(View, String, Runnable)` — shows live download progress card
  - [x] `showChangelog(View, String)` — shows scrollable changelog card
  - [x] `_changelogLine(String, float, boolean, boolean)` — builds one changelog heading/bullet/plain line
  - [x] `dismiss()` / `_newCard(float, String, int)` / `_newBody(float)` — popup chrome builders
  - [x] `_outlineButton(float, String)` / `_filledButton(float, String, int)` — action button builders
  - [x] `_show(View, LinearLayout, float)` / `_dimBehind(PopupWindow)` / `_blockOutsideTouches(PopupWindow)` / `_animateIn(View)` — popup lifecycle
  - [x] `_titleColor()` / `_rowFill()` / `_blend(int, int, float)` — theme color helpers
  - [x] `_fmtBytes(long)` — formats byte count as B/KB/MB

### `app/src/main/java/com/fuzz/colors/StartupIssuesPopup.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `Issue(String, String, int)` — inner issue-data constructor
  - [x] `StartupIssuesPopup(Context)` — constructor
  - [x] `show(View, List<Issue>)` — builds and shows paged issue card
  - [x] `ContextCompat_getColor(int)` — thin color resolution wrapper
  - [x] `_navButton(float, String, int, int, int, boolean)` — builds BACK/NEXT/CLOSE nav button
  - [x] `_tintPrimaryButton(TextView, float)` — fills primary button with theme accent
  - [x] `_dimBehind(PopupWindow)` / `_blockOutsideTouches(PopupWindow)` / `_animateIn(View)` — popup lifecycle
  - [x] `_blend(int, int, float)` — linear ARGB blend

### `app/src/main/java/com/fuzz/colors/WidgetScheduling.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `ensurePeriodicRefresh(Context)` — idempotently enqueues periodic widget-refresh job
  - [x] `ensureIfAnyPlaced(Context)` / `cancelIfNothingPlaced(Context)` — conditional job arm/cancel
  - [x] `pushLiveUpdate(Context, Integer, Integer, Integer, Boolean, String)` — pushes live app telemetry into widget cache
  - [x] `triggerManualRefresh(Context)` — enqueues a one-off widget refresh fetch
  - [x] `applyDiffuserState(RemoteViews, int, int, Context, int, boolean)` — tints diffuser icon/text for widget state

### `app/src/main/java/com/fuzz/colors/SettingInfo.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `SettingInfo(int, int, int, int, int, int, String, String...)` — constructor for one setting definition
  - [x] `id()` / `category()` / `type()` / `defaultValue()` / `minValue()` / `maxValue()` / `description()` / `options()` / `currentValue()` — accessors
  - [x] `setCurrentValue(int)` — updates live value, clamped to valid range

### `app/src/main/java/com/fuzz/colors/SettingsManager.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `SettingsManager(MainActivity, DataSend, StatusManager)` — constructor
  - [x] `init()` — orchestrates full settings-panel setup
  - [x] `_bindViews()` / `_tintStaticChrome()` — view binding, static chrome retint
  - [x] `_populateCategories()` / `_buildCategorySections()` — define/inflate category sections
  - [x] `_tintCatStripe(View)` / `_tintCatStripe(View, int)` — category header stripe retint
  - [x] `_tintGlowDivider(View)` / `_tintGlowDivider(View, int)` — glow divider retint
  - [x] `_tintDrawable(View, int)` — retints a view's background drawable tint
  - [x] `_addSetting(SettingInfo)` / `_byId(int)` — register/lookup a setting
  - [x] `_populateSettings()` / `_buildSettingsRows()` — define/inflate all setting rows
  - [x] `_setupCategoryTabs()` / `_refreshCategoryTabColors()` / `_applyCategoryTabVisibility()` — category tab bar
  - [x] `_crossfadeSectionVisibility(View, boolean)` — fades a section between GONE/VISIBLE
  - [x] `_findContainer(String)` — resolves a view by resource id name
  - [x] `_tintRowChrome(RowViews)` / `_tintSwitchTrack(CompoundButton)` — row/switch theme retint
  - [x] `_buildBarRow(LayoutInflater, ViewGroup, int, SettingInfo)` — builds a numeric bar-slider row
  - [x] `_effectiveMax(SettingInfo)` / `_stepBarValue(int, int)` / `_commitBarValue(int, int)` — bar value logic
  - [x] `_formatBarValue(SettingInfo, int)` / `_updateBarValueLabel(int, int)` — bar label formatting
  - [x] `_pulseValueChip(View)` — scale-pulse feedback on a changed value chip
  - [x] `_buildSwitchRow(LayoutInflater, ViewGroup, int, SettingInfo)` — builds an ON/OFF switch row
  - [x] `_buildChipSelectableRow(LayoutInflater, ViewGroup, int, SettingInfo)` — builds inline chip-row for <=5 options
  - [x] `_showOptionsPopup(int)` — opens centred modal option list for a setting
  - [x] `_optPx(float)` / `_optAccent()` / `_optText()` / `_optPanel()` / `_optStroke()` / `_optLine()` / `_optTitle()` — options popup theming helpers
  - [x] `_optPanelBg(float)` / `_optRipple(Drawable)` / `_optLabel(String, boolean, float, int)` — options popup chrome builders
  - [x] `_optList()` / `_optAddDivider(LinearLayout)` / `_optScroll(View, int, float)` / `_optScrollToRow(ScrollView, View)` — options list layout
  - [x] `_optShowOverlay(View, int)` / `_optPick(int, int)` / `_optAddTitle(LinearLayout, String)` — options popup show/pick/title
  - [x] `_selectOption(int, int)` / `_updateSelectableDisplay(int)` — apply tapped option, refresh header
  - [x] `_buildSelectableRow(LayoutInflater, ViewGroup, int, SettingInfo)` — builds dropdown-style selectable row (>5 options)
  - [x] `_setupBackgroundButton()` / `_setupTestModeButton()` — footer button wiring
  - [x] `_showTestModePopup(View)` / `_sendTestModePick(int, String, Runnable)` / `_refreshTestModeChipColors()` — test-mode picker
  - [x] `_setupButtons()` — wires Info/Default/EnableDisable/Theme footer buttons
  - [x] `applyReceivedSetting(int, int)` — applies an Arduino-reported setting value to UI
  - [x] `getSettingInfo(int)` / `isValidId(int)` / `getSettingCount()` — settings lookup
  - [x] `getHBDualValue()` / `getMotionRandomColorValue()` / `getHBEffectValue()` / `getHBEffectSpeedValue()` / `getTvOnHBEffectValue()` — HB/Motion setting accessors
  - [x] `updateEnableDisableButton(boolean)` — updates Enable/Disable button label/color
  - [x] `applyTheme(Theme)` / `_repaintFullTheme()` — persist new theme, final repaint
  - [x] `_paintAccentBlend(int, int)` / `_blendCategoryTabAccent(int, int)` / `_blendTestModeChipAccent(int, int)` / `_blendSelectableAccent(int, RowViews, int, int)` — crossfade-preview accent painters

### `app/src/main/java/com/fuzz/colors/DataSend.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `_needsExtendedAckWindow(byte)` / `_ackTimeoutFor(byte)` — per-opcode ACK timeout resolution
  - [x] `DataSend(MainActivity)` — constructor
  - [x] `setSocket(DatagramSocket)` / `shutdown()` — socket injection, worker teardown
  - [x] `_send(byte, byte[])` / `_send(byte, byte[], AckCallback)` — sends a sequenced/ACKed command frame
  - [x] `_sendBare(byte, byte[])` — sends a fire-and-forget query/dump frame
  - [x] `_transmit(byte[])` — picks transport (UDP/MQTT) and fires the frame
  - [x] `_onTimeout(int)` — retransmits or gives up on a pending command
  - [x] `ackResolve(int, int)` — resolves a pending command from an incoming ACK
  - [x] `_reportResult(String, int)` / `_colorForResult(int)` — logs/tints a non-trivial ACK result
  - [x] `sendTestMode(int)` / `sendTestDiffuser(int)` / `sendTestLux(int)` — test-mode commands
  - [x] `sendParfum(int, int)` / `sendParfumOff()` — diffuser Parfum mode start/cancel
  - [x] `sendDebug(int)` — requests a diagnostic dump for one category
  - [x] `sendWelcome(String)` / `sendWelcomeUdpDirect()` / `_transmitUdpDirect(byte[])` — HELLO handshake variants
  - [x] `sendKeepAlive()` — answers the board's keep-alive ping
  - [x] `sendDiffuserStatus()` / `sendDiffuserHistory()` / `sendDiffuserManualRefill()` — diffuser queries/notifications
  - [x] `sendGetColor()` / `sendColor(int, int, int)` — LED color get/set
  - [x] `sendDualColor(int, int, int, int, int, int)` / `sendShakeDualColor(int, int, int, int, int, int)` — dual/shake color commands
  - [x] `sendBrightness(int)` / `sendSelectLed(boolean[], int)` — brightness and selection commands
  - [x] `sendSetting(int, List<SettingInfo>, int)` — sends one/all/default settings values
  - [x] `sendAmbientMode(boolean)` / `sendEnableDisable(StatusManager.STS_EnableDisable)` — mode toggles
  - [x] `sendTelnetEnable(boolean)` — remotely toggles SmartTV's telnet server
  - [x] `sendDebugFlags(int, boolean, boolean)` / `sendDebugFlagsQuery()` — debug-flag tier control
  - [x] `sendMqttCredentials(String, String, AckCallback)` — provisions/verifies MQTT credentials on controller

### `app/src/main/java/com/fuzz/colors/MainActivity.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `_onBackgroundFolderPicked(ActivityResult)` / `_openBackgroundFolderPicker()` — SAF folder-tree picker
  - [x] `onCreate(Bundle)` — activity entry point, constructs all subsystems
  - [x] `_CheckForUpdate()` / `_ShowUpdateDialog(...)` / `_ShowChangelog()` / `_StartUpdateDownload(...)` / `_humanBytes(long)` — update-check flow
  - [x] `_connectTransport(String)` / `_superviseTransport()` — local/cloud transport selection
  - [x] `_connectMqttOrPrompt()` / `_pushPendingMqttCredentialsIfDue()` / `_promptMqttCredentials(...)` / `_submitMqttCredentials(...)` — MQTT credential flow
  - [x] `onResume()` / `_NotifyStartupRelevantDataArrived()` / `_checkStartupIssues()` / `_ResyncDeviceState()` — resume/reconnect flow
  - [x] `onPause()` / `onDestroy()` — teardown subsystems, sensors, animators
  - [x] `onSensorChanged(SensorEvent)` / `onAccuracyChanged(Sensor, int)` — shake-to-random-color detection
  - [x] `_Init_Global()` — binds Main's own views and listeners
  - [x] `_SetLayout(ConstraintLayout)` / `_SlidePageTransition(...)` / `_NavIndexOf(...)` / `_RebuildNavPages()` — page navigation core
  - [x] `_TelnetSetEnabled(boolean)` / `_UpdateTelnetPaneVisibility()` — Diffuser telnet pane toggle
  - [x] `_MqttLogSetEnabled(boolean)` / `_MqttLogEnabled()` — MQTT wire-log toggle
  - [x] `_SmartTvTelnetSetEnabled(boolean)` — remote telnet server toggle
  - [x] `_ToggleTelnetWindow()` / `_ShowTelnetWindow(boolean)` / `_MakeTelnetWindowDraggable()` / `_MakeFabMovable()` — floating telnet window
  - [x] `_Init_PageButtons()` / `_updatePageButtonStates(int)` / `_startNavStrokeRun()` / `_NavigateToPage(int)` — footer nav buttons
  - [x] `_startDualColorButtonCycle()` / `_dualColorCycleStep(int, int)` / `_randomDualColorPair()` — DUAL COLOR button drift animation
  - [x] `_InitBackgroundImages()` / `_LoadBackgroundImages()` / `_SetBackgroundImage(DocumentFile)` — background GIF management
  - [x] `_Debug()` / `getCount()` / `getItem(int)` / `getItemId(int)` / `getView(int, View, ViewGroup)` — Debug grid dialog + adapter
  - [x] `_showDebugFlagsPopup()` / `_buildSegmentedControl(int)` / `_renderSegmentState(...)` / `applyDebugFlags(int, int)` — LOG FLAGS popup
  - [x] `_Console(boolean, String, String)` / `_ConsoleLog(...)` / `_ConsoleResetSeq()` / `_TermAppend(...)` / `_Console_Clear()` — console output
  - [x] `applyThemeColors()` — retints Main's own theme-aware chrome
  - [x] `_Toast(String)` / `_LoadingBar(boolean)` / `_LoadingBarResult(int)` / `_CancelTransportFallback()` / `_ClearBootLoading()` — feedback overlays
  - [x] `_ShakeButton(View, int)` / `_NeonFlickerON(TextView)` / `_NeonFlickerOFF(TextView)` / `_ScanlineON()` / `_ScanlineOFF()` — connect-label effects
  - [x] `_IsWifiConn()` / `updateWifiSignal(int, int)` — WiFi/signal icon state
  - [x] `_UDP_Available()` / `_MqttConnected()` / `_TransportAvailable()` / `_MqttPublish(byte[])` / `_refreshTransportStatus()` — transport status
  - [x] `_HexToRgb(String)` — converts a 6-char hex string to {r,g,b}

### `app/src/main/java/com/fuzz/colors/DataReceive.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `DataReceive(MainActivity, LEDManager, SettingsManager, StatusManager)` — constructor
  - [x] `setSender(DataSend)` / `init()` / `setup()` / `reconnect()` / `destroy()` — lifecycle
  - [x] `isUdpAvailable()` / `isSocketOpen()` / `markUdpProbe()` / `isMqttArduinoAlive()` / `getSocket()` — connectivity state
  - [x] `startReceiving()` / `stopReceiving()` / `isReceivingActively()` — receive-thread control
  - [x] `onCloudMessage(byte[], int)` — feeds a cloud-arrived frame into the same parser
  - [x] `_parseFrame(byte[], int)` — routes an incoming binary frame to its handler
  - [x] `_recvAck(int, byte[])` — resolves a pending command from an ACK frame
  - [x] `_recvTestMode(byte[])` / `SET_TestModeName(int)` — applies forced test mode
  - [x] `_recvClimate(byte[])` / `_recvEnable(byte[])` / `_recvLink(byte[])` — climate/enable/link telemetry
  - [x] `_recvKeepAlive()` — replies in kind to the board's keep-alive ping
  - [x] `_recvFaults(byte[])` / `_faultNames(int)` — applies fault bitmask, names raised/cleared bits
  - [x] `_recvSaved(byte[])` — logs an EEPROM save-completed result
  - [x] `_recvDeviceId(byte[])` — applies controller's MQTT device id
  - [x] `_recvLog(int, byte[])` — decodes and appends one Term-console log line
  - [x] `_recvColorSync(byte[])` — decodes and applies compressed LED color deltas
  - [x] `_recvDualColor(byte[])` / `_recvMaxBrightness(byte[])` — dual color / max-brightness telemetry
  - [x] `_recvSettingsFull(byte[])` / `_recvSettingsOne(byte[])` / `_applyOneSetting(int, int, StringBuilder)` — settings sync
  - [x] `_recvStatus(byte[])` — applies core TV/motion/ambilight/ambient/diffuser status
  - [x] `_recvParfum(byte[])` / `_recvDiffuserUsage(byte[])` / `_recvDiffuserStatus(byte[])` / `_recvDiffuserHistory(byte[])` — diffuser telemetry
  - [x] `_recvLux(byte[])` / `_recvDebugFlags(byte[])` — lux/debug-flag telemetry
  - [x] `_confirmLive()` / `_setStatus(Status)` — connection status label updates

### `app/src/main/java/com/fuzz/colors/LEDManager.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `getHbRightColor()` / `setHbColorFallback(int, int, int)` — HB real right-half accessor/fallback setter
  - [x] `LEDManager(MainActivity, DataSend, StatusManager, SettingsManager)` — constructor
  - [x] `init()` / `_bindViews()` / `_setupRgbInputs()` / `_currentPendingRgb()` — setup and RGB input wiring
  - [x] `_setupButtonListeners()` / `_setupLedButtons()` — Send/Deselect/Off/Select/SaveDual/Picker wiring
  - [x] `_setupBrightnessBar()` / `_stepBrightness(int)` / `_commitBrightness(int)` / `_updateBrightnessLabel(int)` — brightness control
  - [x] `_dualColorLoad()` / `_dualColorSave()` / `_dualColorCreate()` — dual-color list persistence/build
  - [x] `showDualColorPopup()` / `_withAlpha(int, float)` / `_dualColorDimBehind(PopupWindow)` / `_dualColorAnimateIn(View)` — dual-color popup
  - [x] `reloadRandDualColor()` / `_openRandColorWheel(Button, DualColorDrawable)` / `_smoothRerollRandDualColor(DualColorDrawable)` — random pair generation
  - [x] `addDualColor(int, int, int, int, int, int)` — appends a received pair to the saved list
  - [x] `_selectToggle(int)` / `_selectAll()` / `_deselectAll()` — LED selection
  - [x] `_startSelectStroke(int)` / `_stopSelectStroke(int)` / `stopAllAnimations()` — selection pulse animation
  - [x] `updateColor(int, int, int, int)` / `_setColorNow(int, int, int, int)` — animated/immediate color application
  - [x] `_isAmbientZoneLed(int)` / `_updateHBFromAmbientZones()` — ambient-zone HB mirroring
  - [x] `notifyTvOnChanged(boolean)` / `notifyAmbilightChanged(boolean)` / `notifyHBSettingChanged(int)` / `notifyMotionChanged(boolean)` / `notifyMotionRandomSettingChanged()` — HBFx event forwarding
  - [x] `onHBEffectSimulatorStopped()` — repaints HB static/dual view once simulator stops
  - [x] `updateColorBulk(int, int, int, int, int)` / `updateColors(int[], int[][])` — bulk/scattered LED painting
  - [x] `setBrightnessProgress(int)` / `setMaxBrightness(int)` — brightness bar sync
  - [x] `lockSaveDual()` / `unlockSaveDual()` — SaveDual button lock state
  - [x] `applyThemeColors()` — retints every LED-screen theme-aware accent
  - [x] `getRandDualColorHex()` / `_hexToRgb(String)` / `_getGradient(View)` — color/drawable helpers
  - [x] `updateHeartbeatPattern()` — repaints HB view from its real static/dual colors

### `app/src/main/java/com/fuzz/colors/HBEffectSimulator.java`
- [x] **File Status: Finished** — full Javadoc + file header + line-by-line comments added
  - [x] `HBEffectSimulator(LEDManager, StatusManager, SettingsManager, HeartbeatPatternView)` — constructor
  - [x] `isActive()` — true while an effect is currently animating
  - [x] `onTvOnChanged(boolean)` / `onAmbilightChanged(boolean)` / `onHBSettingChanged(int)` / `onMotionChanged(boolean)` / `onMotionRandomSettingChanged()` — event handlers starting/stopping sequences
  - [x] `restartIdleIfNeeded()` / `refreshMotionRandomState()` — conditional (re)start of idle/motion-random patterns
  - [x] `startMotionRandom()` / `renderMotionRandomFrame()` — local motion-random flicker pattern
  - [x] `startTvOnSequence()` / `startIdleLoop()` — one-shot/looping HB animation starters
  - [x] `stop()` / `stopInternal()` / `resetFrameState()` — simulator stop and state reset
  - [x] `idleStep(int)` / `tvOnStep(int)` — per-tick dispatch to active effect
  - [x] `stepWhiteMove()` / `stepHeartbeat()` / `stepRandomFade()` / `stepTravelingShadow()` / `stepExpandingRaindrops()` / `stepColors()` / `stepShootingStar()` / `stepSparklingPop()` / `stepGlidingAurora()` / `stepGlitchMatrix()` / `stepPlasma()` / `stepDigitalRain()` / `stepDualPulse()` / `stepRainbowWave()` — 14 idle-effect tick functions (mirrors firmware's `Hb.cpp` effect set)
  - [x] `stepFadeOn()` / `stepCenterBloom()` / `stepLinearSweep()` / `stepQuadPoint()` — 4 TV-on sequence tick functions
  - [x] `baseColorAt(int)` / `colorAt(int)` — resolve base/effect-specific color for a pixel this frame
  - [x] `colorsWipePalette(int)` / `hsvToRgb(int)` — palette wipe and HSV-to-RGB color math
  - [x] `stepBr(int, int, int)` / `scale(int, int, int, int)` / `clamp(int, int, int)` / `rndBetween(int, int)` — shared per-frame math helpers
  - [x] `slowSpeed()` / `maybeRedraw()` — preview speed scaling, throttled repaint

## Project B — SmartTV_R4 Firmware

### Header-only files (declarations, implemented in matching `.cpp` — see below)
- [x] **File Status: Finished** — full Doxygen-style header + file header + per-declaration comments added — `Lisens.h`, `Hb.h`, `Tv.h`, `Motion.h`, `Udpraw.h`, `Bme.h`, `MqttCred.h`, `Mqtt.h`, `DifLink.h`, `Eeprom.h`, `Net.h`, `AppLink.h`, `Debug.h`, `Telnet.h`, `Profile.h`, `Scheduler.h` — pure declarations, no bodies to comment beyond the header's own doc-comments
- [x] `DebugConfig.h` — has 3 real inline functions: `bool Normal(Module m)`, `bool Verbose(Module m)`, `bool AnyOn()` (plus `Set`/`ClearAll` declared here, implemented in `DebugConfig.cpp`)
- [x] `Led.h` — has 4 real inline functions: `CRGB::CRGB()`, `CRGB::CRGB(uint8_t,uint8_t,uint8_t)`, `CHSV::CHSV()`, `CHSV::CHSV(uint8_t,uint8_t,uint8_t)` (remainder declared here, implemented in `Led.cpp`)

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/Bme.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `void Setup()` — probes I2C 0x76/0x77, inits sensor, first read, schedules Check
  - [x] `void Check(SCHED::TaskId taskId)` — periodic temp/humidity read, pushes app update on change

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/TvNotify.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `bool tvNotify(const char*, const char*, uint16_t)` — stores a TV banner, returns at once
  - [x] `void Tick(uint32_t)` — watches the states and sends the waiting banners step by step
  - [x] `Proto::AckResult Test(uint8_t)` — sends a banner on request, or tells how the last test ended

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/Mqtt.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `static void buildTopics()` — lazily builds c2d/d2c topic strings from device id
  - [x] `void Setup()` — configures PubSubClient, timeouts, connects if WiFi up
  - [x] `void Loop()` — reconnects if down, pumps client and dispatch every 30ms
  - [x] `void Callback(char*, byte*, unsigned int)` — stages incoming broker payload for later dispatch
  - [x] `static void Dispatch()` — runs staged frame through APP::dispatchFrame
  - [x] `void Publish(const uint8_t*, size_t)` — publishes raw v1 frame on d2c topic
  - [x] `const char* Topic_C2D()` — returns (building if needed) the c2d topic string
  - [x] `void Reconnect()` — throttled/backoff broker reconnect, subscribes c2d on success

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/MqttCred.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `static int EEBase()` — computes EEPROM base address for credential block
  - [x] `static void Save()` — persists user/pass to EEPROM, byte-verified
  - [x] `void Load()` — loads cached credentials from EEPROM, validates magic byte
  - [x] `Proto::AckResult SetCredentials(const char*, const char*)` — verifies via live broker connect, persists if changed

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/DebugConfig.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `void Set(Module m, bool normal, bool verbose)` — sets one module's debug flag bits, stamps enable time
  - [x] `void ClearAll()` — clears every module's normal/verbose debug flags

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/Debug.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `void SerialLivenessLoop()` — sends liveness ping, drains pong byte from Serial
  - [x] `bool SerialLive()` — true if Serial present and pong received recently
  - [x] `void printSerial(const char *line)` — writes line to Serial only while SerialLive()
  - [x] `void print(const char *line)` — writes to Serial and mirrors to Telnet
  - [x] `void log(const char *format, ...)` — printf-style newline-terminated wrapper around print()

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/Net.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `static void WaitWithYield(uint32_t ms)` — busy-waits given ms while yielding
  - [x] `void Setup()` — connects WiFi, blocks briefly, arms RTC and periodic Check
  - [x] `void Check(SCHED::TaskId taskId)` — periodic health check, detects drop/regain, restores ports
  - [x] `void Connect()` — disconnects then re-issues WiFi.begin()
  - [x] `bool Connected_Cached()` — throttled cached WiFi connectivity check
  - [x] `IPAddress getIP()` — polls WiFi.localIP() until non-zero or timeout
  - [x] `bool IsConnected()` — true if WiFi.status()==WL_CONNECTED
  - [x] `const char* DeviceId()` — returns cached fixed per-deployment MQTT device id
  - [x] `void Reconnect(SCHED::TaskId taskId)` — one-shot blocking retry, restores UDP ports/NTP on success
  - [x] `void RTC_Begin()` — blocking NTP sync, arms parse/resync tasks or retry
  - [x] `uint32_t RTC_EpochUTC()` — returns UTC epoch with local offset removed
  - [x] `void RTC_Parse(SCHED::TaskId taskId)` — unpacks NTP epoch into NET::Date.time[]
  - [x] `void RTC_Resync(SCHED::TaskId taskId)` — forces periodic NTP resync, refreshes connect stamp
  - [x] `void RTC_RetryTask(SCHED::TaskId taskId)` — self-kills, retries RTC_Begin()
  - [x] `void setConnectTime(bool reset)` — saves or clears WiFi connect timestamp

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/Telnet.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `void Setup()` — starts WiFiServer listening on TELNET_PORT
  - [x] `static void livenessTick()` — sends liveness ping, drains pong from client
  - [x] `void Loop()` — accepts/evicts single client, drives liveness tick
  - [x] `void SetEnabled(bool on)` — enables/disables mirroring, stops client if disabling
  - [x] `bool IsEnabled()` — returns whether Telnet mirroring is enabled
  - [x] `bool IsClientConnected()` — true if enabled and socket reports connected client
  - [x] `bool IsClientResponsive()` — connected AND liveness pong received recently
  - [x] `void SetVerbosity(uint8_t level)` — sets Telnet mirror verbosity level
  - [x] `uint8_t Verbosity()` — returns current Telnet verbosity level
  - [x] `void Mirror(const char *line)` — writes line to connected client if responsive

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/Profile.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `static void resetStats()` — zeroes all per-phase timing stat counters
  - [x] `void Arm(const char *reason)` — starts a 60s profiling window if none active
  - [x] `void Record(Phase p, uint32_t deltaUs)` — accumulates one phase-timing sample while armed
  - [x] `static void report()` — logs per-phase min/avg/max timing summary, disarms
  - [x] `void Tick()` — checks if window elapsed, triggers report()

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/DifLink.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `static void stageFrame(Opcode, uint8_t, uint8_t, const uint8_t*, size_t)` — builds and stages an outbound frame
  - [x] `void TickAsyncSend()` — advances staged UDP send by one non-blocking step
  - [x] `void ArmRelay(uint8_t appSeq)` — arms next command's relay app-seq
  - [x] `static void pushPending(uint8_t, uint8_t)` — queues cmdSeq/appSeq relay pair, evicts oldest if full
  - [x] `static bool popPendingByCmdSeq(uint8_t, uint8_t&)` — finds and removes pending relay entry by cmdSeq
  - [x] `bool IsAppSeqPending(uint8_t appSeq)` — checks whether an app seq is awaiting relay
  - [x] `void FlushPending(Proto::AckResult result)` — resolves every pending relay with given result
  - [x] `static void sendCommand(Opcode, const uint8_t*, size_t)` — stages command with new seq, queues relay
  - [x] `void UdpSet()` — opens DIF UDP socket on DIF_UDP_PORT
  - [x] `void Setup()` — opens socket, registers StatusCheck and IdleCheck tasks
  - [x] `static void handleAck(const ParsedFrame&)` — processes diffuser ACK, relays to app if armed
  - [x] `static void handleStatus(const ParsedFrame&)` — updates local diffuser status mirror, pushes app update
  - [x] `static void handleHistory(const ParsedFrame&)` — relays history reply straight to app
  - [x] `void Loop()` — receives/dispatches one diffuser UDP frame per call
  - [x] `void StatusCheck(SCHED::TaskId taskId)` — polls status periodically, detects no-reply timeout
  - [x] `void IdleCheck(SCHED::TaskId taskId)` — drives idle-pulse wait/on/off state machine
  - [x] `uint8_t ActiveModeSetting()` — resolves which EE_DIF_MODE setting is currently active
  - [x] `static void idleTimerReset()` — resets idle timer, clears pulse-active flag
  - [x] `static void logPush(uint8_t, uint8_t, uint8_t)` — pushes new entry into diffuser log ring
  - [x] `void AutoOff()` — shuts diffuser off only if no source active
  - [x] `void AutoOn(uint8_t, const DIF_Colorx*)` — turns diffuser on per EE settings for trigger source
  - [x] `static void colorFromCurrentLEDs(bool, DIF_Colorx&)` — averages current LED colours into one/two RGB values
  - [x] `void PushLiveIfActive(const DIF_Colorx*)` — re-pushes current mode/effect if a source is active
  - [x] `void TurnOn(uint8_t, uint8_t, const DIF_Colorx*)` — sends DIFFUSER_TURN_ON with mode/color/brightness/effect
  - [x] `void Shutdown()` — sends DIFFUSER_SHUTDOWN command
  - [x] `void Parfum(uint16_t, uint8_t)` — sends parfum start (or cancel if 0 minutes)
  - [x] `void ParfumCancel()` — sends DIFFUSER_PARFUM_CANCEL command
  - [x] `void ManualRefill()` — sends DIFFUSER_MANUAL_REFILL command
  - [x] `void RequestStatus(bool verbose)` — sends DIFFUSER_STATUS_QUERY
  - [x] `void RequestHistory()` — sends DIFFUSER_HISTORY_QUERY command
  - [x] `void RemoveHistoryEntry(uint8_t, uint8_t)` — sends DIFFUSER_HISTORY_REMOVE, arms relay
  - [x] `const char* getEffectName(uint8_t effect)` — looks up diffuser effect name string
  - [x] `const char* getModeName(uint8_t mode)` — looks up diffuser mode name string
  - [x] `const char* getStripStatusName(uint8_t status)` — looks up diffuser strip status name string

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/Scheduler.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `static inline uint32_t toMs(Unit, uint32_t)` — converts seconds/ms unit value to milliseconds
  - [x] `TaskId AddTask(...)` — registers new task in first free slot
  - [x] `void KillId(TaskId id)` — deactivates one task slot
  - [x] `void KillAllUnlocked()` — kills every active, non-locked task
  - [x] `void ResetTime(TaskId id)` — restarts a task's interval countdown from now
  - [x] `void SetInterval(TaskId, Unit, uint32_t)` — changes a task's repeat interval
  - [x] `bool IsTaskNameActive(const char *name)` — checks if any active task has given name
  - [x] `Scratch& ScratchFor(TaskId id)` — returns task's private scratch state reference
  - [x] `void RunTasks(uint32_t now)` — runs every due task, re-arms/self-kills as needed
  - [x] `void DumpActive()` — logs one line per active task for diagnostics
  - [x] `uint8_t TaskCount()` — returns current active task count
  - [x] `uint8_t MaxTaskCountEverSeen()` — returns peak active task count observed
  - [x] `uint32_t TotalTasksCreated()` — returns lifetime total tasks created
  - [x] `TaskId TaskIdAt(uint8_t slot)` — returns nth active task's id
  - [x] `const char* TaskName(TaskId id)` — returns a task's registered name

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/Hb.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `void T_EFFECT_HB(SCHED::TaskId taskId)` — dispatches active HB idle effect by EE index
  - [x] `void T_EFFECT_HB_1_WhiteMove(SCHED::TaskId taskId)` — moving 3-pixel white highlight across strip
  - [x] `void T_EFFECT_HB_2_Heartbeat(SCHED::TaskId taskId)` — sine-wave pulse mimicking heartbeat
  - [x] `void T_EFFECT_HB_3_RandomFade(SCHED::TaskId taskId)` — sine-pulse on random strip segment
  - [x] `void T_EFFECT_HB_4_TravelingShadow(SCHED::TaskId taskId)` — moving dark shadow window travels strip
  - [x] `void T_EFFECT_HB_5_ExpandingRaindrops(SCHED::TaskId taskId)` — ripple expanding from random drop centre
  - [x] `void T_EFFECT_HB_6_Colors(SCHED::TaskId taskId)` — animated flowing colour palette wipe
  - [x] `void T_EFFECT_HB_7_ShootingStarRandom(SCHED::TaskId taskId)` — shooting star with fading tail
  - [x] `void T_EFFECT_HB_8_RandomSparklingPop(SCHED::TaskId taskId)` — random single-pixel colour burst sparkles
  - [x] `void T_EFFECT_HB_9_GlidingAurora(SCHED::TaskId taskId)` — subtle random per-pixel twinkle on base colour
  - [x] `void T_EFFECT_HB_10_TheGlitchMatrix(SCHED::TaskId taskId)` — dim glow with random bright blocks
  - [x] `void T_EFFECT_HB_11_StochasticPlasma(SCHED::TaskId taskId)` — flowing colour plasma with brightness jitter
  - [x] `void T_EFFECT_HB_12_DigitalRain(SCHED::TaskId taskId)` — Matrix-style falling brightness values
  - [x] `void T_EFFECT_HB_13_DualPulse(SCHED::TaskId taskId)` — two interfering sine waves dual-pulse
  - [x] `void T_EFFECT_HB_14_RainbowWavePulse(SCHED::TaskId taskId)` — rainbow spectrum with breathing pulse
  - [x] `void EndTask()` — kills the active HB effect task
  - [x] `void StartEffect(bool, bool, bool)` — registers HB effect task per EE settings

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/Tv.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `void Status()` — reads/debounces TV pin, fires On()/Off() on stable change
  - [x] `void T_EFFECT_TV_ON(SCHED::TaskId taskId)` — TV-on master task, dispatches sub-effect + HB helper
  - [x] `void T_EFFECT_TV_ON_Default(SCHED::TaskId tID)` — fades all zones to lux-adjusted EEPROM brightness
  - [x] `void T_EFFECT_TV_ON_1_RandomStatic(SCHED::TaskId tID)` — random-order brightness ramp then colour sync
  - [x] `void T_EFFECT_TV_ON_2_MidToOutSep(SCHED::TaskId tID)` — mid-to-out zone-by-zone bloom then normalise
  - [x] `void T_EFFECT_TV_ON_3_MidToOutAll(SCHED::TaskId tID)` — all zones bloom simultaneously from center
  - [x] `void T_EFFECT_TV_ON_4_5_HalfRun(SCHED::TaskId tID)` — two points travel 180deg apart on TV ring
  - [x] `void T_EFFECT_TV_ON_6_7_MidToExt(SCHED::TaskId tID)` — multi-anchor expansion from fixed TV midpoints
  - [x] `void T_EFFECT_TV_ON_8_ComEffect(SCHED::TaskId tID)` — COM scanner center pop and outward scan
  - [x] `void T_EFFECT_TV_ON_9_QuadPointHB(SCHED::TaskId tID)` — TV strip sweeps center-to-edges, waits for HB
  - [x] `void T_EFFECT_TV_ON_10_LiquidFill(SCHED::TaskId tID)` — liquid fill rising floor-to-ceiling by zone
  - [x] `void T_EFFECT_TV_ON_11_PixelBoot(SCHED::TaskId tID)` — random-order pixel-by-pixel boot reveal
  - [x] `void T_EFFECT_H_FadeOn(SCHED::TaskId tID)` — HB helper: plain linear fade-in to target
  - [x] `void T_EFFECT_H_CenterBloom(SCHED::TaskId tID)` — HB helper: center-outward bloom then settle
  - [x] `void T_EFFECT_H_LinearSweep(SCHED::TaskId tID)` — HB helper: sequential linear sweep then settle
  - [x] `void T_EFFECT_H_QuadPoint(SCHED::TaskId tID)` — HB helper: quad-anchor expansion then settle
  - [x] `void T_EFFECT_TV_OFF(SCHED::TaskId taskId)` — TV-off master task, dispatches configured sub-effect
  - [x] `void T_EFFECT_TV_OFF_Default(SCHED::TaskId tID)` — fades all main and HB LEDs to black
  - [x] `void T_EFFECT_TV_OFF_1_DelayWTvOff(SCHED::TaskId tID)` — TV fades first, then zones sequentially fade
  - [x] `void T_EFFECT_TV_OFF_2_DelayAll(SCHED::TaskId tID)` — sequential domino shutdown of every LED
  - [x] `void T_EFFECT_TV_OFF_3_SlowTvSequential(SCHED::TaskId tID)` — zone-by-zone symmetric shutdown with pauses
  - [x] `void T_EFFECT_TV_OFF_4_5_Countdown(SCHED::TaskId tID)` — countdown flicker-off bomb/fuse effect
  - [x] `void T_EFFECT_TV_OFF_6_RandomHalf(SCHED::TaskId tID)` — dual circular wipe on TV ring
  - [x] `void T_EFFECT_TV_OFF_7_QuadPointHB(SCHED::TaskId tID)` — room zones fade, HB and TV retract
  - [x] `void LogPush(bool, int, int)` — pushes new on/off event into TV log
  - [x] `void Off()` — handles TV turning off, launches T_EFFECT_TV_OFF
  - [x] `void On()` — handles TV turning on, prepares colours, launches T_EFFECT_TV_ON

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/Udpraw.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `void Setup()` — opens UDPRAW socket if WiFi connected
  - [x] `void Loop()` — drains queued packets, applies newest to TV strip, tracks FPS
  - [x] `void T_UDPRAW_SET_COLOR(SCHED::TaskId taskId)` — fades non-TV zones toward stream colour
  - [x] `void End(bool handover)` — deactivates streaming, clears LEDs, restores motion/TV
  - [x] `void Init()` — activates streaming on first packet, disables motion/AM
  - [x] `void UdpSet()` — opens UDPRAW UDP socket on port 5568

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/Lisens.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `void Setup()` — samples initial lux level, schedules periodic Check
  - [x] `void Check(SCHED::TaskId taskId)` — accumulates ADC samples, applies hysteresis, updates lux
  - [x] `void setLux(int newLux)` — arms lux-driven transition for active source
  - [x] `void ResetTime()` — resets sample accumulator, reschedules sampling task

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/Globals.cpp` / `Globals.h`
- [x] **File Status: Finished** — full file header + line-by-line comments added
  - [x] (no functions — global state/variable definitions, macros, enums, structs, extern declarations only)

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/Eeprom.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `static uint16_t crc16(uint16_t crc, uint8_t b)` — CRC16-CCITT accumulator step
  - [x] `static uint16_t computeEepromCrc()` — computes CRC16 over persisted EEPROM region
  - [x] `static void writeSchemaAndCrc()` — persists schema version and fresh CRC16
  - [x] `void WriteTime()` — schedules chunked EEPROM write if changes pending
  - [x] `void Write(SCHED::TaskId taskId)` — chunked delta write task, 1 byte per call
  - [x] `void ClearAllChanges()` — clears every EEPROM change-tracking flag
  - [x] `uint8_t Get(uint8_t settingId)` — returns in-RAM setting value with bounds check
  - [x] `int getChangedCount()` — counts settings marked as changed
  - [x] `const EE_SettingDef* getDef(uint8_t settingId)` — finds setting definition by id
  - [x] `const EE_SettingDef* getDefByIndex(uint8_t index)` — returns setting definition at table index
  - [x] `const char* getName(uint8_t settingId)` — returns setting's name string
  - [x] `bool InAnyGroup(const char *name)` — checks if name starts with a known group prefix
  - [x] `bool IsChanged(uint8_t index)` — checks if setting at index is marked changed
  - [x] `void LogSetting(const EE_SettingDef *def)` — logs one setting's type-appropriate value
  - [x] `void MarkAmbientChanged(uint8_t ledIndex)` — flags ambient colour bit as changed
  - [x] `void MarkChanged(uint8_t index)` — flags settings-table index as changed
  - [x] `void MarkColorChanged(uint8_t ledIndex)` — flags LED colour bit as changed
  - [x] `void MarkMotionChanged()` — flags motion colour block as changed
  - [x] `void MarkUdpChanged()` — flags ambilight colour block as changed
  - [x] `void Read()` — loads all persisted data from EEPROM after schema/CRC check
  - [x] `void SelfTest()` — verifies cross-boot EEPROM persistence pattern
  - [x] `void DumpBackup()` — dumps every used EEPROM byte as log lines
  - [x] `bool Set(uint8_t settingId, uint8_t value)` — sets setting value, marks changed if different
  - [x] `bool w(int index, int value)` — writes one EEPROM byte with readback verification

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/AppLink.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `static void rawSend(const uint8_t*, size_t)` — sends frame bytes via MQTT or UDP transport
  - [x] `static void sendFrame(Opcode, uint8_t, uint8_t, const uint8_t*, size_t)` — builds and sends a v1 protocol frame
  - [x] `static void sendTelemetry(Opcode, const uint8_t*, size_t)` — sends frame tagged as telemetry
  - [x] `static void sendAck(uint8_t seq, uint8_t result)` — sends ACK frame for given sequence/result
  - [x] `void termMsgLog(uint8_t, uint8_t, const char*, const char*, const char*, ...)` — formats and routes one log line to all sinks
  - [x] `void sendWelcomeBanner(const char *channel)` — prints connection banner with status summary
  - [x] `void RefreshSelectedCache()` — rebuilds selected-LED index cache from bitmask
  - [x] `void Notify_Saved(uint8_t result)` — sends TELEM_SAVE_RESULT confirming EEPROM write outcome
  - [x] `int getFreeRam()` — approximates free RAM via heap/stack gap
  - [x] `static void flushColorSync(bool force)` — compresses and sends changed LED colours as TELEM_COLOR_SYNC
  - [x] `void updColors_Force()` — marks all LEDs changed and flushes full colour sync
  - [x] `void updDeltaColors()` — flags a pending colour sync for next coalesced flush
  - [x] `void TickColorSync(uint32_t now)` — flushes coalesced colour sync at most once per FPS period
  - [x] `static bool pushLink()` — sends TELEM_LINK if WiFi signal bar changed
  - [x] `bool updLux()` — sends TELEM_LUX if lux level changed
  - [x] `static void sendTelemDebugFlags()` — sends current debug flag masks telemetry
  - [x] `static void pushTestMode()` — sends TELEM_TEST_MODE with current test mode
  - [x] `static bool pushFaults()` — computes fault mask, sends TELEM_FAULTS if changed
  - [x] `void updStatus(const char *by)` — pushes every dirty-gated telemetry group
  - [x] `static void handleWidgetStatusQuery()` — answers widget query with temp/humidity/diffuser status
  - [x] `void updSettings()` — sends all EE settings as TELEM_SETTINGS_FULL
  - [x] `static void updDeviceId()` — sends this board's MQTT device id
  - [x] `static void TxCacheReset()` — arms every dirty-gated group to resend on next push
  - [x] `void RelayDiffuserAck(uint8_t, Proto::AckResult)` — forwards diffuser ACK result to app
  - [x] `void RelayDiffuserHistory(const uint8_t*, size_t)` — forwards diffuser history payload to app
  - [x] `static void T_KeepAlive(SCHED::TaskId tID)` — sends keepalive, suspends link on timeout
  - [x] `static void T_WatchdogCheck(SCHED::TaskId tID)` — clears stale app IP after timeout
  - [x] `static bool anyDebugConsumerLive()` — checks if any debug output consumer is connected
  - [x] `static void T_DebugFlagsWatchdog(SCHED::TaskId tID)` — auto-clears debug flags on ceiling or no consumer
  - [x] `static void T_END_TEST_MODE(SCHED::TaskId taskId)` — auto-cancels active test mode after timeout
  - [x] `static void cmdConnected(uint8_t transport)` — handles HELLO: full sync, arms keepalive
  - [x] `static const char* TestModeName(uint8_t m)` — returns human-readable test mode name
  - [x] `static AckResult cmdTestDiffuser(uint8_t, uint8_t)` — exercises diffuser from Test Mode UI
  - [x] `static AckResult cmdTestLux(uint8_t level)` — forces lux level via test path
  - [x] `static void applyTestMode(uint8_t modeValue)` — latches test mode, arms auto-cancel timer
  - [x] `static AckResult applySettingsWrite(const uint8_t*, size_t)` — validates and applies id/value setting pairs
  - [x] `static AckResult applyAmbientMode(bool on)` — turns ambient mode on/off with guards
  - [x] `static void handleLedSetColor(const uint8_t*, size_t)` — applies LED_SET_COLOR per current mode
  - [x] `static void handleLedGetColor()` — forces full colour sync reply
  - [x] `static void handleLedSetDualColor(const uint8_t*, size_t)` — applies dual-colour set with optional shake
  - [x] `static void handleLedGetDualColor()` — sends current dual-colour telemetry
  - [x] `static void handleLedSetSelection(const uint8_t*, size_t)` — applies LED selection bitmask
  - [x] `static void handleLedSetBrightness(const uint8_t*, size_t)` — applies brightness per current mode
  - [x] `static void handleLedSetEnable()` — toggles LED subsystem enabled state
  - [x] `static void handleDiffuserTurnOn(const uint8_t*, size_t, uint8_t)` — validates and forwards diffuser turn-on
  - [x] `static void handleDiffuserParfumStart(const uint8_t*, size_t, uint8_t)` — validates and forwards parfum start
  - [x] `static void diagHealth()` — logs health summary (uptime, WiFi, RAM, states)
  - [x] `static void diagNetwork()` — logs WiFi/MQTT/RTC/uptime diagnostics
  - [x] `static const char* diagLedZoneName(int i)` — returns zone name for LED index
  - [x] `static void diagLedColors()` — logs run-length compressed per-pixel colour dump
  - [x] `static void diagLed()` — logs LED subsystem diagnostics summary
  - [x] `static void diagMotion()` — logs motion status and lux level
  - [x] `static void diagTv()` — logs TV status/pin/transitioning state
  - [x] `static void diagTask()` — logs scheduler task counts and active dump
  - [x] `static void diagEeprom()` — logs every EEPROM setting id/name/value
  - [x] `static void handleSetTestFaults(const uint8_t*, size_t)` — applies/clears forced fault mask override
  - [x] `static void dispatch(Opcode, const uint8_t*, size_t, uint8_t)` — routes one opcode to its handler
  - [x] `void dispatchFrame(const uint8_t*, int, uint8_t)` — parses frame, dedups, dispatches, sends ACK
  - [x] `Proto::AckResult SaveMqttCredentials(const char*, const char*)` — thin wrapper over MQTTCRED::SetCredentials
  - [x] `void UdpSet()` — opens APP UDP socket on APP_UDP_PORT
  - [x] `void Setup()` — inits session id, registers watchdog tasks
  - [x] `void Loop()` — round-robin polls and dispatches one incoming UDP frame

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/Led.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `void Setup()` — inits strips, shuffles pixel order arrays, schedules refresh
  - [x] `void Refresh(uint32_t now)` — hardware push overload, shows all strips immediately
  - [x] `void Refresh(SCHED::TaskId taskId)` — scheduled refresh, gated by FPS/UDPRAW
  - [x] `void Show()` — flags NeedsUpdate for next refresh cycle
  - [x] `static inline void ForceShow()` — immediately pushes all strips to hardware
  - [x] `void ForceOffAndKillTasks(const char *killTag)` — clears targets, blanks buffer, kills tasks, force-shows
  - [x] `uint16_t TV(uint8_t i)` / `COM(uint8_t i)` / `UCOM(uint8_t i)` / `BED(uint8_t i)` / `LAMP(uint8_t i)` / `HB(uint16_t i)` — per-zone logical-to-global LED index mappers
  - [x] `bool IsHB(int l)` — true if global index is in HB range
  - [x] `bool IsSelected(int l)` — true if given LED index is currently selected
  - [x] `int MotionZoneCount(int z)` — returns pixel count for motion zone id
  - [x] `uint16_t MotionZonePixel(int z, uint16_t i)` — maps motion zone+index to global LED index
  - [x] `static inline uint8_t dynamicInc(int distance)` — computes proportional step size from remaining distance
  - [x] `bool TG_Step(uint8_t&, uint8_t, uint8_t)` — steps one byte value toward target by inc
  - [x] `static bool stepColorProportional(CRGB&, int, int, int, int)` — steps RGB proportionally toward target, no colour drift
  - [x] `void H_writeStripPixel(int, uint8_t, uint8_t, uint8_t)` — writes raw RGB to correct physical strip buffer
  - [x] `CRGB H_readStripPixel(int gIdx)` — reads raw RGB from correct physical strip buffer
  - [x] `static inline uint8_t applyGammaScaled(uint8_t v, uint8_t brMax)` — applies gamma curve re-projected onto brightness ceiling
  - [x] `void setPixel(int, int, int, int, int, bool)` — writes gamma-corrected pixel, tracks change/state
  - [x] `void setAll(int r, int g, int b, int br)` — sets every LED to given colour/brightness
  - [x] `void Select(int l, bool state)` — sets/clears one LED's selection bit
  - [x] `bool TG_BRIGHTNESS(int, uint8_t, uint8_t, bool)` / `TG_BRIGHTNESS_ToTargetColor(...)` / `TG_BRIGHTNESS_ToCurrentColor(...)` / `TG_BRIGHTNESS_ToStoredColor(...)` — brightness-step variants rendering to different colour sources
  - [x] `bool TG_COLOR(int, int, int, int, int, bool)` — steps LED's CurrentColor toward target RGB
  - [x] `bool TG_TEMPCOLOR(int, int, int, int, int, bool)` — steps LED's TargetColor toward target RGB
  - [x] `bool FadeAllToZero(uint8_t brInc)` — fades every LED's brightness to zero
  - [x] `void MarkChanged(int ledIdx)` / `MarkChangedRange(int, int)` — flag LED(s) as changed for delta sync
  - [x] `uint8_t getChangedCount()` — counts LEDs currently marked changed
  - [x] `bool IsChanged(int ledIdx)` — checks if LED index is marked changed
  - [x] `uint8_t getLuxBrightness(int b)` — maps raw brightness through lux offset table
  - [x] `uint16_t getLuxAdaptFactor()` — returns current lux level as speed-scaling factor
  - [x] `uint16_t getLuxAdaptDelay(uint16_t del)` / `getLuxAdaptInc(uint16_t inc)` — scale delay/increment by lux
  - [x] `int HB_GetBaseBr()` — returns lux-compensated HB base brightness, capped
  - [x] `void HB_SetAll(uint8_t, uint8_t, uint8_t, uint8_t, bool)` — sets every HB pixel to given colour/brightness
  - [x] `void HB_SetFromPreColor(uint8_t br, bool show)` — sets every HB pixel from its TargetColor at given brightness
  - [x] `void HB_SetPixelFromPreColor(int i, uint8_t br)` — sets one HB pixel from its TargetColor
  - [x] `void HsvToRgb(uint8_t, uint8_t&, uint8_t&, uint8_t&)` — converts hue byte to RGB triplet
  - [x] `void getHarmoniousPair(CHSV&, CHSV&)` — generates two hue-offset harmonious random colours
  - [x] `uint32_t getRandomColor()` — generates a distance-filtered random packed RGB colour
  - [x] `void setRandomColor(bool z)` — sets EE_TV_RANDOM_COLOR_START flag
  - [x] `void setColorToSelected(uint8_t, uint8_t, uint8_t)` — sets TargetColor for every selected LED
  - [x] `void setBrightnessToSelected(uint8_t br)` — sets StoredBrightness for every selected LED
  - [x] `uint16_t getFpsLimitMs()` — returns configured LED refresh interval in ms
  - [x] `bool ShouldRefresh(uint32_t now)` — checks if refresh is due per FPS cap
  - [x] `void shuffleArray(uint8_t *array, int size)` — Fisher-Yates shuffles a byte array
  - [x] `void MOTION_SetColor(int, int, int, int)` — sets motion zone colour, persists to EEPROM
  - [x] `void UDPRAW_SetColor(int, int, int, int)` — sets non-TV zones to stream colour, persists
  - [x] `void setDualColorMapping(uint8_t...)` — splits every zone left/right into two stored colours
  - [x] `void T_LUX_BR_CHANGE(SCHED::TaskId taskId)` — steps every LED brightness toward fresh lux target
  - [x] `void T_SMOOTH_CHANGE(SCHED::TaskId taskId)` — fades selected LEDs' colour or brightness toward target
  - [x] `void T_DUAL_COLOR(SCHED::TaskId taskId)` — fades to black then applies dual-colour split
  - [x] `void T_SHAKE_DUAL_COLOR(SCHED::TaskId taskId)` — random shake flicker then settles to dual colour
  - [x] `void T_AMBIENT_MODE_ON(SCHED::TaskId taskId)` — fades to black, restores ambient background, holds timer
  - [x] `void T_LEDS_TO_OFF(SCHED::TaskId taskId)` — fades all LEDs to zero then force-kills tasks

### `_rmk_ArduinoSide/_rmk_SmartTV_R4/src/Motion.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `void Status()` — debounces PIR pins, starts/renews/holds motion-on cycle
  - [x] `void T_EFFECT_MOTION_ON_Default_Wrapper(SCHED::TaskId taskId)` — wraps bool-returning default effect into task signature
  - [x] `void T_EFFECT_MOTION_ON(SCHED::TaskId taskId)` — motion-on master task, fades in then dispatches sub-effect
  - [x] `bool T_EFFECT_MOTION_ON_Default()` — symmetric center-out brightness bloom across zones
  - [x] `void T_EFFECT_MOTION_ON_1_FromMiddle(SCHED::TaskId tID)` — zones expand center-out one step at a time
  - [x] `void T_EFFECT_MOTION_ON_2_LineMoving(SCHED::TaskId tID)` — zones scan left-to-right then right-to-left then bloom
  - [x] `void T_EFFECT_MOTION_ON_3_Random(SCHED::TaskId tID)` — random-order LED-by-LED fade-in via pixel order
  - [x] `void T_EFFECT_MOTION_ON_4_Cascade(SCHED::TaskId tID)` — HB fast inward scan then zone bloom outward
  - [x] `void T_EFFECT_MOTION_ON_5_TheCollision(SCHED::TaskId tID)` — zone edges zip inward to center then bloom
  - [x] `void T_EFFECT_MOTION_OFF(SCHED::TaskId taskId)` — dims HB->COM->BED sequentially, restores motion status
  - [x] `void T_MOTION_CHANGE_COLOR(SCHED::TaskId taskId)` — smoothly transitions every LED toward TargetColor
  - [x] `void T_MOTION_LUX_BR_CHANGE(SCHED::TaskId taskId)` — nudges lit motion zone brightness to fresh lux target
  - [x] `uint8_t PinStatus(int p)` — reads one motion pin (COM active-high, BED active-low)

## Project C — Shared Protocol

### `_rmk_ArduinoSide/_rmk_Shared/Frame.h`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `BuildFrame(opcode, seq, flags, payload, payloadLen, out, outCap)` — declares frame-building function
  - [x] `ParseFrame(data, len)` — declares frame-parsing function, returns ParsedFrame

### `_rmk_ArduinoSide/_rmk_Shared/Frame.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added
  - [x] `BuildFrame(opcode, seq, flags, payload, payloadLen, out, outCap)` — assembles magic+flags+seq+opcode+payload+CRC8 into buffer
  - [x] `ParseFrame(data, len)` — validates magic/CRC, extracts flags/seq/opcode/payload

### `_rmk_ArduinoSide/_rmk_Shared/protocol_opcodes.h`
- [x] **File Status: Finished** — full Doxygen-style header + file header + per-declaration comments added (generated file, hand-commented post-generation)
  - [x] `AckResultName(AckResult r)` — declares name-lookup for AckResult enum
  - [x] `AckTierOf(AckTier t)` — declares timeout/retry spec lookup for tier
  - [x] `OpcodeName(Opcode op)` — declares name-lookup for Opcode enum
  - [x] `Crc8(data, len)` — declares Dallas/Maxim CRC8 checksum function
  - [x] `Pack`/`Unpack` declarations for: AckPayload, HelloPayload, DiagHealthPayload, LedSetColorPayload, LedSetDualColorPayload, LedSetSelectionPayload, LedSetBrightnessPayload, TelemDualColorPayload, TelemMaxBrightnessPayload, TelemEnablePayload, SettingsReadOnePayload, TelemSettingsFullPayload, TelemSettingsOnePayload, TelemSaveResultPayload, TelemStatusPayload, TelemClimatePayload, TelemLuxPayload, TelemLinkPayload, TelemFaultsPayload, TelemTestModePayload, TelemDeviceIdPayload, TelemDebugFlagsPayload, TelemWidgetStatusPayload, SetAmbientModePayload, SetTestModePayload, SetTestDiffuserPayload, SetTestLuxPayload, SetTelnetEnablePayload, SetTelnetVerbosityPayload, SetDebugFlagsPayload, SetTestFaultsPayload, DiffuserStatusQueryPayload, DiffuserHistoryRemovePayload, DiffuserParfumStartPayload, TelemDiffuserStatusPayload, TelemDiffuserUsagePayload, TelemParfumRemainingPayload *(34 payload types × Pack+Unpack = 68 declarations, one pair per generated opcode payload)*

### `_rmk_ArduinoSide/_rmk_Shared/protocol_opcodes.cpp`
- [x] **File Status: Finished** — full Doxygen-style header + file header + line-by-line comments added (generated file, hand-commented post-generation)
  - [x] `Crc8(data, len)` — Dallas/Maxim CRC8 bit-by-bit checksum, poly 0x31
  - [x] `AckTierOf(AckTier t)` — returns static timeout/retry spec for tier
  - [x] `AckResultName(AckResult r)` — switch mapping AckResult enum to string
  - [x] `OpcodeName(Opcode op)` — switch mapping every Opcode enum to string
  - [x] `Pack`/`Unpack` implementations for the same 34 payload types listed above (68 functions total) — each writes/reads its fixed-width fields in wire order, generated by `tools/gen_protocol.py`

### `_rmk_ArduinoSide/_rmk_Shared/tools/gen_protocol.py`
- [x] **File Status: Finished** — full docstring headers + file header + line-by-line comments added
  - [x] `load_table()` — loads protocol_table.json into a dict
  - [x] `is_fixed(op)` — checks opcode has no raw/str fields
  - [x] `pascal(name)` — converts snake_case name to PascalCase
  - [x] `gen_cpp(table)` — generates protocol_opcodes.h source text
  - [x] `gen_cpp_impl(table)` — generates protocol_opcodes.cpp source text
  - [x] `gen_java(table)` — generates ProtocolOpcodes.java source text
  - [x] `gen_python(table)` — generates Python protocol codec source text
  - [x] `gen_javascript(table)` — generates ES5 JS protocol codec source text
  - [x] `obj_literal(var_decl, entries, indent)` — nested helper emitting JS object literal lines
  - [x] `write(path, content)` — writes generated content to disk, makes dirs
  - [x] `main()` — loads table, writes all four generated language outputs

### `_rmk_ArduinoSide/_rmk_Shared/tools/test_protocol.py`
- [x] **File Status: Finished** — full docstring headers + file header + line-by-line comments added
  - [x] `load_table()` — loads protocol_table.json into a dict
  - [x] `is_fixed(op)` — checks opcode has no raw/str fields
  - [x] `random_value(fld, rng)` — generates random value matching field type
  - [x] `main()` — round-trips pack/unpack for every fixed opcode, reports failures

## Project E — Compiler / Flash Console

### `_rmk_ArduinoSide/_rmk_Compiler/.res/compiler.py`
- [x] **File Status: Finished** — full docstring headers + file header + line-by-line comments added
  - [x] `ArduinoCompiler.__init__(self, arduino_cli_path)` — initializes compiler state, timeouts, queue
  - [x] `ArduinoCompiler._check_installed_cores(self)` — runs `core list`, populates installed_cores set
  - [x] `ArduinoCompiler.stop(self)` — terminates/kills the current running subprocess
  - [x] `ArduinoCompiler._ensure_core_installed(self, fqbn, callback)` — installs board core if missing
  - [x] `ArduinoCompiler.compile(self, sketch_path, fqbn, callback)` — runs arduino-cli compile with export-binaries
  - [x] `ArduinoCompiler.flash(self, sketch_path, port, fqbn, callback)` — runs arduino-cli upload over serial
  - [x] `ArduinoCompiler._find_esp8266_espota_tools(self)` — globs installed python3/espota.py paths
  - [x] `ArduinoCompiler._compute_binary_path(sketch_path, fqbn)` — builds expected exported .bin path (staticmethod)
  - [x] `ArduinoCompiler.flash_ota(self, sketch_path, ip_address, port, fqbn, callback, ota_password)` — retries OTA flash via espota.py
  - [x] `ArduinoCompiler._flash_ota_attempt(self, python3_path, espota_path, ip_address, port, ota_password, bin_path, callback, attempt)` — runs one espota.py upload attempt
  - [x] `ArduinoCompiler._flash_ota_attempt._capturing_callback(status, message)` — nested callback routing % progress separately
  - [x] `ArduinoCompiler._stream_process(self, process, callback, operation_name, quiet)` — streams subprocess output with heartbeat/timeout
  - [x] `ArduinoCompiler._stream_process.reader()` — nested thread func reading subprocess stdout lines
  - [x] `ArduinoCompiler._run_command(self, cmd, operation_name, callback, quiet)` — spawns subprocess, streams output, returns result
  - [x] `ArduinoCompiler.check_arduino_cli(self)` — runs `arduino-cli version` to verify availability

### `_rmk_ArduinoSide/_rmk_Compiler/.res/network.py`
- [x] **File Status: Finished** — full docstring headers + file header + line-by-line comments added
  - [x] `SerialConnection.__init__(self, port, baudrate, timeout)` — initializes serial connection state
  - [x] `SerialConnection.is_online(self)` — checks last-rx time within online timeout
  - [x] `SerialConnection.connect(self)` — opens serial port, starts receive thread
  - [x] `SerialConnection.disconnect(self)` — stops thread, closes serial connection
  - [x] `SerialConnection.send(self, data)` — writes utf-8 encoded data to port
  - [x] `SerialConnection._receive_loop(self)` — background thread reads/decodes bytes, handles liveness ping
  - [x] `SerialConnection.get_data(self)` — drains queued received lines into list
  - [x] `SerialConnection.is_connected(self)` — checks connection object is open
  - [x] `TelnetConnection.__init__(self, host, port, timeout)` — initializes telnet connection state
  - [x] `TelnetConnection.is_online(self)` — checks last-rx time within online timeout
  - [x] `TelnetConnection.connect(self)` — opens TCP socket, starts receive thread
  - [x] `TelnetConnection.disconnect(self)` — stops thread, shuts down/closes socket
  - [x] `TelnetConnection.send(self, data)` — sends data plus CRLF over socket
  - [x] `TelnetConnection._receive_loop(self)` — background thread reads/decodes bytes, handles liveness ping
  - [x] `TelnetConnection.get_data(self)` — drains queued received lines into list
  - [x] `TelnetConnection.is_connected(self)` — checks running flag and socket present
  - [x] `get_serial_ports()` — lists available serial ports via pyserial
  - [x] `test_connection(host, port, timeout)` — checks TCP host:port reachability
  - [x] `_crc8(data)` — Dallas/Maxim CRC8 checksum matching firmware
  - [x] `send_debug_flags(ip, module, normal, verbose, port, timeout)` — sends SET_DEBUG_FLAGS UDP frame, awaits ACK
  - [x] `ping_host(host, timeout_ms)` — ICMP pings host via OS ping command

### `_rmk_ArduinoSide/_rmk_Compiler/FuZzAPP_FlashConsole.pyw`
- [x] **File Status: Finished** — full docstring headers + file header + line-by-line comments added
  - [x] `_load_ota_password()` — reads OTA password from shared WiFiCredentials.h
  - [x] `_enforce_single_instance()` — kills prior instance via lock file PID
  - [x] `_release_single_instance_lock()` — removes lock file if owned by this PID
  - [x] `Device.__init__(self, ...)` — stores device configuration fields
  - [x] `FlashConsole.__init__(self, root)` — builds window, devices, state, starts monitors
  - [x] `FlashConsole._set_window_icon(self)` — loads and sets app icon image
  - [x] `FlashConsole._setup_styles(self)` — configures ttk dark-theme styles for all widgets
  - [x] `FlashConsole._build_ui(self)` — assembles header, device buttons, controls, console panels
  - [x] `FlashConsole._build_header(self, parent)` — builds branded title header bar
  - [x] `FlashConsole._build_device_buttons(self, parent)` — builds device tabs, compile/flash buttons, progress bar
  - [x] `FlashConsole._build_controls(self)` — builds sketch path, device config, build output panel
  - [x] `FlashConsole._build_console(self)` — builds serial/telnet controls, console output, command entry
  - [x] `FlashConsole._build_debug_flags_panel(self, parent)` — builds scrollable per-module debug flag panel
  - [x] `FlashConsole._build_debug_flags_panel._wheel(event)` — nested mousewheel scroll handler
  - [x] `FlashConsole._build_debug_flag_row(self, parent, module_index)` — builds one module's Off/Norm/Verb row
  - [x] `FlashConsole._paint_debug_flag_buttons(self, module_index, active_level)` — recolors row buttons for active level
  - [x] `FlashConsole._set_debug_flag_level(self, module_index, level)` — updates state, paints, sends flag
  - [x] `FlashConsole._send_debug_flag(self, module_index, level)` — sends debug flag UDP command on worker thread
  - [x] `FlashConsole._send_debug_flag.worker()` — nested thread func calling send_debug_flags
  - [x] `FlashConsole._update_button_styles(self)` — highlights the active device button
  - [x] `FlashConsole._update_device_config(self)` — rebuilds serial or WiFi config sub-panel
  - [x] `FlashConsole._select_device(self, device)` — switches active device, refreshes UI/config
  - [x] `FlashConsole._refresh_serial_ports(self)` — re-scans serial ports, updates combo values
  - [x] `FlashConsole._auto_set_console_serial(self)` — auto-fills console port/baud from device
  - [x] `FlashConsole._start_status_monitor(self)` — schedules recurring online/offline status check
  - [x] `FlashConsole._check_device_status(self)` — checks serial presence or pings WiFi device
  - [x] `FlashConsole._check_device_status.worker()` — nested thread func pinging WiFi device
  - [x] `FlashConsole._set_device_status(self, online, checked_device)` — updates online/offline label for device
  - [x] `FlashConsole._browse_sketch(self)` — opens file dialog to pick .ino sketch
  - [x] `FlashConsole._log(self, text_widget, message, timestamp, tag)` — appends timestamped/tagged colored log line
  - [x] `FlashConsole._make_build_callback(self)` — builds thread-safe UI callback for compiler ops
  - [x] `FlashConsole._make_build_callback.callback(status, message)` — nested dispatcher marshaling onto UI thread
  - [x] `FlashConsole._make_build_callback.callback.apply()` — nested UI-thread handler updating log/progress/buttons
  - [x] `FlashConsole._on_compile_button(self)` — routes Compile button click to compile or stop
  - [x] `FlashConsole._compile(self)` — starts compile-only operation on worker thread
  - [x] `FlashConsole._compile.worker()` — nested thread func calling compiler.compile
  - [x] `FlashConsole._begin_operation(self)` — marks operation busy, disables Flash button
  - [x] `FlashConsole._end_operation(self)` — clears busy flag, re-enables Flash button
  - [x] `FlashConsole._stop_operation(self)` — stops current compiler operation, resets UI
  - [x] `FlashConsole._flash(self)` — resolves target port/IP, starts compile+flash thread
  - [x] `FlashConsole._compile_then_flash(self, sketch_path, fqbn, target, ota_password, telnet_port)` — worker wrapper ensuring _end_operation runs
  - [x] `FlashConsole._compile_then_flash_body(self, sketch_path, fqbn, target, ota_password, telnet_port)` — compiles, suspends console, flashes, queues reconnect
  - [x] `FlashConsole._suspend_console_connection(self, mode, dest)` — closes only the conflicting serial/telnet link before flash
  - [x] `FlashConsole._resume_console_connection(self)` — reopens links closed for flash via retry chains
  - [x] `FlashConsole._reconnect_serial_with_retry(self, deadline, attempt, token)` — retries serial reconnect until budget expires
  - [x] `FlashConsole._reconnect_telnet_with_retry(self, deadline, attempt, last_log, token)` — retries telnet reconnect after OTA reboot
  - [x] `FlashConsole._reconnect_telnet_with_retry.worker()` — nested thread func attempting telnet connect
  - [x] `FlashConsole._on_telnet_reconnect_result(self, success, message, conn, ip, port, deadline, attempt, last_log, token)` — applies/reschedules telnet reconnect attempt result
  - [x] `FlashConsole._connect_serial(self)` — manually opens serial connection, updates buttons
  - [x] `FlashConsole._disconnect_serial(self)` — closes serial connection, supersedes retry chain
  - [x] `FlashConsole._connect_telnet(self)` — manually opens telnet connection, updates buttons
  - [x] `FlashConsole._disconnect_telnet(self)` — closes telnet connection, supersedes retry chain
  - [x] `FlashConsole._send_console_command(self)` — sends typed command to serial/telnet/both targets
  - [x] `FlashConsole._clear_console(self)` — clears console output text widget
  - [x] `FlashConsole._start_console_update(self)` — schedules recurring console poll tick
  - [x] `FlashConsole._update_console(self)` — pulls queued serial/telnet data into console, updates indicators
  - [x] `FlashConsole._update_online_indicator(self, connection, text_var, label)` — refreshes one ONLINE/OFFLINE liveness label
  - [x] `main()` — enforces single instance, builds root window, runs mainloop

## Project D — LEDsTools_HTA

### `_rmk_ArduinoSide/_rmk_LEDsTools_HTA/LEDsTools.hta`
- [x] **File Status: Finished** — file header + section comments added
  - [x] (no functions — static HTML shell with inline `onload` resize/center and `<script src>` includes only)

### `_rmk_ArduinoSide/_rmk_LEDsTools_HTA/.res/controls.js`
- [x] **File Status: Finished** — full JSDoc headers + file header + line-by-line comments added
  - [x] `el(tag, cls, text)` — creates a DOM element with class/text
  - [x] `repeat(ch, n)` — repeats a character n times
  - [x] `setOn(elm, on)` — adds/removes 'on' class (IE11-safe)
  - [x] `hsvToRgb(h, s, v)` — converts HSV color to RGB array
  - [x] `rgbToHsv(r, g, b)` — converts RGB to HSV object
  - [x] `buildField(container, p, onChange)` — builds one param control row by type
  - [x] `hexToRgb(hex)` — parses hex string to RGB object (inside hexcolor branch)
  - [x] `byte2(n)` — formats byte as 2-digit uppercase hex
  - [x] `drawHue()` — renders hue strip canvas with marker
  - [x] `drawSv()` — renders saturation/value square canvas with marker
  - [x] `applyHsv()` — syncs HSV state to hex field/swatch/canvases
  - [x] `setFromHex(hex)` — sets HSV state from a hex string
  - [x] `dragOn(canvas, onMove)` — wires mouse drag handling on a canvas
  - [x] `move(ev)` — (inside dragOn) computes drag position and invokes onMove
  - [x] `buildLedZones(container, p, onChange)` — builds zone-toggle LED mask control
  - [x] `isOn()` — (inside buildLedZones) checks if a zone's bits are all set
  - [x] `sync()` — (inside buildLedZones) refreshes chip's visual on state
  - [x] `buildForm(container, spec, onChange)` — builds full param form, wires enable_when polling
  - [x] `collect(spec, controls)` — reads current values from built controls

### `_rmk_ArduinoSide/_rmk_LEDsTools_HTA/.res/data.js`
- [x] **File Status: Finished** — full JSDoc headers + file header + section comments added
  - [x] `hexb(n, width)` — formats number as zero-padded hex string
  - [x] `repeatChar(ch, n)` — repeats a character n times
  - [x] `byteStr(bytes)` — converts byte array to JS byte-string
  - [x] `hexColorToRgb(hex)` — parses hex color string to RGB array
  - [x] `ledMaskToBytes(maskStr)` — packs 61-char selection string into 8-byte bitmask
  - [x] `categoryMeta(section)` — looks up category title/color/badge/icon
  - [x] `categoryColorHex(name)` — maps named color to hex value
  - [x] `buildNoPayload()` — returns empty payload string

### `_rmk_ArduinoSide/_rmk_LEDsTools_HTA/.res/net.js`
- [x] **File Status: Finished** — full JSDoc headers + file header + line-by-line comments added
  - [x] `debugLog(msg)` — appends timestamped line to client debug log file
  - [x] `computeBaseDir()` — derives HTA's own folder from location.href
  - [x] `q(s)` — quotes a string for Win32 command-line use
  - [x] `newXhr()` — creates an XMLHTTP object (ActiveX or native)
  - [x] `probeRelay()` — checks relay health, triggers auto-launch if down
  - [x] `findPythonExe()` — locates real python.exe under LOCALAPPDATA
  - [x] `tryLaunchRelay()` — hidden-launches the relay process once
  - [x] `shutdownRelay()` — POSTs /shutdown to relay on window unload
  - [x] `relayPost(path, hex, timeoutMs, ip, port)` — synchronous POST to relay, parses envelope
  - [x] `hexToStr(hex)` — decodes hex string as UTF-8 text
  - [x] `hex2(b)` — formats byte as 2-digit hex
  - [x] `strToHex(s)` — encodes byte-string as hex
  - [x] `parseEnvelope(body)` — parses relay's OK/TIMEOUT/ERROR text envelope
  - [x] `relayUnavailable()` — builds a synthetic ERROR result
  - [x] `sendUdp(ip, port, payload, timeoutMs, cb)` — sends UDP payload via relay
  - [x] `sendTcp(ip, port, payload, timeoutMs, cb)` — sends TCP payload via relay
  - [x] `opControlPost(path, cb)` — POSTs a compile/flash/monitor control call
  - [x] `opCompile(device, cb)` — starts a compile job via relay
  - [x] `opFlash(device, cb)` — starts a flash job via relay
  - [x] `opStop(cb)` — requests stop of running compile/flash job
  - [x] `monitorConnect(kind, cb)` — connects a live serial/telnet monitor
  - [x] `monitorDisconnect(kind, cb)` — disconnects a live monitor
  - [x] `opOutput(since, cb)` — polls compile job output via XHR (unused in timers)
  - [x] `parseOpOutput(body)` — parses /op/output response envelope
  - [x] `opStatusFromFile()` — reads compiler status from %TEMP% file (timer-safe)
  - [x] `parseCompilerStatusFile(body)` — parses on-disk compiler status text
  - [x] `monitorStatusFromFile()` — reads monitor status from %TEMP% file
  - [x] `parseMonitorStatusFile(body)` — parses on-disk monitor status text
  - [x] `readBlock(connectedFlag)` — (inside parseMonitorStatusFile) parses one serial/telnet block
  - [x] `writeTextFile(path, text)` — writes Unicode text file
  - [x] `ensureFolder(path)` — creates folder if missing
  - [x] `openInNotepad(path)` — opens a file in Notepad

### `_rmk_ArduinoSide/_rmk_LEDsTools_HTA/.res/protocol.js`
- [x] **File Status: Finished** — full JSDoc headers + file header + line-by-line comments added
  - [x] `repeatChar(ch, n)` — repeats a character n times
  - [x] `pad2(n)` — zero-pads number to 2 digits
  - [x] `nowStamp()` — formats current date/time as string
  - [x] `fmtDurationMin(total)` — formats minutes as "Xh Ym"
  - [x] `stripConnectBanner(text)` — strips Telnet connect banner from reply text
  - [x] `hex2(b)` — formats byte as 2-digit uppercase hex
  - [x] `toHex(byteStr)` — converts byte-string to hex string
  - [x] `pascal(name)` — converts GENERATED_NAME to PascalCase for Proto lookup
  - [x] `nextSeq()` — returns next wrapping sequence number
  - [x] `subscribeLog(fn)` — registers a log line listener
  - [x] `logAppend(tag, cls, text)` — appends a timestamped log line, notifies listeners
  - [x] `logSys(text)` — appends a SYS-tagged log line
  - [x] `saveLog()` — writes full log to a file and opens it
  - [x] `startKeepAlive(activeDeviceKeyFn, onTick)` — starts periodic keep-alive sends
  - [x] `tick()` — (inside startKeepAlive) sends one keep-alive frame
  - [x] `stopKeepAlive()` — clears the keep-alive interval
  - [x] `buildFrame(opcode, seqNum, flags, payload)` — builds a binary v1 frame with CRC8
  - [x] `parseFrame(data)` — validates and parses a received frame
  - [x] `decodePayload(opcode, payload)` — decodes payload via generated unpack functions
  - [x] `fieldToStr(v)` — formats a decoded field value for display
  - [x] `describeFrame(parsed)` — builds a human-readable frame description
  - [x] `send(deviceKey, spec, payload, sentVals, cb)` — sends a command over UDP/TCP and classifies the reply

### `_rmk_ArduinoSide/_rmk_LEDsTools_HTA/.res/protocol_opcodes.js`
- [x] **File Status: Finished** — full JSDoc headers + file header + line-by-line comments added (generated file, hand-commented post-generation)
  - [x] `crc8(bytes)` — computes Dallas/Maxim CRC8 over byte-string
  - [x] `pack*`/`unpack*` pairs for the same 34 generated payload types as [Project C](#project-c--shared-protocol)'s `protocol_opcodes.cpp` (68 functions total: `packAck`/`unpackAck`, `packHello`/`unpackHello`, `packDiagHealth`/`unpackDiagHealth`, `packLedSetColor`/`unpackLedSetColor`, `packLedSetDualColor`/`unpackLedSetDualColor`, `packLedSetSelection`/`unpackLedSetSelection`, `packLedSetBrightness`/`unpackLedSetBrightness`, `packTelemDualColor`/`unpackTelemDualColor`, `packTelemMaxBrightness`/`unpackTelemMaxBrightness`, `packTelemEnable`/`unpackTelemEnable`, `packSettingsReadOne`/`unpackSettingsReadOne`, `packTelemSettingsFull`/`unpackTelemSettingsFull`, `packTelemSettingsOne`/`unpackTelemSettingsOne`, `packTelemSaveResult`/`unpackTelemSaveResult`, `packTelemStatus`/`unpackTelemStatus`, `packTelemClimate`/`unpackTelemClimate`, `packTelemLux`/`unpackTelemLux`, `packTelemLink`/`unpackTelemLink`, `packTelemFaults`/`unpackTelemFaults`, `packTelemTestMode`/`unpackTelemTestMode`, `packTelemDeviceId`/`unpackTelemDeviceId`, `packTelemDebugFlags`/`unpackTelemDebugFlags`, `packTelemWidgetStatus`/`unpackTelemWidgetStatus`, `packSetAmbientMode`/`unpackSetAmbientMode`, `packSetTestMode`/`unpackSetTestMode`, `packSetTestDiffuser`/`unpackSetTestDiffuser`, `packSetTestLux`/`unpackSetTestLux`, `packSetTelnetEnable`/`unpackSetTelnetEnable`, `packSetTelnetVerbosity`/`unpackSetTelnetVerbosity`, `packSetDebugFlags`/`unpackSetDebugFlags`, `packSetTestFaults`/`unpackSetTestFaults`, `packDiffuserStatusQuery`/`unpackDiffuserStatusQuery`, `packDiffuserHistoryRemove`/`unpackDiffuserHistoryRemove`, `packDiffuserParfumStart`/`unpackDiffuserParfumStart`, `packTelemDiffuserStatus`/`unpackTelemDiffuserStatus`, `packTelemDiffuserUsage`/`unpackTelemDiffuserUsage`, `packTelemParfumRemaining`/`unpackTelemParfumRemaining`)

### `_rmk_ArduinoSide/_rmk_LEDsTools_HTA/.res/result-view.js`
- [x] **File Status: Finished** — full JSDoc headers + file header + line-by-line comments added
  - [x] `el(tag, cls, text)` — creates a DOM element with class/text
  - [x] `clear(node)` — removes all children of a node
  - [x] `ackBanner(container, kind)` — renders the ack-result banner
  - [x] `swatches(container, pairs)` — renders a row of color swatches
  - [x] `eeByIdx()` — builds/caches EE_SETTINGS_TABLE lookup by index
  - [x] `formatSettingTag(idx, val)` — formats a settings value's display tag
  - [x] `settingsTable(container, valuesByteStr)` — renders full EEPROM settings table
  - [x] `parseColorSync(payload)` — parses TELEM_COLOR_SYNC FILL/SETN records
  - [x] `b(i)` — (inside parseColorSync) reads byte at index
  - [x] `setnEntryLabel(idx)` — labels a SETN LED index (HB-L/HB-R/L#)
  - [x] `zoneForIndex(idx)` — maps LED index to its zone name
  - [x] `colorSyncView(container, payload)` — renders color-sync swatches grouped by zone
  - [x] `parseDiffuserHistory(payload)` — parses refill history minutes array
  - [x] `diffuserHistoryView(container, payload)` — renders refill history list
  - [x] `diffuserStatusView(container, fields)` — renders diffuser status grid
  - [x] `consoleView(container, text)` — renders raw console text with basic structure
  - [x] `wifiBarCount(mag)` — converts RSSI magnitude to bar count
  - [x] `wifiBarsText(mag)` — formats RSSI as dBm + bar glyphs
  - [x] `faultMaskText(mask)` — formats fault bitmask as names
  - [x] `formatFieldValue(opcodeName, key, val)` — formats a generic decoded field for display
  - [x] `entryCard(entry)` — renders one decoded reply entry as a card
  - [x] `entryCards(container, entries)` — renders a list of entry cards
  - [x] `formatLogText(text)` — highlights bracketed status words in LOG text
  - [x] `isAllLog(entries)` — checks if every entry is a LOG opcode
  - [x] `logEntryRow(f)` — renders one LOG entry's row/section/gap
  - [x] `logDumpView(container, entries)` — renders a full LOG dump
  - [x] `render(container, spec, sendResult, sentVals)` — top-level result renderer dispatch

### `_rmk_ArduinoSide/_rmk_LEDsTools_HTA/.res/ui.js`
- [x] **File Status: Finished** — full JSDoc headers + file header + line-by-line comments added
  - [x] `$(id)` — getElementById shorthand
  - [x] `el(tag, cls, text)` — creates a DOM element with class/text
  - [x] `clear(n)` — removes all children of a node
  - [x] `addClass(e, c)` — adds a CSS class (IE11-safe)
  - [x] `removeClass(e, c)` — removes a CSS class (IE11-safe)
  - [x] `hasClass(e, c)` — checks for a CSS class
  - [x] `hexToRgba(hex, alpha)` — converts hex color to rgba() string
  - [x] `boot()` — wires all event listeners and starts polling/initial state
  - [x] `adoptStaleFileState()` — adopts an already-running relay's file cursors on startup
  - [x] `recordActivityLine(line)` — records a line into activity history/badge
  - [x] `resizeDashboardConsole()` — recomputes console box height to fill window
  - [x] `updateBadge()` — updates unread activity badge display
  - [x] `switchDevice(key)` — switches active device and re-renders UI
  - [x] `autoConnect(key)` — auto-fires a status query on device switch
  - [x] `toggleKeepAlive()` — toggles keep-alive ping on/off
  - [x] `absorbEntries(deviceKey, entries)` — folds decoded TELEM frames into lastKnown state
  - [x] `dash(v)` — returns em-dash for null values
  - [x] `renderHero()` — renders the hero status/action panel
  - [x] `buildHeroCompilerColumn(deviceKey)` — builds hero's compiler status/controls column
  - [x] `compilerPollTick()` — interval tick driving compiler/monitor polling
  - [x] `startCompiler(kind)` — starts a compile or flash job via relay
  - [x] `stopCompiler()` — requests stop of the running compiler job
  - [x] `pollCompiler()` — polls compiler status file and updates UI
  - [x] `finishCompilerJob(deviceKey, label)` — reverts compiler state to idle
  - [x] `pad2(n)` — zero-pads number to 2 digits
  - [x] `hhmmss()` — formats current time as HH:MM:SS
  - [x] `appendCompilerLine(kind, message)` — appends a compiler output line to console
  - [x] `monitorButtonEl(kind)` — returns serial/telnet monitor button element
  - [x] `renderMonitorButtons()` — renders monitor connect/disconnect button states
  - [x] `toggleMonitor(kind)` — connects/disconnects a live monitor
  - [x] `pollMonitor()` — polls monitor status file and updates UI
  - [x] `splitHighlight(segments, pattern)` — splits text segments by a highlight pattern
  - [x] `highlightTokens(text)` — applies all highlight patterns to text
  - [x] `appendHighlighted(host, text)` — appends syntax-highlighted text spans
  - [x] `appendMonitorLine(kind, message)` — appends a live monitor line to console
  - [x] `addAction(container, label, fn, cls)` — creates and appends an action button
  - [x] `findSpec(id)` — looks up a command spec by id in active device's table
  - [x] `fire(spec, payload, vals)` — sends a command spec and absorbs the result
  - [x] `renderQuickTestRow()` — renders quick-test-mode button row
  - [x] `renderTileGrid()` — renders category tile grid
  - [x] `openSheet(title, specs, colorHex, icon)` — opens the command-list bottom sheet
  - [x] `closeSheet()` — closes the bottom sheet
  - [x] `openDebugFlagsSheet(specs)` — opens the grouped Log flags sheet
  - [x] `setLocked(v)` — (inside openDebugFlagsSheet) locks/unlocks segmented controls
  - [x] `showBanner(kind, text)` — (inside openDebugFlagsSheet) updates status banner
  - [x] `refreshAll()` — (inside openDebugFlagsSheet) re-renders rows from lastKnown masks
  - [x] `renderSegState(segs, segState, hex)` — highlights active Off/Normal/Verbose segment
  - [x] `openQuickCommands()` — opens quick-commands panel
  - [x] `closeQuickCommands()` — closes quick-commands panel
  - [x] `buildCommandBody(host, spec)` — builds a command's expanded form/send UI
  - [x] `updatePreview()` — (inside buildCommandBody) updates hex payload preview
  - [x] `doSend(spec, deviceKey, payload, vals, chip, resultBox)` — sends a command and renders its result
  - [x] `buildTvBanners(host, spec, deviceKey)` — builds the TV banner test panel
  - [x] `buildDiffuserHistory(host, spec, deviceKey)` — builds refill-history manager panel
  - [x] `fetchAndRender()` — (inside buildDiffuserHistory) fetches and renders history rows
  - [x] `renderRows(minutes)` — (inside buildDiffuserHistory) renders history row list
  - [x] `buildSettingsWrite(host, spec, deviceKey)` — builds write-one-setting panel
  - [x] `currentIdx()` — (inside buildSettingsWrite) returns selected setting index
  - [x] `formatCur(idx, val)` — (inside buildSettingsWrite) formats current on-device value
  - [x] `rebuildValueControl(initial)` — (inside buildSettingsWrite) rebuilds value input control
  - [x] `updatePv()` — (inside buildSettingsWrite) updates payload preview text
  - [x] `fetchCurrent()` — (inside buildSettingsWrite) reads current value from device
  - [x] `openActivity()` — opens the activity panel
  - [x] `closeActivity()` — closes the activity panel
  - [x] `renderActivityLog()` — renders full activity line history
  - [x] `isNearBottom(host)` — checks if scroll position is near bottom
  - [x] `appendLogLineTo(host, line)` — appends one log line element, auto-scrolls
  - [x] `appendActivityLine(line)` — appends a line to the activity panel
  - [x] `renderDashboardConsole()` — resets dashboard console to empty state
  - [x] `renderRawTransport()` — populates raw-send transport/opcode dropdowns
  - [x] `hexToByteStr(hex)` — converts hex string to byte-string
  - [x] `sendRaw()` — sends the raw hex payload box's contents

### `_rmk_ArduinoSide/_rmk_LEDsTools_HTA/.res/compiler.py`
- [x] **File Status: Finished** — full docstring headers + file header + line-by-line comments added (mirrors Project E's already-commented copy)
  - [x] Same class/method set as [Project E](#project-e--compiler--flash-console)'s `.res/compiler.py` (local copy) — `ArduinoCompiler.__init__`, `_check_installed_cores`, `stop`, `_ensure_core_installed`, `compile`, `flash`, `_find_esp8266_espota_tools`, `_compute_binary_path`, `flash_ota`, `_flash_ota_attempt` (+ nested `_capturing_callback`), `_stream_process` (+ nested `reader`), `_run_command`, `check_arduino_cli`

### `_rmk_ArduinoSide/_rmk_LEDsTools_HTA/.res/network.py`
- [x] **File Status: Finished** — full docstring headers + file header + line-by-line comments added
  - [x] `SerialConnection.__init__(self, port, baudrate=115200, timeout=1)` — initializes serial connection state
  - [x] `SerialConnection.connect(self)` — opens the serial port and starts receive thread
  - [x] `SerialConnection.disconnect(self)` — stops receive thread and closes port
  - [x] `SerialConnection._receive_loop(self)` — background thread reading/decoding/queuing lines
  - [x] `SerialConnection.get_data(self)` — drains queued received lines
  - [x] `SerialConnection.is_connected(self)` — checks if port is open

### `_rmk_ArduinoSide/_rmk_LEDsTools_HTA/.res/ledstools_console.py`
- [x] **File Status: Finished** — full Doxygen/Google-docstring headers + per-line comments added throughout (module docstring, CompileJob, Protocol, Console, ConsolePool, TelnetLink, MonitorManager, RelayHandler, watchdog, relay, REPL, main)
  - [x] `_debug_log(msg)` — appends timestamped line to server debug log file
  - [x] `_default_arduino_cli_path()` — resolves arduino-cli.exe path with IDE fallback
  - [x] `_load_ota_password()` — reads OTA password from WiFiCredentials.h
  - [x] `_first_serial_port()` — auto-detects first available serial port
  - [x] `_compile_then_flash_serial(compiler, sketch_path, fqbn, port, monitor, cb)` — compiles then flashes over serial, suspending monitor
  - [x] `_compile_then_flash_ota(compiler, sketch_path, fqbn, ip, ota_port, password, monitor, cb)` — compiles then flashes via WiFi OTA
  - [x] `CompileJob.__init__(self, compiler)` — initializes job buffer/state
  - [x] `CompileJob.start(self, op_kind, device, fn)` — starts a background compile/flash job
  - [x] `callback(status, message)` — (inside CompileJob.start) records job progress/lines
  - [x] `runner()` — (inside CompileJob.start) background thread running the job function
  - [x] `CompileJob._write_status_file(self)` — atomically writes job status to disk
  - [x] `CompileJob.stop(self)` — best-effort stop of running job, retries in background
  - [x] `CompileJob._retry_stop(self)` — background retry loop for stopping a job
  - [x] `CompileJob.snapshot(self, since)` — returns job state + new lines since a seq cursor
  - [x] `crc8(data)` — computes Dallas/Maxim CRC8 over bytes
  - [x] `Protocol.__init__(self, path)` — loads protocol_table.json into lookup dicts
  - [x] `Protocol.cmd_names(self)` — returns sorted list of command opcode names
  - [x] `pack_field(ftype, len_, token)` — encodes one CLI token into wire bytes
  - [x] `build_command(proto, seq, name, args)` — builds a full frame for a named opcode + args
  - [x] `Console.__init__(self, proto, ip, port)` — opens/binds UDP socket, initializes state
  - [x] `Console.start(self)` — starts the receive thread
  - [x] `Console.stop(self)` — stops receiving and closes socket
  - [x] `Console._next_seq(self)` — returns next wrapping sequence number
  - [x] `Console._ts(self)` — formats elapsed time since start
  - [x] `Console.send(self, name, args)` — builds and sends a named command frame
  - [x] `Console.send_raw(self, hex_str)` — sends an already-built hex frame
  - [x] `Console._read_loop(self)` — background thread receiving/logging/dispatching frames
  - [x] `Console.capture_window(self, payload_bytes, timeout_ms, idle_ms=80)` — sends payload, collects replies with idle-based early exit
  - [x] `Console._handle_frame(self, data)` — validates and prints one received frame
  - [x] `Console._decode_fields(fields, payload)` — decodes payload fields for console printing (static)
  - [x] `ConsolePool.__init__(self, proto)` — initializes per-target console map
  - [x] `ConsolePool.get(self, ip, port)` — gets/creates the persistent Console for a target
  - [x] `TelnetLink.__init__(self, ip, port)` — initializes telnet link state
  - [x] `TelnetLink._ensure_connected(self)` — lazily opens the TCP connection and reader thread
  - [x] `TelnetLink._reconnect(self)` — drops and clears the current connection
  - [x] `TelnetLink._read_loop(self)` — background thread reading/buffering telnet data, ping/pong
  - [x] `TelnetLink.send_line(self, payload_bytes, idle_timeout_ms, max_timeout_ms=None)` — sends a line, collects reply with idle timeout
  - [x] `TelnetLink.is_connected(self)` — checks if socket is open
  - [x] `TelnetLink.ever_received(self)` — checks if any byte has arrived on current connection
  - [x] `TelnetLink.connect(self)` — public wrapper to connect
  - [x] `TelnetLink.disconnect(self)` — public wrapper to disconnect
  - [x] `TelnetLink.read_new(self, cursor)` — returns new buffered bytes since a cursor
  - [x] `MonitorManager.__init__(self, telnet_link)` — initializes serial/telnet monitor state
  - [x] `MonitorManager.is_serial_connected(self)` — checks serial connection state
  - [x] `MonitorManager.connect_serial(self, port=None)` — connects the serial monitor
  - [x] `MonitorManager.disconnect_serial(self)` — disconnects the serial monitor
  - [x] `MonitorManager._serial_poll_loop(self, conn)` — background thread buffering serial lines
  - [x] `MonitorManager.is_telnet_connected(self)` — checks telnet connection state
  - [x] `MonitorManager.connect_telnet(self)` — connects the telnet monitor
  - [x] `MonitorManager.disconnect_telnet(self)` — disconnects the telnet monitor
  - [x] `MonitorManager._telnet_poll_loop(self)` — background thread buffering telnet lines, retry on flaky accept
  - [x] `MonitorManager.suspend_for_flash(self, device, cb)` — drops monitor connection before a flash
  - [x] `MonitorManager.resume_after_flash(self, resume_info, cb)` — schedules reconnect after a flash
  - [x] `MonitorManager._resume_retry(self, kind, arg, cb)` — background retry loop reconnecting a monitor
  - [x] `MonitorManager._write_status_file(self)` — atomically writes monitor status to disk
  - [x] `RelayHandler._envelope(self, code, status, replies=None, message=None)` — writes OK/TIMEOUT/ERROR hex envelope response
  - [x] `RelayHandler._query_param(self, name, default=None)` — reads a URL query parameter
  - [x] `RelayHandler._read_body_hex(self)` — reads and hex-decodes the POST body
  - [x] `RelayHandler._job_envelope(self, code, status, message)` — writes job-control status/message response
  - [x] `RelayHandler.do_GET(self)` — routes GET requests (/health, /op/output)
  - [x] `RelayHandler.do_POST(self)` — routes POST requests to handler methods
  - [x] `RelayHandler._handle_udp(self)` — handles /udp send-and-capture request
  - [x] `RelayHandler._handle_tcp(self)` — handles /tcp send-line request
  - [x] `RelayHandler._handle_shutdown(self)` — handles /shutdown, stops the server
  - [x] `RelayHandler._handle_op_start(self, kind)` — handles /op/compile or /op/flash start request
  - [x] `RelayHandler._handle_op_stop(self)` — handles /op/stop request
  - [x] `RelayHandler._handle_monitor(self, kind, action)` — handles monitor connect/disconnect requests
  - [x] `RelayHandler._handle_op_output(self)` — handles /op/output polling request
  - [x] `RelayHandler.log_message(self, fmt, *args)` — suppresses default HTTP server logging
  - [x] `_watchdog_loop(server)` — background thread shutting down relay if mshta.exe is gone
  - [x] `run_relay(pool, telnet, host, port, default_ip, default_port)` — sets up and runs the HTTP relay server
  - [x] `print_help(proto, name=None)` — prints command list or one command's fields
  - [x] `dispatch_line(console, proto, line)` — parses and executes one REPL/script command line
  - [x] `main()` — CLI entry point, argument parsing, REPL/relay/script dispatch

### `_rmk_ArduinoSide/_rmk_LEDsTools_HTA/.res/udp_send.ps1`
- [x] **File Status: Finished** — comment-based help + file header + line-by-line comments added
  - [x] `Decode-Hex([string]$hex)` — decodes a hex string into a byte array
  - [x] `Write-Result([string[]]$lines)` — atomically writes result lines to the output file

### `_rmk_ArduinoSide/_rmk_LEDsTools_HTA/.res/tcp_send.ps1`
- [x] **File Status: Finished** — comment-based help + file header + line-by-line comments added
  - [x] `Decode-Hex([string]$hex)` — decodes a hex string into a byte array
  - [x] `Write-Result([string[]]$lines)` — atomically writes result lines to the output file

## Project F — Diffuser Firmware

### `_rmk_ArduinoSide/_rmk_Diffuser/_rmk_Diffuser.ino`
- [x] **File Status: Finished** — file header + Doxygen headers + per-line comments added
  - [x] `void setup()` — init pins, WiFi, OTA, buzzer baseline, EEPROM, timers
  - [x] `void loop()` — main loop: ticks all subsystem state machines

### `_rmk_ArduinoSide/_rmk_Diffuser/_rmk_Diffuser_DEF.h`
- [x] **File Status: Finished** — file header + per-line comments added
  - [x] (no function definitions — compile-time constants/macros/string tables only)

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Types.h`
- [x] **File Status: Finished** — file header + per-line comments added
  - [x] (no function definitions — structs/enums only)

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Log.h`
- [x] **File Status: Finished** — file header + per-line comments added
  - [x] (declarations only — all defined in Log.cpp, see below)

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Log.cpp`
- [x] **File Status: Finished** — file header + Doxygen headers + per-line comments added
  - [x] `void dbgPrintln(const char *s)` — write string plus newline to sinks
  - [x] `void cmdDebugInfo()` — print full state dump (network/diffuser/strip/usage)
  - [x] `void cmdHelp()` — print console command list
  - [x] `void cmdQuickStatus()` — print short power/mode/parfum/strip summary
  - [x] `void dbgPrintf(const char *fmt, ...)` — printf-style wrapper over dbgWrite
  - [x] `void dbgWrite(const char *buf)` — write buffer to Serial and Telnet
  - [x] `char* formatMSG(const char *fmt, ...)` — lightweight custom printf formatter (%s/%d/%X/%T/%F/%l)
  - [x] `static bool looksLikeProblem(const char *msg)` — detect error-like keywords in message
  - [x] `void logMsg(const char *tag, const char *fmt, ...)` — tagged, level-inferred log line
  - [x] `void telnetWrite(const char *buf)` — write buffer to Telnet client, LF to CRLF
  - [x] `const char* uptimeStr(unsigned long ms)` — format ms as "Dd HHh MMm SSs"

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Strip.h`
- [x] **File Status: Finished** — file header + per-line comments added
  - [x] (declarations only — all defined in Strip.cpp, see below)

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Strip.cpp`
- [x] **File Status: Finished** — file header + Doxygen headers + per-line comments added
  - [x] `static inline StripColor scaleColor(const StripColor &base, uint8_t scale)` — scale RGB channels by factor/255
  - [x] `static inline StripColor applyBrightness(const StripColor &base)` — hue-preserving gamma-corrected brightness scale
  - [x] `static inline uint8_t centreDistance(uint8_t i)` — LED index distance from strip centre
  - [x] `static void fireArmStep(uint8_t *heat, uint8_t armLen)` — advance one fire-effect heat array frame
  - [x] `static inline StripColor heatColor(uint8_t heat)` — map heat value to fire palette colour
  - [x] `static inline void stripDecayAll(uint8_t factor)` — scale down all target LED colours
  - [x] `static void stripSetTargetAll(uint8_t r, uint8_t g, uint8_t b)` — set all LED targets to one colour
  - [x] `static void stripSetTargetDual(uint8_t r1, uint8_t g1, uint8_t b1, uint8_t r2, uint8_t g2, uint8_t b2)` — set targets, half/half dual colour
  - [x] `static inline uint8_t stripDynamicInc(int distance)` — compute distance-proportional fade step size
  - [x] `static bool stripStepColorProportional(StripColor &cur, const StripColor &tgt)` — step one LED toward target colour
  - [x] `static void stripWheel(uint8_t h, uint8_t &r, uint8_t &g, uint8_t &b)` — hue-to-RGB colour wheel conversion
  - [x] `static inline uint8_t triWave(uint8_t phase)` — triangle waveform for pulse/fade effects
  - [x] `static void stripOowChaseFrame()` — advance out-of-water single-LED chase frame
  - [x] `static void stripParfumBreatheFrame()` — advance parfum breathing fill/drain frame
  - [x] `static void stripEffectFrame()` — dispatch and render one frame of active animated effect (0-7)
  - [x] `void applyDnPayload(const DnPayload &p)` — apply turn-on payload (colours/effect/brightness/speed) to strip
  - [x] `const char* effectName(uint8_t ee)` — look up effect name string by index
  - [x] `void startOowAlert()` — activate blue out-of-water chase alert
  - [x] `void startParfumBreathe()` — activate parfum random-colour breathing cue
  - [x] `void stripApplyDual(uint8_t r1, uint8_t g1, uint8_t b1, uint8_t r2, uint8_t g2, uint8_t b2)` — set strip to dual static colour mode
  - [x] `void stripApplyEffectNext()` — advance to next animated effect
  - [x] `void stripApplyEffectSet(uint8_t n)` — set specific effect index (0=static)
  - [x] `void stripApplyStatic(uint8_t r, uint8_t g, uint8_t b)` — set strip to solid static colour
  - [x] `void stripOff()` — turn strip fully off
  - [x] `uint8_t stripStatusCode()` — encode current strip mode/effect as status code
  - [x] `const char* stripStatusName(uint8_t code)` — decode status code to display name
  - [x] `void tickStripEffect()` — timed tick driving animated effect frames
  - [x] `void tickStripFade()` — timed tick fading current colours toward targets
  - [x] `void tickStripOowChase()` — timed tick driving out-of-water chase
  - [x] `void tickStripParfumBreathe()` — timed tick driving parfum breathe effect
  - [x] `void tickStripWifiCue()` — timed tick driving WiFi-connecting rainbow cue

### `_rmk_ArduinoSide/_rmk_Diffuser/src/ModeButton.h`
- [x] **File Status: Finished** — file header + per-line comments added
  - [x] (declarations only — all defined in ModeButton.cpp, see below)

### `_rmk_ArduinoSide/_rmk_Diffuser/src/ModeButton.cpp`
- [x] **File Status: Finished** — file header + Doxygen headers + per-line comments added
  - [x] `void applyModeAdvance()` — advance virtual mode one step (power on/increment/shutdown)
  - [x] `void applyModeTargetAdvance()` — advance mode then continue toward target
  - [x] `void applyShutdown()` — set powered-off state, blank strip unless passing through
  - [x] `void clearPendingStatusReply()` — clear deferred UDP status-reply flag
  - [x] `bool cmdDiffuserOn(uint8_t m, const DnPayload &p, bool isWaterRetry)` — apply strip payload and drive mode to target
  - [x] `bool cmdModeTarget(uint8_t t)` — request mode change/shutdown, start button-press sequence
  - [x] `void continueModeTarget()` — press button or finish once target mode reached
  - [x] `const char* modeName(uint8_t m)` — look up mode display name by index
  - [x] `void pulseModeRaw(unsigned long dur)` — drive MODE pin low for given duration
  - [x] `void pulseModeShort()` — drive MODE pin low for short (normal) press
  - [x] `void sendPendingStatusReply(UdpStatusReplyMode mode)` — send deferred status reply if mode matches
  - [x] `void tickModeTimeout()` — detect pending mode-press buzzer-confirm timeout
  - [x] `void tickPinRelease()` — release MODE pin back to input after hold duration

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Buzzer.h`
- [x] **File Status: Finished** — file header + per-line comments added
  - [x] (declarations only — all defined in Buzzer.cpp, see below)

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Buzzer.cpp`
- [x] **File Status: Finished** — file header + Doxygen headers + per-line comments added
  - [x] `void buzzerFinalizeBurst()` — dispatch completed beep burst (1=confirm, >1=shutdown)
  - [x] `void tickBuzzer()` — sample buzzer ADC, detect tone envelope and bursts

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Usage.h`
- [x] **File Status: Finished** — file header + per-line comments added
  - [x] (declarations only — all defined in Usage.cpp, see below)

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Usage.cpp`
- [x] **File Status: Finished** — file header + Doxygen headers + per-line comments added
  - [x] `static uint16_t crc16(uint16_t crc, uint8_t b)` — CRC16-CCITT accumulate one byte
  - [x] `static uint16_t computeEepromCrc()` — compute CRC16 over persisted EEPROM block
  - [x] `uint32_t averageRefillCycleSec()` — average duration across refill history entries
  - [x] `float dutyCycleForMode(uint8_t mode)` — look up mode's duty-cycle weighting factor
  - [x] `void finalizeRefillCycle()` — push completed cycle into history, reset accumulator, save
  - [x] `bool removeHistoryEntryAt(uint8_t oneBasedIndex)` — delete one refill-history entry, shift rest
  - [x] `void loadUsageFromEeprom()` — load/validate persisted usage state via schema+CRC check
  - [x] `void saveUsageToEeprom(bool includeHistory)` — write usage state, schema version, CRC to EEPROM
  - [x] `void tickUsageAccum()` — accumulate mode-weighted usage time, periodic EEPROM checkpoint

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Parfum.h`
- [x] **File Status: Finished** — file header + per-line comments added
  - [x] (declarations only — all defined in Parfum.cpp, see below)

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Parfum.cpp`
- [x] **File Status: Finished** — file header + Doxygen headers + per-line comments added
  - [x] `uint16_t parfumRemainingMin()` — compute minutes remaining in active parfum window
  - [x] `bool parfumStart(uint16_t minutes, uint8_t mode)` — start timed insist-dispense window
  - [x] `bool parfumStop(const char *reason, bool naturalExpiry)` — stop parfum, apply queued/prior mode or shut down
  - [x] `void tickParfum()` — check timer expiry, trigger natural stop

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Diag.h`
- [x] **File Status: Finished** — file header + per-line comments added
  - [x] (declarations only — all defined in Diag.cpp, see below)

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Diag.cpp`
- [x] **File Status: Finished** — file header + Doxygen headers + per-line comments added
  - [x] `static void diagLine(const char *fmt, ...)` — format line, send to log and Link A telemetry
  - [x] `void health()` — send one-shot subsystem health summary
  - [x] `void parfumTrace()` — send detailed parfum state trace

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Wifi.h`
- [x] **File Status: Finished** — file header + per-line comments added
  - [x] (declarations only — all defined in Wifi.cpp, see below)

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Wifi.cpp`
- [x] **File Status: Finished** — file header + Doxygen headers + per-line comments added
  - [x] `static void beginWifiConnect()` — start WiFi.begin(), enter connecting/cue state
  - [x] `static void startWifiSequence()` — begin post-connect MODE-stepping calibration sequence
  - [x] `void connectWiFi()` — blocking WiFi connect with timeout during setup
  - [x] `void finishWifiConnect()` — start Telnet/UDP, trigger calibration on cold boot
  - [x] `void setupOTA()` — configure and start ArduinoOTA with callbacks
  - [x] `void tickLed()` — blink/solid status LED based on WiFi connection state
  - [x] `void tickWifi()` — detect WiFi loss, restart connect
  - [x] `void tickWifiConnecting()` — poll non-blocking connect progress, finish when connected
  - [x] `void tickWifiSequence()` — step MODE button through calibration presses
  - [x] `bool wifiSequenceActive()` — report whether calibration sequence is in progress

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Telnet.h`
- [x] **File Status: Finished** — file header + per-line comments added
  - [x] (declarations only — all defined in Telnet.cpp, see below)

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Telnet.cpp`
- [x] **File Status: Finished** — file header + Doxygen headers + per-line comments added
  - [x] `static bool parseCmd(const String &s, char prefix, uint8_t maxVal, uint8_t &out)` — parse "PrefixNN" numeric console command
  - [x] `void handleCmd(String s)` — parse and dispatch one console command line
  - [x] `void tickTelnet()` — accept Telnet client, read/dispatch incoming lines

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Test.h`
- [x] **File Status: Finished** — file header + per-line comments added
  - [x] (declaration only, DIF_TEST_MODE builds — defined in Test.cpp, see below)

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Test.cpp`
- [x] **File Status: Finished** — file header + Doxygen headers + per-line comments added
  - [x] `static bool modeSettled()` — report whether mode-target/pending state has settled
  - [x] `static void pump(unsigned long ms, bool (*settled)())` — run tick loop until timeout or settled
  - [x] `static void step(const char *label, const char *cmd, unsigned long settleMs, bool (*settled)())` — run one console-command test step
  - [x] `static void stepOpcode(const char *label, uint8_t opcode, const uint8_t *payload, size_t len, unsigned long settleMs, bool (*settled)())` — run one Link A opcode test step
  - [x] `void runSelfTest()` — sweep every console command and opcode as self-test

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Globals.h`
- [x] **File Status: Finished** — file header + per-line comments added
  - [x] (no function definitions — extern global state declarations and vlogMsg macro only)

### `_rmk_ArduinoSide/_rmk_Diffuser/src/Globals.cpp`
- [x] **File Status: Finished** — file header + per-line comments added
  - [x] (no function definitions — global state variable definitions/initializers only)

### `_rmk_ArduinoSide/_rmk_Diffuser/src/ProtoLink.h`
- [x] **File Status: Finished** — file header + per-line comments added
  - [x] (declarations only — all defined in ProtoLink.cpp, see below)

### `_rmk_ArduinoSide/_rmk_Diffuser/src/ProtoLink.cpp`
- [x] **File Status: Finished** — file header + Doxygen headers + per-line comments added
  - [x] `static void sendFrame(Opcode opcode, uint8_t seq, uint8_t flags, const uint8_t *payload, size_t payloadLen)` — build and send one Link A UDP frame
  - [x] `static void sendTelemetry(Opcode opcode, const uint8_t *payload, size_t payloadLen)` — send frame flagged as telemetry
  - [x] `static void sendAck(uint8_t seq, uint8_t result)` — send ACK frame with result code
  - [x] `void sendLog(uint8_t level, const char *text)` — send LOG telemetry frame with text
  - [x] `void cmdStatusQuery(bool silent)` — build and send diffuser status telemetry reply
  - [x] `static void cmdHistoryQuery()` — build and send refill-history telemetry reply
  - [x] `static void handleTurnOn(const uint8_t *payload, size_t len)` — parse/validate turn-on payload, apply or queue
  - [x] `static void dispatch(uint8_t opcode, const uint8_t *payload, size_t len)` — route inbound opcode to handler
  - [x] `void udpOpen()` — open UDP socket once, idempotent
  - [x] `void tick()` — poll UDP socket, parse and dispatch one frame, send ACK
  - [x] `Proto::AckResult dispatchForTest(uint8_t opcode, const uint8_t *payload, size_t len)` — test-only entry into dispatch()
