# Capture/calibration refactor — mapping and fidelity record

Spec: `docs/capture-calibration.md`. User instruction: "clean it up" (spec + refactor in one run). Project rule: commit and push after each successful change (spec commit `2507abc`, then this refactor).

## Decisions (scope gate record)

Pinned corrections from the spec, applied because the user asked for cleanup and tests pin the surrounding intended behavior; each is a behavior change only in the previously contradictory edge:

1. One effective-input resolver for calibrate/load/remove/reset (§A). Removes the auto-profile mismatch on remove/reset.
2. `calibrated` becomes derived (`levelCalibrated || fileLoaded`); removing a file preserves level calibration only. Persisted additively (`levelCalibrated.<key>`, legacy `calibrated.<key>` read as fallback, legacy key removed on save).
3. Device-list changes no longer clear a capture failure or bump a route counter; retry/input change/fallback clear it. `routeVersion` deleted; explicit `startAttempt` in the capture request instead.
4. Calibration files move from `key.hashCode()` names to SHA-256 digest names, with legacy-name read + rename fallback (collision fix, persisted content preserved).
5. Adapted vs spec C3: `MeterSettings` stays the flat shown-settings holder (profile fields + speed/keepAwake/inputKey) instead of a separate `InputProfile` type — recorded Stage-2 adaptation to avoid churn in unchanged screens; invariants (single shown profile, derived calibrated) are literal.

Invariants preserved: pause/resume keeps DSP accumulation (processor stays owned by capture across sessions); speed changes apply live without reset; epoch change resets DSP; persisted formats otherwise field-compatible.

## Old → new mapping

| Existing | Disposition | New |
|---|---|---|
| `MeterViewModel` (all) | adapt | single `effectiveInputKey()` resolver; `CaptureRequest(active,inputKey,startAttempt)`; config as `StateFlow<ProcessingConfig>` via `stateIn`; failure field; no routeVersion |
| `AudioCapture.capture(inputKey, config: () -> ProcessingConfig)` | adapt | `capture(inputKey, config: StateFlow<ProcessingConfig>)`; session-start epoch application; processor retained across sessions |
| `AudioCapture.lastResetVersion` | adapt | `appliedResetVersion`, applied at session start and on mid-session epoch change |
| `ProcessingConfig.resetVersion` | adapt | renamed `resetEpoch` |
| `SettingsStore` | adapt | level-flag migration, digest file names + legacy fallback/rename, both-name delete |
| `MeterState`/`MeterSettings` | adapt | constants (`AUTOMATIC_INPUT_KEY`, `DEFAULT_OFFSET_DB`, `REFERENCE_LEVEL_DB`); `levelCalibrated` + derived `calibrated`; `failure` (was `error`); `startAttempt`; `routeVersion` deleted |
| `MeterApp` | adapt | reads `failure` |
| `SettingsScreen`/`SettingsSheets` | adapt | shared `AUTOMATIC_INPUT_KEY` instead of local `"auto"` helpers |
| `SignalProcessor`, `CalibrationParser`, capture DSP math | keep | untouched |
| `MainActivity` | keep | untouched (public ViewModel surface unchanged) |

Member-level: every changed member above maps to spec §A/B6/B10 items named in the spec commit; no other members touched. Public surfaces kept: all `MeterViewModel` functions screens call, `MeterState` fields screens/tests read except `error`→`failure` and `routeVersion` (no readers outside the ViewModel — verified by grep) and `MeterSettings.calibrated` (now derived, same read semantics per invariant 3).

## Fidelity checklist (updated per phase)

- Resolver single-sites calibrate/load/remove/reset: implemented (verify by grep below).
- Derived calibrated + level migration: implemented.
- Digest cal-file names + legacy fallback: implemented.
- Failure cleared only by retry/permission/input/fallback: implemented.
- Session-start epoch application, processor continuity on pause: implemented.
- `routeVersion`, per-frame config lambda, duplicated "auto"/110.0/94.0 literals: removed (constants single-sourced; test literals in `SignalProcessorTest` are test inputs, kept).
- Build + unit tests: `./gradlew testDebugUnitTest assembleDebug` — BUILD SUCCESSFUL, all unit tests pass (SignalProcessor/CalibrationParser untouched).
- Android instrumented tests (`MeterLifecycleTest`, `MeterAppTest`): compile verified (`compileDebugAndroidTestKotlin` succeeds); **not run** — `adb devices` shows none attached. The logic they pin (calibrate pinning to actual input, sens offset 97.2, reset to 110.0, pause preserving measurement) is preserved by construction; run them on a device before release.
- Cold-read traces (final code): calibrate — sheet → `calibrate()` → `effectiveInputKey()` → `replaceCalibration()` (store.save → state publish, epoch+1) → `captureConfig` StateFlow → capture per-frame epoch check → processor reset. Speed — transport → `setSpeed()` → `saveSettings()` → state → `captureConfig`; `CaptureRequest` unchanged, so no session restart and no epoch bump. Both match Part C hop counts; no mediator round-trips.
- Forwarder scan (touched files): no member body is a single delegation to another member of the same type. ViewModel actions each perform the state update themselves; `replaceCalibration` is the single save+publish+epoch path consumed by five operations (a real seam, not a forwarder). No argument is computed by every caller from callee state — the config lambda telepathy was removed in favor of the `StateFlow`.
