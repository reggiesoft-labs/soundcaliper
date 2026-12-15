# Capture session, input selection, and calibration — feature spec

Refactor-in-place spec for one feature: how a microphone capture session starts/stops/restarts, how the selected input is resolved, and how per-microphone calibration (level offset, manual reference calibration, calibration file) is owned, applied, persisted, and reset. Parts A and B describe behavior and appearance only — no code organization. Part C is a clean-room architecture draft derived only from Parts A/B, then refined against the integration-constraints annex (§B1 note and C2 refinement table). Untouched behavior (signal processing math, meter/RTA rendering, theme, navigation) is out of scope; its baseline is the existing tests. Measurements are in dB, Hz, and dp unless stated.

Corrections to the obvious misconceptions are called out explicitly in Part A. Three current contradictions are pinned here as defects to fix, not behavior to preserve: (1) the three calibration operations resolve "which microphone" three different ways; (2) removing a calibration file leaves the profile claiming a calibration is applied; (3) a device-list change silently clears a capture failure and restarts capture.

## Part A — Behavior Rules

### When capture runs

- Capture runs only while all of these hold: the screen is visible, microphone permission is granted, measurement is not paused, and no capture failure is showing. If any one stops holding, capture stops; when all hold again, capture (re)starts.
- Starting capture selects the routed input: an explicitly chosen microphone if one is chosen, otherwise the system-chosen input ("Automatic"). The routed input is reported back and becomes the *actual input*.
- Pausing stops capture but keeps the last reading, peaks, averages, and spectrum hold on screen. Resuming continues the same accumulated reading (it does not clear peaks/averages).
- Leaving the visible state (background) stops capture. Returning resumes it under the same four conditions above.
- Changing the response speed (Fast/Slow) applies immediately to subsequent readings without restarting capture and without clearing peaks/averages.
- Changing the level offset applies immediately to subsequent readings. Changing frequency-correction points (loading/removing a calibration file, manual calibration, input switch, transport reset) clears the accumulated reading: measurement returns to empty, peaks/averages/spectrum-hold start over, and the spectrum cursor returns to the peak.

### Input selection

- The user selects either "Automatic" or one concrete microphone. The selection persists across launches.
- If the selected concrete microphone disappears from the available-inputs list, selection falls back to "Automatic" automatically. No error banner appears for this fallback by itself.
- Available inputs are: "Automatic" first, then supported inputs (built-in, USB device/headset, wired headset) sorted by label, de-duplicated. Unsupported input types are never offered.
- A mid-session routed-device change is a capture failure ("The active microphone changed. Select an input and retry"), not a silent switch, because accumulated readings belong to the previous device.

### Capture failure

- A failure (microphone gone, route rejected, no audio within 2 s, capture error) stops capture, shows the failure banner with its message and a "Try again" action, and permission state is re-checked.
- "Try again" clears the failure and restarts capture for the currently selected input.
- Nothing else clears a failure banner implicitly — in particular, the available-inputs list changing does not clear it and does not restart capture (pinned correction; exception: the disappeared-selection fallback above, which changes the selected input and therefore starts a fresh session for "Automatic").
- If permission was revoked, the permission banner replaces the failure banner.

### Calibration — one target rule

- There is exactly one *effective input* for calibration: the explicitly selected input if one is selected; otherwise the actual routed input if one is known; otherwise "Automatic". Every calibration operation — manual reference calibration, loading a calibration file, removing a calibration file, resetting calibration — targets this same effective input, and afterwards that input becomes the selected input (the user is pinned to the microphone they just calibrated). Picking a different input later reloads that input's own stored calibration.
- Manual calibration is allowed only while capturing with a reading and not paused. It sets the level offset for the effective input to: current offset + reference level − current A-weighted reading. The reference level entered by the user must be between 30 and 130 dB inclusive (enforced by the calibration sheet; the operation itself also refuses when not capturing).
- Loading a calibration file: the file is stored under the effective input. If the file carries a sensitivity factor, the level offset becomes 94.0 − sensitivity factor. If it carries none, the effective input's existing offset is kept. Frequency-correction points from the file apply to subsequent readings.
- "Calibrated" (the status text, the on-meter note, and the Reset-calibration button) means: a level calibration (manual, or a sensitivity factor from a file) is applied to this input, **or** a calibration file is currently loaded for this input. Either contribution alone makes it true; removing the file removes only the file contribution.
- Removing a calibration file deletes the stored file and its frequency correction for the effective input. It does not undo a level offset.
- Resetting calibration removes the effective input's calibration file and restores defaults for that input only: offset 110.0 dB, no level calibration, no file. Other inputs' calibrations are untouched.
- Calibration state is stored per input key (offset, level-calibration flag, calibration file name, and the file itself). Switching inputs swaps the whole profile atomically; there is never a mix of one input's offset with another's file.

### Permission and entrance

- On first entrance without permission, the system permission prompt is requested once; after that, the banner's "Enable microphone" action requests permission, or opens app settings if permission was permanently denied.
- Granting permission starts capture automatically if the other running conditions hold.

## Part B — Buildable Detail

### B1 Hosts, lifecycle, layout contracts

Single-activity app. The host activity owns: permission requesting, visibility forwarding (visible on start, hidden on stop), keep-screen-awake while capturing, and rendering the meter UI from one state value. Capture lifetime is bound to visibility + permission + pause + failure (§A). No other host surfaces exist. Hard constraints for Part C: Android/Kotlin with Jetpack Compose and coroutines `StateFlow`; `AudioRecord`/`AudioManager` are the only capture APIs; persistence is `SharedPreferences` ("meter") plus files in the app files directory; existing persisted formats must keep working (see B2).

### B2 Data consumed

Per-input-key persisted profile (key = the input key string, or "auto"):

- `offset.<key>` — float, level offset in dB. Default 110.0.
- Level-calibration flag per key — boolean. Legacy key `calibrated.<key>` holds the old combined flag; new code writes the level-only flag to `levelCalibrated.<key>` and falls back to the legacy key when the new key is absent (migration on read).
- `calFile.<key>` — calibration file display name (string). The file content lives in a file named by a collision-safe digest of the key; the legacy name `cal_<key.hashCode unsigned>.txt` is still read (and renamed) if the new file is absent.
- Global (not per-input): `input` (selected key, default "auto"), `slow` (response speed), `awake` (keep screen awake), `microphone_permission_requested`.

Runtime-only: available inputs list, actual routed input key/label, unprocessed-source support flag, live measurement.

### B3 Reference tables

Response speeds, in display order: Fast, Slow. Tabs: Meter, RTA, Settings. Supported input types: built-in microphone, USB device, USB headset, wired headset. Default labels: "Built-in Microphone", "USB Microphone", "Wired Headset Microphone", "Microphone"; a `productName` on the device replaces the default; a known placement (bottom/back/top address) is appended as "(Bottom)" etc. when not already in the label.

### B4 Visual design

Not applicable beyond the touched surfaces — visuals are unchanged by this refactor except that status/note visibility now follows the pinned "calibrated" definition (§A). Relevant touched visuals: failure/permission banner (panel surface, mic icon, title, body, text action), calibrated note under the meter ("User calibrated estimate · not a certified meter", 10sp muted, centered), calibration status row text, calibration-file sheet card. Colors: background `#101517`, panel `#191F22`, inset `#0E1214`, teal `#00E5C5`, coral `#FFAFAE`, muted `#9AA6AC`.

### B5 Screen-by-screen spec

- Meter/RTA tabs: clipping indicator top-right while capturing and clipping; permission banner when no permission; failure banner when a failure is showing; calibrated note at bottom iff calibrated (§A).
- Settings: Microphone row (value = "Automatic" or the selected input's label); Calibration file row ("No file selected" or "<name> (<n> pts)"); Calibration row ("User calibration is applied to readings." / "No user calibration applied.").
- Microphone sheet: radio list with preview selection; nothing applies until "Apply"; dismissing discards the preview.
- Calibration sheet: current reading, reference-level field (30–130 dB), "Apply calibration" enabled only while capturing with a reading and a valid reference; "Reset calibration" shown iff calibrated.
- Calibration file sheet: active-file card with name and point range, error card when a load failed, "Remove calibration file" iff a file is loaded.

### B6 Algorithms and exact rules

- Effective input: `selected != "auto" ? selected : (actual known && actual != "auto" ? actual : "auto")`.
- Manual offset: `newOffset = oldOffset + referenceDb − aDb`, using the effective input's profile.
- File offset: `sensFactor != null ? 94.0 − sensFactor : effectiveProfile.offsetDb`.
- File parsing: optional sensitivity-factor line (`Sens Factor`/`Sensitivity`, optional `=`, signed decimal, `dB`); comment prefixes `# ; * " //`; data lines split on commas/semicolons/whitespace, first two numeric fields are frequency (>0) and correction dB; points sorted by frequency, de-duplicated by frequency; no valid points → error "No valid frequency calibration points found in file". Correction at a frequency: clamp to first/last point outside range, linear interpolation between bracketing points.
- Failure texts (exact): "The selected microphone is no longer available", "Android could not configure microphone capture", "Microphone permission was denied or revoked", "Android rejected the selected microphone route", "Android could not start microphone capture", "Android could not activate the requested microphone route", "The requested microphone route is not active", "The active microphone changed. Select an input and retry", "Microphone capture failed with AudioRecord error <code>", "The microphone stopped delivering audio", "Could not read selected file".
- Audio constants: 48 000 Hz, mono, PCM16, frame 2 048 samples, buffer ≥ 4 frames or the platform minimum, 2 000 ms route/audio timeouts, non-blocking reads with 10 ms polls.
- DSP reset epoch: an integer that increments on transport reset, any calibration/profile change applied to the UI, and routed-input change mid-display. The capture side resets accumulated DSP state and reapplies frequency correction exactly when the epoch it last applied differs.

### B7 Localization strings

Touched strings (English): `capture_error` "Microphone unavailable"; `mic_permission_title` "Microphone access needed"; `mic_permission_body` "Allow microphone access to measure sound. Audio stays on this device."; `enable_microphone` "Enable microphone"; `retry` "Try again"; `clipping` "CLIPPING"; `calibrated_note` "User calibrated estimate · not a certified meter"; `settings_calibrated` "User calibration is applied to readings."; `settings_not_calibrated` "No user calibration applied."; `settings_calibration_file_none` "No file selected"; `settings_microphone_required` "Start live microphone measurement before calibrating."; `settings_reference_range` "Enter a value from 30 to 130 dB."; `settings_remove_file` "Remove calibration file"; `settings_reset_calibration` "Reset calibration". Failure messages in B6 are not localized (shown raw). Spanish translations exist for the resource strings and are preserved untouched.

### B8 Numeric constants

Default offset 110.0 dB; reference level for sensitivity-derived offset 94.0 dB; manual reference range 30.0–130.0 dB; sample rate 48 000; frame 2 048; timeout 2 000 ms; calibrating requires capturing && hasReading && !paused.

### B9 Visual assets

Not applicable — no new assets; existing icons/fonts unchanged.

### B10 Invariants and acceptance scenarios

Invariants: (1) one effective-input rule for all calibration operations; (2) settings always describe exactly one input's profile (selected input, or the pinned effective input after a calibration operation); (3) `calibrated == levelCalibrated || fileLoaded` for the shown profile; (4) capture runs iff visible && permitted && !paused && no failure; (5) a failure is cleared only by Retry, by permission change, by input change, or by the disappeared-selection fallback; (6) DSP accumulated state resets exactly on epoch change and survives pause/resume and speed changes.

Scenarios: S1 auto+actual known → manual calibrate pins selection to actual, offset = old + ref − aDb, persisted, reading cleared. S2 explicit input → calibrate targets it even if actual differs momentarily. S3 file with sens factor under auto → pinned to actual, offset = 94 − sens, points applied. S4 file without sens → actual profile's offset kept. S5 remove file after sens load → file gone, points empty, level calibration remains (status still calibrated). S6 remove file after no-sens load with no prior level calibration → status becomes not calibrated. S7 reset → that input back to 110.0/un-calibrated/no file; other input unaffected. S8 selected mic unplugged → falls back to Automatic, capture restarts, no banner. S9 capture failure → banner, capture stopped; device list change alone does not clear it; Retry restarts. S10 pause → capture stops, reading retained; resume → accumulated peaks/averages continue. S11 speed toggle mid-capture → no restart, no reset. S12 transport reset → reading cleared, DSP resets, capture keeps running. S13 background → capture stops; foreground → resumes. S14 legacy persisted profile (old flag/file name) loads with status and correction intact.

Unverified gaps: real-device behavior of `setPreferredDevice`/route callbacks (no emulator audio devices in this environment); whether Android ever reports the same physical mic under two keys (key format unchanged, so out of scope).

## Part C — Draft Architecture

Stage-1 draft from Parts A/B only; Stage-2 refinement against Android/Kotlin hard constraints (single activity + ViewModel + `StateFlow`, `AudioRecord` flow builder on Dispatchers.IO, SharedPreferences/files persistence, Compose reading one state). Signatures are Kotlin, not C#, because the host framework is Kotlin — recorded refinement, not a copy of existing code.

Refinement table: Capture session keyed by request+active → kept, expressed as derived flows in the state owner. Settings persistence format → kept with additive migration (new flag key, digest file names with legacy fallback) per B2. DSP epoch polling → refined: capture receives the config as a `StateFlow` value it reads per frame and applies at session start; epoch comparison stays inside the capture owner. `calibrated` stored flag → refined to derived property (`levelCalibrated || fileLoaded`) per §A/B10 invariant 3.

### C1 Boundaries and responsibilities

- Host (activity): permission requests, visibility forwarding, keep-awake (§B1).
- State owner (meter state holder): the one shown profile, input selection, actual input, failure, pause/visibility/permission, DSP epoch, capture request (§A, §B10).
- Capture (audio gateway): owns the recorder loop and the signal processor; starts/stops from the state owner's request; reports routed input, readings, failures (§A, B6).
- Calibration store: per-input persisted profile + calibration files, legacy migration (§B2).
- Calibration file parser: pure text → profile/points (§B6). Unchanged, out of scope.
- Meter screens: render state, forward actions (§B5). Unchanged except reading the derived calibrated flag.

### C2 Wiring and ownership edges

State-ownership table:

| State | Sole owner |
|---|---|
| Selected input, shown profile (offset, level flag, file name/points) | Meter state holder |
| Actual routed input, route label, unprocessed flag | Meter state holder (written from capture events) |
| Visible, permissionGranted, paused | Meter state holder (host forwards) |
| Capture failure message | Meter state holder |
| DSP reset epoch; retry attempt counter | Meter state holder |
| Live measurement, hasReading, reading-cleared | Meter state holder (written from capture readings) |
| Recorder, routed-device checks, processor accumulation | Capture |
| Persisted per-input profiles and files | Calibration store |
| Spectrum cursor (peak/manual) | Spectrum screen, reset when epoch changes |

Assembly: host constructs the state holder with the calibration store and capture; the state holder starts collecting available inputs and derives capture requests; disposal cancels its scope. Capture session = `collectLatest` over (shouldRun, request) distinct-changed; a session creates no new processor — the capture owner keeps one processor so pause/resume continues accumulation (§A), and applies reset+calibration at session start when the epoch differs from the last applied, plus mid-session when the epoch changes.

Edges: screens → state holder actions (choose input, calibrate, load/remove/reset calibration, retry, reset readings, toggle pause/speed). State holder → calibration store (load profile per key, save profile, save/remove calibration file). State holder → capture (input key, config StateFlow). Capture → state holder (routed event first, then readings; failures thrown). Host → state holder (visibility, permission).

Open choices: none left open — the effective-input rule, derived calibrated flag, failure-clearing rule, and processor continuity are all pinned in Part A. Whether pause should preserve accumulation was pinned by §A (current observable behavior, test-backed).

### C3 Proposed core types/signatures

Meter state holder (§A, B10):

```kotlin
class MeterStateHolder(store: CalibrationStore, capture: Capture) {
    val state: StateFlow<MeterState>
    fun setVisible(visible: Boolean)
    fun setPermission(granted: Boolean)
    fun selectTab(tab: Tab)
    fun togglePause()
    fun retry()
    fun resetReadings()
    fun setSpeed(speed: ResponseSpeed)
    fun setKeepAwake(awake: Boolean)
    fun selectInput(key: String)
    fun calibrate(referenceDb: Double)
    fun loadCalibrationFile(fileName: String, content: String)
    fun loadCalibrationUri(uri: Uri)
    fun removeCalibrationFile()
    fun resetCalibration()
    fun clearCalibrationError()
}
```

Shown state and profile (§B2, invariants 2–3):

```kotlin
const val AUTOMATIC_INPUT_KEY: String = "auto"
const val DEFAULT_OFFSET_DB: Double = 110.0
const val REFERENCE_LEVEL_DB: Double = 94.0

data class InputProfile(
    val inputKey: String,
    val offsetDb: Double = DEFAULT_OFFSET_DB,
    val levelCalibrated: Boolean = false,
    val calibrationFileName: String = "",
    val calibrationPoints: List<CalibrationPoint> = emptyList(),
) {
    val calibrated: Boolean get() = levelCalibrated || calibrationFileName.isNotEmpty()
}

data class MeterState(
    val profile: InputProfile,
    val speed: ResponseSpeed,
    val keepAwake: Boolean,
    val measurement: Measurement,
    val inputs: List<AudioInput>,
    val tab: Tab,
    val visible: Boolean,
    val permissionGranted: Boolean,
    val paused: Boolean,
    val capturing: Boolean,
    val hasReading: Boolean,
    val routeLabel: String,
    val actualInputKey: String,
    val unprocessed: Boolean,
    val failure: String,
    val calibrationError: String,
    val resetEpoch: Int,
    val startAttempt: Int,
)
```

Capture (§A, B6):

```kotlin
data class ProcessingConfig(
    val speed: ResponseSpeed,
    val offsetDb: Double,
    val calibrationPoints: List<CalibrationPoint>,
    val resetEpoch: Int,
)

sealed interface CaptureEvent {
    data class Routed(val key: String, val label: String, val unprocessed: Boolean) : CaptureEvent
    data class Reading(val value: Measurement) : CaptureEvent
}

class Capture(audioManager: AudioManager) {
    fun availableInputs(): Flow<List<AudioInput>>
    fun capture(inputKey: String, config: StateFlow<ProcessingConfig>): Flow<CaptureEvent>
}
```

Calibration store (§B2):

```kotlin
class CalibrationStore(preferences: SharedPreferences, filesDir: File) {
    fun loadSelection(): InputProfile           // selected input's profile + its speed/awake are read by the state holder
    fun profileFor(key: String): InputProfile
    fun selectedInputKey(): String
    fun speed(): ResponseSpeed
    fun keepAwake(): Boolean
    fun save(profile: InputProfile, speed: ResponseSpeed, keepAwake: Boolean)
    fun saveCalibrationFile(key: String, fileName: String, content: String): CalibrationProfile
    fun removeCalibrationFile(key: String)
}
```

Note: the first-draft `InputProfile` split (settings flattened into profile + speed/awake on state) is an open-shape choice resolved in Stage 2 as: keep one shown-settings value on the state for minimal screen churn, with the profile fields being exactly `InputProfile`'s calibration fields. The signature above is the refined intent; implementation may keep the flat settings holder as long as invariants hold — recorded in the refactor doc, not silently hardened.

### C4 Leaf contracts and lifecycle

Effective-input resolution (single function, used by calibrate/load/remove/reset): explicit selection wins; else known actual; else "auto". After calibrate/load/remove/reset, shown profile's key = effective key (pinning). Derived calibrated: `levelCalibrated || fileName.isNotEmpty()`.

Lifecycle: session start → apply epoch check (reset processor + set calibration iff epoch changed since last applied; first session always applies calibration points), emit Routed, then Readings. Session end (any running condition lost, request changed, failure) → recorder stopped/released in finally, processor retained. Mid-session epoch change → reset + set calibration before next reading. Mid-session routed-device change → failure, session ends.

Failure lifecycle: failure set → running condition false → session cancelled → banner. Cleared by retry (also bumps startAttempt), permission change, input/profile change via calibration operations, or disappeared-selection fallback. Device-list changes never clear it directly.

Persistence writes: every profile change saves the whole shown profile under its key, then publishes new state, then bumps epoch (mutate → save → publish → epoch). File save writes file before the name preference. Legacy reads: level flag falls back to legacy combined flag when new key absent; calibration file falls back to legacy hash name and is renamed on first load.

### C5 Sequence flows

F1 Start/resume: host visible + permission + !paused + no failure → state holder derives running request (selected key, startAttempt) → capture session starts → epoch check → Routed event → state holder records actual input → readings update measurement/hasReading. F2 Pause/background: running false → session cancelled, recorder released, measurement retained. F3 Retry: failure cleared, startAttempt+1 → new session for same input. F4 Input switch: save shown profile not needed (already saved per change) → load target profile → publish → epoch+1 → session restarts with new key (request changed), processor reset if epoch differs. F5 Manual calibrate: guard capturing&&hasReading&&!paused → effective key → offset computed → save → publish pinned profile → epoch+1 (DSP resets, reading cleared). F6 Load file: read URI text → parse (store) → effective key (base offset = that key's stored profile) → save file+profile → publish pinned → epoch+1; parse/read failure → calibrationError only, no profile/epoch change. F7 Remove file: effective key → delete file → publish that key's profile with file cleared (level flag preserved) → epoch+1. F8 Reset calibration: effective key → delete file → defaults profile → epoch+1. F9 Transport reset: epoch+1, measurement cleared, session continues; capture applies reset on next frame. F10 Speed change: save + publish only; next frame uses new speed, no epoch change. F11 Routed change mid-session: Routed event with different key → measurement cleared, epoch+1; recorder-side device change → thrown failure → F-failure path. F12 Selected input disappears: fallback to Automatic via selectInput → F4; failure (if any) cleared by the profile change.

### C6 Presenter internals

Not applicable beyond unchanged screens: presenters render the single state value; calibrated note/status/reset-button visibility reads the derived flag; failure/permission banners are mutually exclusive (permission first); spectrum cursor resets on epoch change (existing keyed remember). No new views, pools, or animations.
