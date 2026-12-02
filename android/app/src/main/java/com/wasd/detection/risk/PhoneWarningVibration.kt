package com.wasd.detection.risk

import android.content.Context
import android.os.VibrationEffect
import android.os.Vibrator

internal class PhoneWarningVibration(context: Context) {
    private val vibrator = context.getSystemService(Vibrator::class.java)?.takeIf { it.hasVibrator() }
    private var alertedLevel = 0

    fun update(level: Int?) {
        if (level != 1 && level != 2) {
            reset()
            return
        }
        // Alert once per grade until the scene clears. Give an escalation its own pattern.
        if (level <= alertedLevel) return
        alertedLevel = level
        vibrate(level)
    }

    fun sampleCaution() {
        if (alertedLevel == 0) vibrate(1)
    }

    private fun vibrate(level: Int) {
        val effect = if (level == 1) {
            VibrationEffect.createOneShot(180, VibrationEffect.DEFAULT_AMPLITUDE)
        } else {
            VibrationEffect.createWaveform(longArrayOf(0, 180, 100, 260), -1)
        }
        vibrator?.vibrate(effect)
    }

    fun reset() {
        if (alertedLevel == 0) return
        alertedLevel = 0
        vibrator?.cancel()
    }
}
