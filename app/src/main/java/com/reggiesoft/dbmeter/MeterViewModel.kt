package com.reggiesoft.dbmeter

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.reggiesoft.dbmeter.audio.AudioCapture
import com.reggiesoft.dbmeter.audio.CaptureEvent
import com.reggiesoft.dbmeter.audio.Measurement
import com.reggiesoft.dbmeter.audio.ProcessingConfig
import com.reggiesoft.dbmeter.audio.ResponseSpeed
import com.reggiesoft.dbmeter.data.SettingsStore
import com.reggiesoft.dbmeter.model.AUTOMATIC_INPUT_KEY
import com.reggiesoft.dbmeter.model.DEFAULT_OFFSET_DB
import com.reggiesoft.dbmeter.model.MeterSettings
import com.reggiesoft.dbmeter.model.MeterState
import com.reggiesoft.dbmeter.model.MeterTab
import com.reggiesoft.dbmeter.model.REFERENCE_LEVEL_DB
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class MeterViewModel(application: Application) : AndroidViewModel(application) {
    private val store = SettingsStore(application)
    private val audio = AudioCapture(application)
    private val _uiState = MutableStateFlow(
        MeterState(
            settings = store.load(),
            permissionGranted = ContextCompat.checkSelfPermission(application, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        )
    )
    val uiState = _uiState.asStateFlow()

    private val captureConfig = _uiState.map { state -> processingConfig(state) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, processingConfig(_uiState.value))

    init {
        viewModelScope.launch {
            audio.inputs().distinctUntilChanged().collect { inputs ->
                _uiState.update { it.copy(inputs = inputs) }
                val selected = _uiState.value.settings.inputKey
                if (selected != AUTOMATIC_INPUT_KEY && inputs.none { it.key == selected }) {
                    selectInput(AUTOMATIC_INPUT_KEY)
                }
            }
        }
        viewModelScope.launch {
            uiState.map { state ->
                CaptureRequest(
                    active = state.visible && state.permissionGranted && !state.paused && state.failure.isEmpty(),
                    inputKey = state.settings.inputKey,
                    startAttempt = state.startAttempt
                )
            }.distinctUntilChanged().collectLatest { request ->
                if (request.active) {
                    try {
                        audio.capture(inputKey = request.inputKey, config = captureConfig)
                            .buffer(0)
                            .collect { event ->
                                when (event) {
                                    is CaptureEvent.Route -> _uiState.update {
                                        val changed = it.actualInputKey != AUTOMATIC_INPUT_KEY && it.actualInputKey != event.key
                                        it.copy(
                                            capturing = true, routeLabel = event.label,
                                            actualInputKey = event.key, unprocessed = event.unprocessed,
                                            resetVersion = if (changed) { it.resetVersion + 1 } else { it.resetVersion },
                                            measurement = if (changed) { Measurement() } else { it.measurement },
                                            hasReading = !changed && it.hasReading
                                        )
                                    }
                                    is CaptureEvent.Reading -> _uiState.update {
                                        it.copy(measurement = event.value, hasReading = true)
                                    }
                                }
                            }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        val stillGranted = ContextCompat.checkSelfPermission(application, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                        _uiState.update {
                            it.copy(failure = failure.message ?: failure.javaClass.simpleName, capturing = false, permissionGranted = stillGranted)
                        }
                    } finally {
                        _uiState.update { it.copy(capturing = false) }
                    }
                }
            }
        }
    }

    fun setVisible(visible: Boolean) {
        _uiState.update { it.copy(visible = visible) }
    }

    fun setPermission(granted: Boolean) {
        _uiState.update { it.copy(permissionGranted = granted, failure = "") }
    }

    fun selectTab(tab: MeterTab) {
        _uiState.update { it.copy(tab = tab) }
    }

    fun togglePause() {
        _uiState.update { it.copy(paused = !it.paused) }
    }

    fun retry() {
        _uiState.update { it.copy(failure = "", startAttempt = it.startAttempt + 1) }
    }

    fun reset() {
        _uiState.update {
            it.copy(measurement = Measurement(), hasReading = false, resetVersion = it.resetVersion + 1)
        }
    }

    fun setSpeed(speed: ResponseSpeed) {
        saveSettings(_uiState.value.settings.copy(speed = speed))
    }

    fun setKeepAwake(awake: Boolean) {
        saveSettings(_uiState.value.settings.copy(keepAwake = awake))
    }

    fun selectInput(key: String) {
        val current = _uiState.value.settings
        val calibration = store.forInput(key)
        val next = current.copy(
            inputKey = key,
            offsetDb = calibration.offsetDb,
            levelCalibrated = calibration.levelCalibrated,
            calibrationFileName = calibration.calibrationFileName,
            calibrationPoints = calibration.calibrationPoints
        )
        replaceCalibration(next)
    }

    fun calibrate(referenceDb: Double) {
        val state = _uiState.value
        if (!state.capturing || !state.hasReading || state.paused) {
            return
        }
        val key = effectiveInputKey(state)
        val corrected = state.settings.offsetDb + referenceDb - state.measurement.aDb
        replaceCalibration(state.settings.copy(inputKey = key, offsetDb = corrected, levelCalibrated = true))
    }

    fun loadCalibrationContent(fileName: String, content: String) {
        val state = _uiState.value
        val key = effectiveInputKey(state)
        val profile = store.saveCalibrationFile(key = key, fileName = fileName, content = content)
        val stored = store.forInput(key)
        val offset = if (profile.sensFactor != null) {
            REFERENCE_LEVEL_DB - profile.sensFactor
        } else {
            stored.offsetDb
        }
        val next = state.settings.copy(
            inputKey = key,
            offsetDb = offset,
            levelCalibrated = if (profile.sensFactor != null) true else stored.levelCalibrated,
            calibrationFileName = profile.fileName,
            calibrationPoints = profile.points
        )
        replaceCalibration(next)
    }

    fun loadCalibrationUri(uri: Uri) {
        try {
            val content = getApplication<Application>().contentResolver.openInputStream(uri)?.use { stream ->
                stream.bufferedReader().readText()
            } ?: throw IOException("Could not read selected file")
            val fileName = queryDisplayName(uri).ifEmpty { "calibration.txt" }
            loadCalibrationContent(fileName = fileName, content = content)
            _uiState.update { it.copy(calibrationError = "") }
        } catch (failure: Exception) {
            _uiState.update { it.copy(calibrationError = failure.message ?: "Invalid calibration file") }
        }
    }

    fun removeCalibrationFile() {
        val state = _uiState.value
        val key = effectiveInputKey(state)
        store.removeCalibrationFile(key)
        val stored = store.forInput(key)
        val next = state.settings.copy(
            inputKey = key,
            offsetDb = stored.offsetDb,
            levelCalibrated = stored.levelCalibrated,
            calibrationFileName = "",
            calibrationPoints = emptyList()
        )
        replaceCalibration(next)
    }

    fun clearCalibrationError() {
        _uiState.update { it.copy(calibrationError = "") }
    }

    fun resetCalibration() {
        val state = _uiState.value
        val key = effectiveInputKey(state)
        store.removeCalibrationFile(key)
        replaceCalibration(
            state.settings.copy(
                inputKey = key,
                offsetDb = DEFAULT_OFFSET_DB,
                levelCalibrated = false,
                calibrationFileName = "",
                calibrationPoints = emptyList()
            )
        )
    }

    private fun effectiveInputKey(state: MeterState): String = when {
        state.settings.inputKey != AUTOMATIC_INPUT_KEY -> state.settings.inputKey
        state.actualInputKey.isNotEmpty() && state.actualInputKey != AUTOMATIC_INPUT_KEY -> state.actualInputKey
        else -> AUTOMATIC_INPUT_KEY
    }

    private fun queryDisplayName(uri: Uri): String {
        var name = ""
        val cursor = getApplication<Application>().contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )
        cursor?.use {
            if (it.moveToFirst()) {
                val index = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) {
                    name = it.getString(index).orEmpty()
                }
            }
        }
        return name
    }

    private fun replaceCalibration(settings: MeterSettings) {
        store.save(settings)
        _uiState.update {
            it.copy(
                settings = settings,
                measurement = Measurement(),
                hasReading = false,
                resetVersion = it.resetVersion + 1,
                routeLabel = "",
                failure = "",
                calibrationError = ""
            )
        }
    }

    private fun saveSettings(settings: MeterSettings) {
        store.save(settings)
        _uiState.update { it.copy(settings = settings) }
    }

    private fun processingConfig(state: MeterState): ProcessingConfig {
        return ProcessingConfig(
            speed = state.settings.speed,
            offsetDb = state.settings.offsetDb,
            calibrationPoints = state.settings.calibrationPoints,
            resetEpoch = state.resetVersion
        )
    }
}

private data class CaptureRequest(val active: Boolean, val inputKey: String, val startAttempt: Int)
