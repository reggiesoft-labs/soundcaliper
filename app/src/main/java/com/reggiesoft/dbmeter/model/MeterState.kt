package com.reggiesoft.dbmeter.model

import com.reggiesoft.dbmeter.audio.AudioInput
import com.reggiesoft.dbmeter.audio.CalibrationPoint
import com.reggiesoft.dbmeter.audio.Measurement
import com.reggiesoft.dbmeter.audio.ResponseSpeed

enum class MeterTab { METER, RTA, SETTINGS }

const val AUTOMATIC_INPUT_KEY = "auto"
const val DEFAULT_OFFSET_DB = 110.0
const val REFERENCE_LEVEL_DB = 94.0

data class MeterSettings(
    val speed: ResponseSpeed = ResponseSpeed.FAST,
    val inputKey: String = AUTOMATIC_INPUT_KEY,
    val keepAwake: Boolean = false,
    val offsetDb: Double = DEFAULT_OFFSET_DB,
    val levelCalibrated: Boolean = false,
    val calibrationFileName: String = "",
    val calibrationPoints: List<CalibrationPoint> = emptyList()
) {
    val calibrated: Boolean
        get() = levelCalibrated || calibrationFileName.isNotEmpty()
}

data class MeterState(
    val settings: MeterSettings = MeterSettings(),
    val measurement: Measurement = Measurement(),
    val inputs: List<AudioInput> = emptyList(),
    val tab: MeterTab = MeterTab.METER,
    val visible: Boolean = false,
    val permissionGranted: Boolean = false,
    val paused: Boolean = false,
    val capturing: Boolean = false,
    val hasReading: Boolean = false,
    val routeLabel: String = "",
    val actualInputKey: String = AUTOMATIC_INPUT_KEY,
    val unprocessed: Boolean = false,
    val failure: String = "",
    val calibrationError: String = "",
    val resetVersion: Int = 0,
    val startAttempt: Int = 0
)
