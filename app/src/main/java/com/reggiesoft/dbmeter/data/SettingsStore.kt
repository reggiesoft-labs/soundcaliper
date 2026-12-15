package com.reggiesoft.dbmeter.data

import android.app.Application
import androidx.core.content.edit
import com.reggiesoft.dbmeter.audio.CalibrationProfile
import com.reggiesoft.dbmeter.audio.ResponseSpeed
import com.reggiesoft.dbmeter.audio.parseCalibrationFile
import com.reggiesoft.dbmeter.model.AUTOMATIC_INPUT_KEY
import com.reggiesoft.dbmeter.model.DEFAULT_OFFSET_DB
import com.reggiesoft.dbmeter.model.MeterSettings
import java.io.File
import java.security.MessageDigest

class SettingsStore(application: Application) {
    private val preferences = application.getSharedPreferences("meter", Application.MODE_PRIVATE)
    private val filesDir = application.filesDir

    fun load(): MeterSettings {
        val input = preferences.getString("input", AUTOMATIC_INPUT_KEY).orEmpty()
        return forInput(input).copy(
            speed = if (preferences.getBoolean("slow", false)) {
                ResponseSpeed.SLOW
            } else {
                ResponseSpeed.FAST
            },
            keepAwake = preferences.getBoolean("awake", false)
        )
    }

    fun forInput(key: String): MeterSettings {
        val fileName = preferences.getString("calFile.$key", null)
        val points = if (fileName != null) {
            val file = calFile(key)
            if (file.exists()) {
                try {
                    parseCalibrationFile(file.readText(), fileName).points
                } catch (_: Exception) {
                    emptyList()
                }
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }
        val levelKey = "levelCalibrated.$key"
        val levelCalibrated = if (preferences.contains(levelKey)) {
            preferences.getBoolean(levelKey, false)
        } else {
            preferences.getBoolean("calibrated.$key", false)
        }
        return MeterSettings(
            inputKey = key,
            offsetDb = preferences.getFloat("offset.$key", DEFAULT_OFFSET_DB.toFloat()).toDouble(),
            levelCalibrated = levelCalibrated,
            calibrationFileName = fileName.orEmpty(),
            calibrationPoints = points
        )
    }

    fun save(settings: MeterSettings) {
        preferences.edit {
            putString("input", settings.inputKey)
            putBoolean("slow", settings.speed == ResponseSpeed.SLOW)
            putBoolean("awake", settings.keepAwake)
            putFloat("offset.${settings.inputKey}", settings.offsetDb.toFloat())
            putBoolean("levelCalibrated.${settings.inputKey}", settings.levelCalibrated)
            remove("calibrated.${settings.inputKey}")
        }
    }

    fun saveCalibrationFile(key: String, fileName: String, content: String): CalibrationProfile {
        val profile = parseCalibrationFile(content, fileName)
        calFile(key).writeText(content)
        preferences.edit {
            putString("calFile.$key", fileName)
        }
        return profile
    }

    fun removeCalibrationFile(key: String) {
        calFile(key).delete()
        legacyCalFile(key).delete()
        preferences.edit {
            remove("calFile.$key")
        }
    }

    private fun calFile(key: String): File {
        val current = File(filesDir, "cal_${key.sha256Hex()}.txt")
        if (!current.exists()) {
            val legacy = legacyCalFile(key)
            if (legacy.exists()) {
                legacy.renameTo(current)
            }
        }
        return current
    }

    private fun legacyCalFile(key: String): File = File(filesDir, "cal_${key.hashCode().toUInt()}.txt")

    private fun String.sha256Hex(): String =
        MessageDigest.getInstance("SHA-256").digest(toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
