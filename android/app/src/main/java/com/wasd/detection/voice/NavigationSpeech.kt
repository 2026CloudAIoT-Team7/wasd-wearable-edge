package com.wasd.detection.voice

internal data class NavigationCue(val text: String, val afterCurrent: Boolean = false)

internal data class StepSpeech(val ahead: String, val atTurn: String? = null)

/** Reads the first guidance in full, then uses the closest distance to each maneuver to absorb GPS jitter. */
internal class ManeuverAnnouncements {
    private val closestByStep = mutableMapOf<String, Int>()
    private var startAnnounced = false

    fun reset() = closestByStep.clear()

    fun cue(guidance: Guidance, summary: RouteSummary, destinationName: String): NavigationCue? {
        // The first full announcement also establishes the current distance for later checkpoints.
        val maneuver = maneuverCue(guidance)
        if (startAnnounced) return maneuver
        startAnnounced = true
        val totals = "${destinationName}까지 전체 거리는 ${summary.distanceMetres}미터, " +
            "예상 시간은 약 ${summary.estimatedMinutes}분입니다."
        return NavigationCue(listOf(totals, guidance.sentence()).filter(String::isNotEmpty).joinToString(" "))
    }

    private fun maneuverCue(guidance: Guidance): NavigationCue? {
        val step = guidance.instructionKey ?: return null
        val speech = guidance.stepSpeech ?: return null
        val distance = guidance.instructionMetres ?: return null
        val previous = closestByStep[step]
        if (previous != null && distance >= previous) return null
        closestByStep[step] = distance

        if (speech.atTurn != null && distance <= TURN_METRES && (previous == null || previous > TURN_METRES)) {
            return NavigationCue(speech.atTurn)
        }
        if (previous == null) {
            // A newly reported step starts from its current distance.
            return if (distance in APPROACH_METRES) NavigationCue(speech.ahead, afterCurrent = true) else null
        }
        return if (APPROACH_METRES.any { previous > it && distance <= it }) {
            NavigationCue(speech.ahead, afterCurrent = true)
        } else null
    }

    private companion object {
        const val TURN_METRES = 5
        val APPROACH_METRES = intArrayOf(300, 100, 20)
    }
}
