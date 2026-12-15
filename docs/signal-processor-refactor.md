# Signal processor refactor — mapping and fidelity record

Spec: `docs/signal-processor.md` (commit `da05802`). User instruction: "yeah" to running the feature-spec treatment (spec + refactor) on `SignalProcessor`. Project rule: commit and push after each successful change.

## Grandma ledger (before → after)

| Progress/state | Before: represented by | After: represented by |
|---|---|---|
| FFT scratch reused across phases | `real`/`imaginary` arrays mutated by windowing, bit-reversal, butterflies inside one class | Owned by `FrameSpectrum`; phases are its internal steps behind `analyze`/`powerAt` |
| Bin powers retained after the bin loop | `binPower` array read later for peak interpolation — reader must remember the correspondence | Explicit facade scratch, written and read within `process`, documented in the C2 ownership table |
| Band centers during construction | `spectrumCenters` first holds each band's lowest bin frequency, then is overwritten with the geometric mean | `lowestBinFrequency`/`highestBinFrequency` locals; `spectrumCenters` only ever holds centers |
| Smoothed/total/peak/hold accumulators | Seven loose fields in the processor; reset semantics scattered | `LevelTotals` (smoothing/totals/peaks) and `SpectrumBands` (hold), each with its own `reset` |
| Frame-size contract | `count` parameter; reader must know the sole caller always passes `frameSize`, and partial counts read stale scratch | No parameter: `samples.size == frameSize` required; non-power-of-two construction rejected (spec §B10 invariant 6) |

Guards removed as unreachable: the `ln()` helper's `FLOOR_POWER` coercion (sole call site gated on frequency ≥ 20 Hz, so its argument is ≥ 1.0 — replaced by a direct `ln`); the `count` parameter (only producer is `AudioCapture`, which always fills a full frame; tests pass `frameSize`). Guards kept with reachable producers: the new `require` checks (producers: any future/construction caller with a bad size — spec-pinned fail-fast); `peakLog`'s clamp at `Double.MIN_VALUE` (producer: a silent frame, whose neighboring bin powers are 0.0 — preserved verbatim). Suspected pre-existing bugs: none fixed; the stale-scratch behavior for short frames is removed by the new size requirement and recorded as a spec correction, since no caller ever exercised it.

## Old → new mapping

| Existing | Disposition | New |
|---|---|---|
| `SignalProcessor` (facade surface) | adapt | same name; `process(samples, speed, offsetDb)` (count dropped), `setCalibration`, `reset`; owns helpers + bin-power scratch |
| window/twiddles/`real`/`imaginary`/`transform()`/`windowPower` | extract | `FrameSpectrum` (file-private) |
| `aPowerWeight`/`cPowerWeight`/`calPowerWeight`, `aWeighting`, `cWeighting`, calibration body of `setCalibration` | extract | `FrequencyWeights` (file-private) |
| `spectrumBin`, `spectrumCenters`, `spectrumBands`, `spectrumPower`, `spectrumHoldPower`, band-mapping init | extract | `SpectrumBands` (file-private) + `SpectrumBandLevels` leaf |
| `smoothedA/CPower`, `totalA/CPower`, `totalSamples`, `peakA/C`, smoothing/accumulation in `process`, accumulator part of `reset()` | extract | `LevelTotals` (file-private), averages derived on read |
| `level()`, `log10()`, `dbToPower()`, peak interpolation, `peakLog()` | adapt | file-private functions / facade-private method; arithmetic preserved verbatim |
| `Measurement`, `SpectrumPoint`, `ResponseSpeed` | keep | untouched (consumed by state holder/screens/tests) |
| `CalibrationParser` (`calibrationCorrectionAt`) | keep | untouched; consumed by `FrequencyWeights` |
| `AudioCapture` call site | adapt | drops the `count = FRAME_SIZE` argument |

Member-level: `process` adapted (count dropped — spec §B10 invariant 6, user approved spec+refactor with this pin stated in the analysis); `setCalibration`/`reset` literal contracts delegating to the new owners; every helper member literal per spec C3. All arithmetic expressions (weighting formulas, one-sided power order of operations, smoothing, interpolation, level conversion incl. custom `log10`) preserved verbatim — only ownership and locality change.

Scope decisions recorded: (1) drop `count`, update `AudioCapture` and `SignalProcessorTest` call sites in the same run; (2) constructor `require`s (positive rate, power-of-two frame) and per-call size `require`; (3) fresh spectrum lists per frame preserved (no pooling, per spec C2 rejected alternative); (4) two new pinning tests for invariant 6 added to `SignalProcessorTest`.

Feasibility rows: `process` wraps the existing per-frame computation for `AudioCapture.capture`'s reader loop; `setCalibration` wraps the existing weight recomputation; `reset` wraps the existing accumulator clearing. No provisional contracts.

## Fidelity checklist (updated per phase)

- Baseline: `SignalProcessorTest` green on pre-refactor code (run before edits).
- Decomposition into `FrameSpectrum` / `FrequencyWeights` / `SpectrumBands` / `LevelTotals` with facade: implemented literally per spec C3.
- `count` dropped; size/power-of-two validation: implemented (adapted row: `process` signature — citation spec §B10 invariant 6; decision recorded above, callers `AudioCapture` + tests updated in the same run).
- Numeric behavior: `./gradlew testDebugUnitTest assembleDebug compileDebugAndroidTestKotlin` — BUILD SUCCESSFUL; full unit suite green, so scenarios S1–S14 (existing tests) pass unchanged. Instrumented tests compile but, as before, were not run (no device attached).
- S15 pinning tests added (`rejectsNonPowerOfTwoFrameSize`, `rejectsFrameWithWrongSampleCount`): pass.
- Cold-read traces (final code): F1 — capture reader → `SignalProcessor.process` (mean/clipping) → `FrameSpectrum.analyze` → bin loop over `FrequencyWeights` arrays + `SpectrumBands.addToBand` → `LevelTotals.addFrame` → `SpectrumBands.bandLevels` → `Measurement`. Six hops, matching spec C5 F1; each state's owner matches the C2 table. F2/F3 — capture session start/epoch change → `setCalibration`/`reset` → `FrequencyWeights` / `LevelTotals` + `SpectrumBands.resetHold`. Matches C5.
- Forwarder scan (touched files): no member's body is a single call to another member of the same type. Facade `setCalibration`/`reset` delegate to *different* owning types (their public-contract role); `LevelTotals` averages are derived getters; `elapsedSeconds`/`sampleCount` are computed by the facade because it — not `LevelTotals` — owns sample rate/frame size (spec C3 pin, not callee-state telepathy). `dbToPower` now uses `kotlin.math.pow`, which delegates to the same `Math.pow` as before.
- Grep confirms no remaining `count` argument at any `process` call site (main or test).
