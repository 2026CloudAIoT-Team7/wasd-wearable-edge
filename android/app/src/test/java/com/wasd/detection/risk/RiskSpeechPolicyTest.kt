package com.wasd.detection.risk

import com.wasd.detection.RiskFeedback
import org.junit.Assert.assertEquals
import org.junit.Test

class RiskSpeechPolicyTest {
    private val warning = RiskFeedback(1, "WARNING", "전방에 보행자가 접근 중입니다.", "3",
        "APPROACHING_PERSON", setOf("3"), 3500)
    private val safe = RiskFeedback(0, "SAFE", null, null, "PATH_CLEAR", emptySet(), 3500)
    private val critical = warning.copy(level = 2, name = "CRITICAL", trackId = "9",
        sentence = "우측에 차량이 접근 중입니다.", hazardType = "APPROACHING_VEHICLE", activeTrackIds = setOf("3", "9"))

    @Test fun repeatsOfTheSameVisibleTrackSpeakOnce() {
        val policy = RiskSpeechPolicy()
        val spoken = mutableListOf<String>()
        val speak = { text: String, _: Boolean -> spoken.add(text) }
        policy.update(warning, 100, false, speak)
        policy.update(warning, 200, false, speak)
        assertEquals(listOf(warning.sentence), spoken)
        policy.update(safe, 300, false, speak)
        policy.update(warning, 400, false, speak)
        assertEquals(listOf(warning.sentence, warning.sentence), spoken)
    }

    @Test fun criticalWarningInterruptsWarningAndHonorsCooldown() {
        val policy = RiskSpeechPolicy()
        val spoken = mutableListOf<Pair<String, Boolean>>()
        val speak = { text: String, interrupt: Boolean -> spoken.add(text to interrupt) }
        policy.update(warning, 100, false, speak)
        policy.update(critical, 200, true, speak)
        policy.update(critical, 3600, false, speak)
        policy.update(critical, 3800, true, speak)
        policy.update(critical, 3801, false, speak)
        assertEquals(listOf(warning.sentence to false, critical.sentence to true, critical.sentence to true), spoken)
    }

    @Test fun unavailableEngineCanSpeakOnceItBecomesReady() {
        val policy = RiskSpeechPolicy()
        val spoken = mutableListOf<String>()
        policy.update(warning, 100, false) { _, _ -> false }
        policy.update(warning, 200, false) { text, _ -> spoken.add(text) }
        assertEquals(listOf(warning.sentence), spoken)
    }
}
