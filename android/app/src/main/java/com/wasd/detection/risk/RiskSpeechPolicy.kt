package com.wasd.detection.risk

import com.wasd.detection.RiskFeedback

/** Schedules the evaluator's warning text without queuing one utterance per video frame. */
internal class RiskSpeechPolicy {
    private data class Hazard(val trackId: String, val type: String)

    private val warned = mutableSetOf<Hazard>()
    private val lastCritical = mutableMapOf<Hazard, Long>()
    private var playingLevel = 0

    fun update(feedback: RiskFeedback, nowMs: Long, speaking: Boolean, speak: (String, Boolean) -> Boolean) {
        warned.removeAll { it.trackId !in feedback.activeTrackIds }
        lastCritical.values.removeAll { nowMs - it >= feedback.criticalCooldownMs }

        val message = feedback.sentence?.takeIf { it.isNotBlank() } ?: return
        val hazard = Hazard(feedback.trackId ?: return, feedback.hazardType)
        when (feedback.level) {
            1 -> if (!speaking && hazard !in warned && speak(message, false)) {
                warned.add(hazard)
                playingLevel = 1
            }
            2 -> if ((!speaking || playingLevel == 1) && hazard !in lastCritical && speak(message, true)) {
                lastCritical[hazard] = nowMs
                playingLevel = 2
            }
        }
    }

    fun reset() {
        warned.clear()
        lastCritical.clear()
        playingLevel = 0
    }
}
