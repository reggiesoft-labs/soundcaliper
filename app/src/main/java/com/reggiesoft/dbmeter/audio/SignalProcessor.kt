package com.reggiesoft.dbmeter.audio

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

private const val SPECTRUM_BINS = 64
private const val FLOOR_DB = -120.0
private const val FLOOR_POWER = 1.0e-12
private const val LN_TEN = 2.302585092994046

enum class ResponseSpeed {
    FAST,
    SLOW
}

data class SpectrumPoint(val frequency: Double, val db: Double)

data class Measurement(
    val aDb: Double = 0.0,
    val cDb: Double = 0.0,
    val aPeak: Double = 0.0,
    val cPeak: Double = 0.0,
    val aAverage: Double = 0.0,
    val cAverage: Double = 0.0,
    val spectrum: List<SpectrumPoint> = emptyList(),
    val spectrumHold: List<SpectrumPoint> = emptyList(),
    val peakFrequency: Double = 0.0,
    val spectrumPeak: Double = 0.0,
    val clipping: Boolean = false
)

class SignalProcessor(
    val sampleRate: Int = 48000,
    val frameSize: Int = 2048
) {
    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(frameSize > 0 && (frameSize and (frameSize - 1)) == 0) { "frameSize must be a power of two" }
    }

    private val frameSpectrum = FrameSpectrum(frameSize)
    private val weights = FrequencyWeights(sampleRate, frameSize)
    private val spectrumBands = SpectrumBands(sampleRate, frameSize)
    private val levelTotals = LevelTotals()
    private val binPower = DoubleArray(frameSize / 2 + 1)

    fun process(samples: ShortArray, speed: ResponseSpeed, offsetDb: Double): Measurement {
        require(samples.size == frameSize) { "samples must contain exactly frameSize samples" }

        var clipping = false
        var mean = 0.0
        for (sample in samples) {
            val value = sample.toInt()
            if (kotlin.math.abs(value) >= 32760) {
                clipping = true
            }
            mean += value / 32768.0
        }
        mean /= samples.size
        frameSpectrum.analyze(samples, mean)

        spectrumBands.beginFrame()
        var aPower = 0.0
        var cPower = 0.0
        var strongestPower = 0.0
        var strongestBin = 0
        for (bin in binPower.indices) {
            val oneSidedPower = frameSpectrum.powerAt(bin) / (frameSize * frameSpectrum.windowPower) *
                (if (bin == 0 || bin == frameSize / 2) { 1.0 } else { 2.0 }) *
                weights.calibrationPowerWeight[bin]
            binPower[bin] = oneSidedPower
            aPower += oneSidedPower * weights.aPowerWeight[bin]
            cPower += oneSidedPower * weights.cPowerWeight[bin]
            spectrumBands.addToBand(bin, oneSidedPower)
            if (oneSidedPower > strongestPower) {
                strongestPower = oneSidedPower
                strongestBin = bin
            }
        }

        levelTotals.addFrame(
            aPower = aPower,
            cPower = cPower,
            speed = speed,
            elapsedSeconds = frameSize.toDouble() / sampleRate,
            sampleCount = frameSize
        )
        val bandLevels = spectrumBands.bandLevels(offsetDb)
        val peakFrequency = interpolatedPeakBin(strongestBin) * sampleRate / frameSize

        return Measurement(
            aDb = level(levelTotals.smoothedAPower, offsetDb),
            cDb = level(levelTotals.smoothedCPower, offsetDb),
            aPeak = level(levelTotals.peakAPower, offsetDb),
            cPeak = level(levelTotals.peakCPower, offsetDb),
            aAverage = level(levelTotals.averageAPower, offsetDb),
            cAverage = level(levelTotals.averageCPower, offsetDb),
            spectrum = bandLevels.live,
            spectrumHold = bandLevels.held,
            peakFrequency = peakFrequency,
            spectrumPeak = level(binPower[strongestBin], offsetDb),
            clipping = clipping
        )
    }

    fun setCalibration(points: List<CalibrationPoint>) {
        weights.setCalibration(points)
    }

    fun reset() {
        levelTotals.reset()
        spectrumBands.resetHold()
    }

    private fun interpolatedPeakBin(strongestBin: Int): Double {
        if (strongestBin !in 1 until binPower.lastIndex) {
            return strongestBin.toDouble()
        }
        val left = peakLog(binPower[strongestBin - 1])
        val middle = peakLog(binPower[strongestBin])
        val right = peakLog(binPower[strongestBin + 1])
        val curvature = left - 2.0 * middle + right
        return if (curvature < 0.0) {
            strongestBin + 0.5 * (left - right) / curvature
        } else {
            strongestBin.toDouble()
        }
    }
}

private class FrameSpectrum(private val frameSize: Int) {
    private val real = DoubleArray(frameSize)
    private val imaginary = DoubleArray(frameSize)
    private val window = DoubleArray(frameSize)
    private val twiddleReal = DoubleArray(frameSize / 2)
    private val twiddleImaginary = DoubleArray(frameSize / 2)
    val windowPower: Double

    init {
        for (index in 0 until frameSize) {
            window[index] = 0.5 - 0.5 * cos(2.0 * Math.PI * index / (frameSize - 1))
        }
        windowPower = window.sumOf { it * it }
        for (index in twiddleReal.indices) {
            val angle = -2.0 * Math.PI * index / frameSize
            twiddleReal[index] = cos(angle)
            twiddleImaginary[index] = sin(angle)
        }
    }

    fun analyze(samples: ShortArray, frameMean: Double) {
        for (index in samples.indices) {
            real[index] = (samples[index] / 32768.0 - frameMean) * window[index]
            imaginary[index] = 0.0
        }
        transform()
    }

    fun powerAt(bin: Int): Double = real[bin] * real[bin] + imaginary[bin] * imaginary[bin]

    private fun transform() {
        var j = 0
        for (i in 1 until frameSize) {
            var bit = frameSize shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val realValue = real[i]
                real[i] = real[j]
                real[j] = realValue
                val imaginaryValue = imaginary[i]
                imaginary[i] = imaginary[j]
                imaginary[j] = imaginaryValue
            }
        }

        var length = 2
        while (length <= frameSize) {
            val twiddleStep = frameSize / length
            for (start in 0 until frameSize step length) {
                for (offset in 0 until length / 2) {
                    val even = start + offset
                    val odd = even + length / 2
                    val factorReal = twiddleReal[offset * twiddleStep]
                    val factorImaginary = twiddleImaginary[offset * twiddleStep]
                    val oddReal = real[odd] * factorReal - imaginary[odd] * factorImaginary
                    val oddImaginary = real[odd] * factorImaginary + imaginary[odd] * factorReal
                    real[odd] = real[even] - oddReal
                    imaginary[odd] = imaginary[even] - oddImaginary
                    real[even] += oddReal
                    imaginary[even] += oddImaginary
                }
            }
            length *= 2
        }
    }
}

private class FrequencyWeights(private val sampleRate: Int, private val frameSize: Int) {
    val aPowerWeight = DoubleArray(frameSize / 2 + 1)
    val cPowerWeight = DoubleArray(frameSize / 2 + 1)
    val calibrationPowerWeight = DoubleArray(frameSize / 2 + 1) { 1.0 }

    init {
        for (bin in aPowerWeight.indices) {
            val frequency = bin.toDouble() * sampleRate / frameSize
            aPowerWeight[bin] = dbToPower(aWeighting(frequency))
            cPowerWeight[bin] = dbToPower(cWeighting(frequency))
        }
    }

    fun setCalibration(points: List<CalibrationPoint>) {
        if (points.isEmpty()) {
            calibrationPowerWeight.fill(1.0)
            return
        }
        for (bin in calibrationPowerWeight.indices) {
            val frequency = bin.toDouble() * sampleRate / frameSize
            val correctionDb = calibrationCorrectionAt(frequency, points)
            calibrationPowerWeight[bin] = dbToPower(-correctionDb)
        }
    }

    private fun aWeighting(frequency: Double): Double {
        val squared = frequency * frequency
        val numerator = 12194.0 * 12194.0 * squared * squared
        val denominator = (squared + 20.6 * 20.6) * sqrt((squared + 107.7 * 107.7) * (squared + 737.9 * 737.9)) * (squared + 12194.0 * 12194.0)
        return 20.0 * log10(numerator / denominator) + 2.0
    }

    private fun cWeighting(frequency: Double): Double {
        val squared = frequency * frequency
        val numerator = 12194.0 * 12194.0 * squared
        val denominator = (squared + 20.6 * 20.6) * (squared + 12194.0 * 12194.0)
        return 20.0 * log10(numerator / denominator) + 0.06
    }
}

private class SpectrumBands(sampleRate: Int, frameSize: Int) {
    private val spectrumBin = IntArray(frameSize / 2 + 1) { -1 }
    private val spectrumCenters = DoubleArray(SPECTRUM_BINS)
    private val spectrumPower = DoubleArray(SPECTRUM_BINS)
    private val spectrumHoldPower = DoubleArray(SPECTRUM_BINS)
    private val spectrumBands: IntArray

    init {
        val spectrumBinCount = IntArray(SPECTRUM_BINS)
        val lowestBinFrequency = DoubleArray(SPECTRUM_BINS)
        val highestBinFrequency = DoubleArray(SPECTRUM_BINS)
        for (bin in spectrumBin.indices) {
            val frequency = bin.toDouble() * sampleRate / frameSize
            if (frequency in 20.0..20000.0) {
                val band = (ln(frequency / 20.0) / ln(1000.0) * SPECTRUM_BINS)
                    .toInt()
                    .coerceAtMost(SPECTRUM_BINS - 1)
                spectrumBin[bin] = band
                spectrumBinCount[band]++
                if (spectrumBinCount[band] == 1) {
                    lowestBinFrequency[band] = frequency
                }
                highestBinFrequency[band] = frequency
            }
        }
        for (band in 0 until SPECTRUM_BINS) {
            if (spectrumBinCount[band] > 0) {
                spectrumCenters[band] = sqrt(lowestBinFrequency[band] * highestBinFrequency[band])
            }
        }
        spectrumBands = (0 until SPECTRUM_BINS).filter { spectrumBinCount[it] > 0 }.toIntArray()
    }

    fun beginFrame() {
        spectrumPower.fill(0.0)
    }

    fun addToBand(bin: Int, power: Double) {
        val band = spectrumBin[bin]
        if (band >= 0) {
            spectrumPower[band] += power
        }
    }

    fun bandLevels(offsetDb: Double): SpectrumBandLevels {
        val spectrum = ArrayList<SpectrumPoint>(spectrumBands.size)
        val spectrumHold = ArrayList<SpectrumPoint>(spectrumBands.size)
        for (index in spectrumBands) {
            spectrumHoldPower[index] = maxOf(spectrumHoldPower[index], spectrumPower[index])
            val frequency = spectrumCenters[index]
            spectrum.add(SpectrumPoint(frequency, level(spectrumPower[index], offsetDb)))
            spectrumHold.add(SpectrumPoint(frequency, level(spectrumHoldPower[index], offsetDb)))
        }
        return SpectrumBandLevels(live = spectrum, held = spectrumHold)
    }

    fun resetHold() {
        spectrumHoldPower.fill(0.0)
    }
}

private data class SpectrumBandLevels(
    val live: List<SpectrumPoint>,
    val held: List<SpectrumPoint>
)

private class LevelTotals {
    var smoothedAPower = 0.0
        private set
    var smoothedCPower = 0.0
        private set
    var peakAPower = FLOOR_POWER
        private set
    var peakCPower = FLOOR_POWER
        private set
    private var totalAPower = 0.0
    private var totalCPower = 0.0
    private var totalSamples = 0L

    val averageAPower: Double
        get() = totalAPower / totalSamples

    val averageCPower: Double
        get() = totalCPower / totalSamples

    fun addFrame(
        aPower: Double,
        cPower: Double,
        speed: ResponseSpeed,
        elapsedSeconds: Double,
        sampleCount: Int
    ) {
        val timeConstant = when (speed) {
            ResponseSpeed.FAST -> 0.125
            ResponseSpeed.SLOW -> 1.0
        }
        val smoothing = 1.0 - exp(-elapsedSeconds / timeConstant)
        smoothedAPower += (aPower - smoothedAPower) * smoothing
        smoothedCPower += (cPower - smoothedCPower) * smoothing
        totalAPower += aPower * sampleCount
        totalCPower += cPower * sampleCount
        totalSamples += sampleCount
        peakAPower = maxOf(peakAPower, smoothedAPower)
        peakCPower = maxOf(peakCPower, smoothedCPower)
    }

    fun reset() {
        smoothedAPower = 0.0
        smoothedCPower = 0.0
        totalAPower = 0.0
        totalCPower = 0.0
        totalSamples = 0L
        peakAPower = FLOOR_POWER
        peakCPower = FLOOR_POWER
    }
}

private fun level(power: Double, offsetDb: Double): Double {
    return maxOf(FLOOR_DB + offsetDb, 10.0 * log10(power.coerceAtLeast(FLOOR_POWER)) + offsetDb)
}

private fun dbToPower(db: Double): Double = 10.0.pow(db / 10.0)

private fun log10(value: Double): Double = ln(value) / LN_TEN

private fun peakLog(power: Double): Double = ln(power.coerceAtLeast(Double.MIN_VALUE))
