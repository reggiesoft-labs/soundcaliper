# Signal processor — feature spec

Refactor-in-place spec for the audio signal processor: the component that turns one frame of microphone samples into the meter's A/C levels, peaks, averages, spectrum, peak frequency, and clipping flag. Parts A and B describe behavior only (no code organization); Part C is a clean-room architecture draft derived from Parts A/B alone, then refined against the integration-constraints annex. Units: frequencies in Hz, levels in dB, times in seconds, samples are 16-bit PCM mono.

## Part A — Behavior rules

- **One frame in, one reading out.** Each call takes exactly one full frame of samples (the frame size fixed at construction, 2048 in the app) plus a response speed (FAST/SLOW) and a level offset in dB, and returns a complete reading: A-weighted and C-weighted levels, their peaks and cumulative averages, a live spectrum and a held-peak spectrum, the strongest-signal peak frequency and level, and whether the frame clipped.
- **State persists across frames until reset.** Smoothed levels, cumulative averages, peaks, and spectrum hold all carry from frame to frame. Nothing decays or clears on its own; only an explicit reset clears them. Pausing capture (no frames processed) therefore freezes the accumulated values.
- **Reset clears history, not calibration.** Reset zeroes the smoothed levels, averages, peaks, and spectrum hold, and the next frame starts accumulating from silence again. The calibration curve survives reset untouched.
- **Calibration applies until changed.** Setting a calibration curve converts it to per-frequency power corrections used by every subsequent frame. Setting an empty curve removes all correction.
- **The offset is applied at read-out, not accumulated.** Stored powers are offset-free; the offset is added when a level is reported. Changing the offset therefore shifts every reported level — current, peak, average, spectrum, hold — by the same amount, including values accumulated before the change.
- **Peaks are peaks of the smoothed level**, not of instantaneous frame power. A one-frame spike moves the peak only as far as the smoothing admits.
- **Averages are cumulative since reset**, weighted by samples per frame. They never decay; early frames count forever until reset.
- **Silence reads a floor, not zero or −∞.** The lowest reportable level is −120 dB plus the offset (e.g. −10 dB at the default 110 dB offset). Every reported level is finite for every input, including digital silence, a DC-only signal, and a single-sample impulse.
- **DC is removed per frame.** The frame mean is subtracted before analysis, so a constant offset added to a tone does not change its measured level.
- **Clipping is per-frame, not latched.** A frame reports clipping if any sample reached ±32760 (of ±32768 full scale). The next clean frame reports no clipping.
- **The spectrum hold latches the maximum per band** (in power) since reset. The live spectrum is the current frame only.
- **Peak frequency** is the frequency of the strongest spectral bin (by calibrated, unweighted power), refined by parabolic interpolation between neighboring bins on a log-power scale; edge bins are not interpolated.

### Corrections pinned by this spec (defects, not behavior to preserve)

- **A frame is exactly the configured frame size.** The only producer always delivers full frames, and the transform is defined over a full frame. A shorter or longer sample array is rejected with an error instead of being analyzed over stale samples or crashing. Likewise the frame size fixed at construction must be a power of two (the transform requires it) and the sample rate positive; invalid construction fails immediately instead of producing garbage readings later.

## Part B — Buildable detail

### B1 Hosts, lifecycle, layout contracts

- A single processor instance is created once for the app's capture lifetime (sample rate 48000, frame size 2048) and retained across capture sessions; it is never recreated per frame or per session.
- Frames arrive strictly one at a time from the capture reader on its background thread; the processor is not safe for concurrent calls and never needs to be.
- Each processed frame yields exactly one immutable reading, handed to the state holder for display. There is no disposal or close step.

### B2 Data consumed

- **Frame samples**: 16-bit PCM mono samples, exactly `frameSize` long, full scale ±32768.
- **Response speed**: FAST (time constant 0.125 s) or SLOW (1.0 s), may change between frames.
- **Level offset**: a dB value added to every reported level (app default 110.0), may change between frames.
- **Calibration points**: frequency/correction pairs (parser-produced, sorted ascending, deduplicated), or an empty list for no correction.
- **Triggers**: apply-calibration and reset, at the capture layer's discretion.

### B3 Reference tables

**Response speeds**

| Speed | Time constant | Display label (UI layer) |
|---|---|---|
| FAST | 0.125 s | "FAST" |
| SLOW | 1.0 s | "SLOW" |

**Reading fields** (all levels in dB, already offset-applied): `aDb`, `cDb` (smoothed current levels), `aPeak`, `cPeak` (max smoothed power since reset), `aAverage`, `cAverage` (cumulative sample-weighted mean power since reset), `spectrum` (live band levels), `spectrumHold` (held band maxima), `peakFrequency` (Hz), `spectrumPeak` (level of strongest bin), `clipping` (any sample ≥ ±32760 this frame). Before the first frame, a default reading has all-zero levels, empty spectra, and no clipping; screens gate it behind a has-reading flag, so those zeros are never shown as measurements.

**Spectrum bands**: 64 log-spaced bands covering 20 Hz–20 kHz (three decades). A bin at frequency *f* belongs to band `truncate(ln(f/20) / ln(1000) × 64)`, capped at band 63; bins outside 20 Hz–20 kHz belong to no band. Each band's reported frequency is the geometric mean of its lowest and highest bin frequencies. Bands containing no bins are omitted from both spectrum lists. Output order is ascending band (hence ascending frequency).

### B4 Visual design

Not applicable — this feature produces numbers only; all presentation belongs to the meter and spectrum screens outside it.

### B5 Screen-by-screen spec

Not applicable — no screens. The feature's three operations are: process one frame, apply a calibration curve, reset accumulation.

### B6 Algorithms and exact rules

**Frame analysis.** For each sample: clipping if `|sample| ≥ 32760`; accumulate the mean of `sample/32768`. Subtract the mean, scale, and apply a Hann window `0.5 − 0.5·cos(2πn/(N−1))`, then run an iterative radix-2 FFT (bit-reversal permutation, precomputed cos/sin twiddles for `−2πk/N`).

**Per-bin power.** For bin *b* with magnitude² *M*: one-sided power `P = M / (N · Σw²) × (1 if b = 0 or b = N/2 else 2) × calibrationWeight[b]`, where `Σw²` is the sum of squared window values. A-power sums `P × aWeight[b]` and C-power sums `P × cWeight[b]` over **all** bins (DC and Nyquist included). The same `P` is added into its spectrum band, if any. The strongest bin is the argmax of `P` over all bins (first maximum wins ties).

**Weighting curves.** A-weighting (dB): `20·log10(12194²·f⁴ / ((f²+20.6²)·√((f²+107.7²)·(f²+737.9²))·(f²+12194²))) + 2.0`. C-weighting (dB): `20·log10(12194²·f² / ((f²+20.6²)·(f²+12194²))) + 0.06`. Power weights are `10^(dB/10)`. `log10` is computed as `ln(x)/2.302585092994046`.

**Calibration weights.** Correction at frequency *f*: linear interpolation between surrounding calibration points, clamped to the end points' corrections outside the range; 0 with no points. Weight: `10^(−correction/10)` — a +3 dB point lowers the measured level by 3 dB at that frequency.

**Smoothing and accumulation.** Elapsed time per frame is `frameSize/sampleRate`. Smoothing factor `1 − exp(−elapsed/τ)`, τ = 0.125 (FAST) or 1.0 (SLOW). Smoothed power moves toward the frame power by that factor. Totals accumulate `power × frameSize`; the average divides by total accumulated samples. Peaks are the running maximum of smoothed power, initialized at the floor power 1e-12.

**Spectrum hold.** Per band, held power is the running maximum of frame band power since reset, initialized at 0.

**Peak frequency.** If the strongest bin is interior (1…last−1), parabolic interpolation on log power: with `L, M, R` the natural logs of neighboring bin powers (each clamped below at the smallest positive double), curvature `L − 2M + R`; offset `0.5·(L−R)/curvature` when curvature < 0, else 0. Peak frequency = interpolated bin × sampleRate/frameSize.

**Level conversion.** `level(power, offset) = max(−120 + offset, 10·log10(max(power, 1e-12)) + offset)`.

**Reset.** Smoothed powers, totals, and sample count to 0; peaks to 1e-12; spectrum hold to 0. Calibration weights and band geometry unchanged.

### B7 Localization strings

Not applicable — this feature produces no user-visible strings. Display labels for its outputs ("FAST", "SLOW", "CLIPPING") belong to the UI layer.

### B8 Numeric constants

| Constant | Value |
|---|---|
| Sample rate / frame size (app) | 48000 Hz / 2048 samples |
| Spectrum bands | 64, 20 Hz–20 kHz (3 decades) |
| Level floor | −120 dB (power 1e-12) relative to offset |
| Clipping threshold | \|sample\| ≥ 32760 of 32768 |
| FAST / SLOW time constants | 0.125 s / 1.0 s |
| A-weighting | 12194²·f⁴ formula, +2.0 dB (§B6) |
| C-weighting | 12194²·f² formula, +0.06 dB (§B6) |
| One-sided factor | ×2 except DC and Nyquist bins |

### B9 Visual assets

Not applicable — no fonts, icons, or images.

### B10 Invariants and acceptance scenarios

**Invariants** (hold after every frame, under all speed/offset/calibration changes):

1. Every reported level is finite; silence reports exactly −120 + offset.
2. `spectrum` and `spectrumHold` have equal length, identical frequencies in the same order, and hold ≥ live at every index (same frame).
3. Peaks and hold never decrease between resets; averages and peaks return to floor after reset + silent frame.
4. Reset does not change calibration: the same frame before and after a reset (with enough repetitions to settle) measures identically.
5. Changing offset shifts all levels by that delta and nothing else; changing speed changes only smoothing progress, never settled values.
6. A frame of the wrong size, or construction with a non-power-of-two frame size or non-positive sample rate, is rejected immediately.

**Scenarios** (each is an existing automated test unless noted):

- S1 Doubling tone amplitude raises A and C levels by 6.02 dB (±0.08).
- S2 At 1 kHz, A ≈ C (±0.15) and the settled level matches `offset + 20·log10(amp/√2)` (±0.5).
- S3 At 100 Hz, C − A > 15 dB.
- S4 Silence: A/C = −10.0 at offset 110, all spectrum points at floor, no clipping.
- S5 Constant DC signal: finite floor levels, no clipping flag for mid-scale values.
- S6 Adding a DC offset to a tone does not change its settled level (±0.05).
- S7 Single-sample impulse near floor: every output finite.
- S8 Peaks persist through later quiet frames; after reset, a silent frame returns peak and average to floor.
- S9 A 1500 Hz tone: peak frequency within ±30 Hz, spectrum peak > 60 dB at offset 110, band count < 64 and non-empty.
- S10 Spectrum hold tracks the maximum across loud→quiet frames, survives silence, and equals live after reset.
- S11 Sum of band powers (converted back from dB, offset 0) equals the sine's mean square power without bin duplication (±0.005).
- S12 First frame: FAST level > SLOW level for the same signal.
- S13 A single +3 dB calibration point at 1 kHz lowers settled A and C by 3 dB (±0.1).
- S14 Clearing calibration (+6 dB point, then empty) restores the uncalibrated settled level (±0.05).
- S15 (new pin) Wrong-size frame and invalid construction parameters are rejected immediately. No pre-existing test; verified by the new validation itself.

**Unverified gaps**: accuracy against a real sound-level meter depends on the app's offset/calibration, not this feature. Behavior at sample rates other than 48000 and frame sizes other than 2048 is formula-defined but untested. Degenerate frame size 1 is not exercised by any caller.

## Integration-constraints annex (feeds Part C refinement only)

- Host is Android/Kotlin (single app module); the processor is constructed and called from the capture layer and exercised by plain JVM unit tests.
- The capture layer owns one instance (48000/2048), calls it sequentially from its reader thread, and applies calibration/reset at session boundaries. No caller runs frames concurrently.
- Existing public surface consumed elsewhere: the reading type and its field names, the spectrum point type (frequency + level), the speed enum, and the calibration point type are read by the state holder, meter screen, spectrum screen, settings persistence, and tests. Renaming them would churn files outside this feature.
- No persistence, no serialized assets, no disposal lifecycle. Calibration points arrive as an already-parsed list; parsing is another feature's job.
- Standing rules: behavior-preserving refactor verified by the existing unit tests plus a full build; no stale types left behind.

## Part C — Draft architecture

Clean-room draft derived from Parts A/B above (Stage 1), then refined against the annex (Stage 2, table in C2). Language note: the draft is written in Kotlin declarations because the host is an Android/Kotlin app and signatures must assemble there.

### C1 Boundaries and responsibilities

Outside the boundary: the capture layer (owns the processor, feeds frames, triggers calibration/reset), the calibration parser (supplies points), and the screens/state holder (consume readings) (§B1, §B2).

Inside, by role:

1. **Frame analysis** — windowing and the transform; owns raw bin powers (§B6).
2. **Frequency weighting** — A, C, and calibration power weights per bin (§B6).
3. **Spectrum bands** — log-band mapping, band centers, live and held band powers (§B3, §B6).
4. **Level accumulation** — smoothed levels, cumulative averages, peaks (§B6).
5. **Reading assembly** — per-frame orchestration, calibration/reset entry points, level conversion, peak-frequency refinement (§B6).

One line: reading assembly owns one of each helper; per frame it runs frame analysis, folds bin powers through the weights and bands, accumulates levels, snapshots the bands, and returns one reading.

### C2 Wiring and ownership edges

**Stage-2 refinement table**

| Item | Disposition | Constraint |
|---|---|---|
| Facade name and its `process`/`setCalibration`/`reset` methods | Refined (same intent) | Capture layer + unit tests already call this surface (annex); only the redundant frame-size argument is dropped, per §B10 invariant 6, and that one call site is updated in the same run |
| Reading/point/speed/calibration leaf names | Refined to `Measurement`, `SpectrumPoint`, `ResponseSpeed`, `CalibrationPoint` | Screens, state holder, persistence, and tests read these fields today (annex) |
| Declaration language | Refined to Kotlin | Android/Kotlin host (annex) |
| Helper types (frame spectrum, frequency weights, spectrum bands, level totals) | Keeps | No external consumers; file-private |
| Construction validation (`require`) | Keeps, mechanism refined | §B10 invariant 6; Kotlin `require` is the fail-fast idiom |

**State-ownership table**

| Mutable state | Sole owner |
|---|---|
| Window, twiddles, FFT scratch, raw bin powers | Frame spectrum |
| A/C power weights (immutable after construction) | Frequency weights |
| Calibration power weights | Frequency weights (changed only via `setCalibration`) |
| Bin→band map, band centers, live band powers, held band powers | Spectrum bands |
| Smoothed powers, total powers, sample count, peaks | Level totals |
| Bin-power scratch retained for peak refinement within a frame | Reading assembly (facade) |
| Sample rate / frame size configuration | Facade (passed to helpers at construction) |

**Assembly/lifetime sequence.** The capture layer constructs the facade once with (48000, 2048). The facade constructs its four helpers in dependency order (frame spectrum, frequency weights, spectrum bands, level totals). Per frame, the facade's process method is the single entry point. Nothing subscribes, pools, or disposes; the instance lives as long as its owner.

**Edges per type**

- *Facade*: owns one of each helper; per frame computes clipping/mean, drives analysis, folds bins through weights and bands, accumulates levels, snapshots bands, refines peak frequency, assembles the reading (§B6). Receives `applyCalibration`/`reset` triggers and forwards them to the owning helper.
- *Frame spectrum*: given samples + frame mean, fills raw bin powers; exposes `windowPower` for normalization (§B6).
- *Frequency weights*: precomputes A/C weights at construction; `setCalibration` recomputes calibration weights (empty ⇒ all 1.0) (§B6).
- *Spectrum bands*: `beginFrame` zeroes live powers; `addToBand` accumulates; `bandLevels` folds held maxima and converts both lists with the current offset; `resetHold` zeroes held powers (§B3, §B6).
- *Level totals*: `addFrame` applies smoothing by speed, updates totals and peaks; averages are derived on read; `reset` zeroes everything (§B6).

**Open choices.** None unresolved. Two alternatives were considered and rejected with reasons: pooling/reusing reading lists across frames (rejected — readings are handed off asynchronously and must stay immutable, §B1) and exposing the helpers as public types (rejected — no consumer outside the facade, annex).

### C3 Proposed core types

**Reading assembly (facade)** (§B6, §B10)

```kotlin
class SignalProcessor(sampleRate: Int, frameSize: Int) {
    fun process(samples: ShortArray, speed: ResponseSpeed, offsetDb: Double): Measurement
    fun setCalibration(points: List<CalibrationPoint>)
    fun reset()
}
```

**Frame analysis** (§B6)

```kotlin
private class FrameSpectrum(frameSize: Int) {
    val windowPower: Double
    fun analyze(samples: ShortArray, frameMean: Double)
    fun powerAt(bin: Int): Double
}
```

**Frequency weighting** (§B6)

```kotlin
private class FrequencyWeights(sampleRate: Int, frameSize: Int) {
    val aPowerWeight: DoubleArray
    val cPowerWeight: DoubleArray
    val calibrationPowerWeight: DoubleArray
    fun setCalibration(points: List<CalibrationPoint>)
}
```

**Spectrum bands** (§B3, §B6)

```kotlin
private class SpectrumBands(sampleRate: Int, frameSize: Int) {
    fun beginFrame()
    fun addToBand(bin: Int, power: Double)
    fun bandLevels(offsetDb: Double): SpectrumBandLevels
    fun resetHold()
}
```

**Level accumulation** (§B6)

```kotlin
private class LevelTotals {
    val smoothedAPower: Double
    val smoothedCPower: Double
    val peakAPower: Double
    val peakCPower: Double
    val averageAPower: Double
    val averageCPower: Double
    fun addFrame(aPower: Double, cPower: Double, speed: ResponseSpeed, elapsedSeconds: Double, sampleCount: Int)
    fun reset()
}
```

### C4 Leaf contracts and lifecycle

| Leaf | Fields (traced) |
|---|---|
| `Measurement` | `aDb`, `cDb`, `aPeak`, `cPeak`, `aAverage`, `cAverage`, `spectrum`, `spectrumHold`, `peakFrequency`, `spectrumPeak`, `clipping` (§B3) |
| `SpectrumPoint` | `frequency`, `db` (§B3) |
| `SpectrumBandLevels` | `live: List<SpectrumPoint>`, `held: List<SpectrumPoint>` — equal length, same frequencies in order (§B10 invariant 2) |
| `CalibrationPoint` (input) | `frequency`, `db` (§B2) |
| `ResponseSpeed` | `FAST` (τ 0.125 s), `SLOW` (τ 1.0 s), in this order (§B3) |

Defaults: a freshly constructed reading has 0.0 levels, empty spectra, 0.0 peak frequency, `clipping = false` (§B3).

| Operation | Effect |
|---|---|
| `process` | Updates smoothed/totals/peaks/live+held band powers from this frame; returns one complete reading; calibration weights untouched |
| `setCalibration(points)` | Recomputes calibration weights from `points` (empty ⇒ unit weights); no accumulation state changes |
| `reset` | Zeroes smoothed/totals/peaks/held band powers; calibration weights and band geometry unchanged |

Freshness: calibration weights are recomputed only inside `setCalibration`; band geometry and A/C weights are fixed at construction. Re-entrancy: none — calls are sequential (§B1); `reset` during a frame cannot occur.

### C5 Sequence flows

Completions folded back into C2/C3: the facade's per-frame bin-power scratch and a single shared power→level conversion were added as explicit pins (ownership table, §B6 level conversion) when tracing F1.

**F1 — Process one frame** (branched; hop table)

| Step | Member | Consumes | Produces | Consumed by |
|---|---|---|---|---|
| 1 | Facade `process` | samples, speed, offset | clipping flag, frame mean | step 2, reading |
| 2 | `FrameSpectrum.analyze` | samples, mean | raw bin powers | step 3 |
| 3 | Facade bin loop + `FrequencyWeights` arrays + `SpectrumBands.addToBand` | raw powers, weights | A/C frame powers, band powers, strongest bin | steps 4–6 |
| 4 | `LevelTotals.addFrame` | A/C powers, speed, elapsed | smoothed/totals/peaks state | step 6 |
| 5 | `SpectrumBands.bandLevels` | band powers, offset | live + held lists | step 6 |
| 6 | Facade assembly | all above, bin powers | `Measurement` | capture layer → state holder → screens |

Branch exits: edge strongest bin ⇒ no interpolation (§B6); empty calibration ⇒ unit weights (F2 state); silent frame ⇒ floor levels (§B10 S4).

**F2 — Apply calibration**: capture layer → facade `setCalibration` → `FrequencyWeights.setCalibration` recomputes weights (empty ⇒ all 1.0). No reading produced; next frame uses the new weights (§B6).

**F3 — Reset**: capture layer → facade `reset` → `LevelTotals.reset` + `SpectrumBands.resetHold`. Calibration weights untouched (§B6). Next `process` starts from floor (§B10 S8).

### C6 Presenter internals

Not applicable as views — this feature has no presenter. The binding contract for the external meter/spectrum screens is the C4 reading leaf plus §B10 invariants 1–2 (finite levels; parallel live/held lists), which those screens already consume (annex). No pooling, rebuild, or animation behavior lives here.

