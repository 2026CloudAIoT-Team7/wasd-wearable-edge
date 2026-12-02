package com.wasd.mobile

import android.content.Context
import android.os.SystemClock
import com.wasd.detection.RiskFeedback
import com.wasd.detection.risk.AndroidWarningSpeech
import com.wasd.detection.risk.PhoneWarningVibration
import com.wasd.detection.risk.RiskSpeechPolicy

/** Shares one foreground speech engine between route guidance, hazard alerts and settings samples. */
internal class WasdSpeechSettings(
    context: Context,
    private val onChanged: () -> Unit,
    private val onMessage: (String) -> Unit,
) : AutoCloseable {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("walking_speech", Context.MODE_PRIVATE)
    private val speech = AndroidWarningSpeech(app, ::onStatus, ::onVoiceChanged)
    private val vibration = PhoneWarningVibration(app)
    private val policy = RiskSpeechPolicy()
    private var currentRisk: RiskFeedback? = null
    private var active = false
    private var connecting = false
    private var sampleRequested = false
    private var problem: String? = null

    var samsungSelected = preferences.getBoolean("samsung", false)
        private set
    var preferredVoice: String? = preferences.getString("voice", null)
        private set
    private var samsungAvailable = AndroidWarningSpeech.samsungAvailable(app)
    var voices: List<String> = emptyList()
        private set

    fun start() {
        if (active) return
        active = true
        samsungAvailable = AndroidWarningSpeech.samsungAvailable(app)
        if (samsungSelected && !samsungAvailable) {
            samsungSelected = false
            preferences.edit().putBoolean("samsung", false).apply()
            onMessage("삼성 TTS를 사용할 수 없어 휴대폰 기본 TTS로 안내해요.")
        }
        connect(switching = false)
    }

    fun stop() {
        active = false
        connecting = false
        sampleRequested = false
        currentRisk = null
        policy.reset()
        vibration.reset()
        speech.disconnect()
    }

    fun selectEngine(useSamsung: Boolean) {
        if (useSamsung && !samsungAvailable) {
            onMessage("이 휴대폰에서는 삼성 TTS를 사용할 수 없어요.")
            return
        }
        if (samsungSelected == useSamsung) return
        samsungSelected = useSamsung
        preferences.edit().putBoolean("samsung", useSamsung).apply()
        reconnect()
    }

    fun selectVoice(name: String?) {
        if (!samsungSelected || (name != null && name !in voices) || preferredVoice == name) return
        preferredVoice = name
        preferences.edit().putString("voice", name).apply()
        reconnect()
    }

    private fun reconnect() {
        sampleRequested = false
        if (active) connect(switching = true) else onChanged()
    }

    private fun connect(switching: Boolean) {
        connecting = true
        problem = null
        val voice = preferredVoice.takeIf { samsungSelected }
        if (switching) {
            if (speech.isSpeaking) policy.reset()
            speech.switchEngine(samsungSelected, voice)
        } else {
            speech.connect(samsungSelected, voice)
        }
    }

    private fun onVoiceChanged(engine: String?, voice: String?) {
        voices = if (samsungSelected && engine != null) speech.koreanVoices().map { it.name } else emptyList()
        if (samsungSelected && voice != null && preferredVoice != null && preferredVoice !in voices) {
            preferredVoice = null
            preferences.edit().remove("voice").apply()
        }
        onChanged()
    }

    private fun onStatus(error: String?) {
        connecting = false
        problem = error
        if (error != null) onMessage(error) else speakCurrentRisk()
        if (sampleRequested) {
            sampleRequested = false
            if (error == null) playSample()
        }
    }

    fun onRisk(feedback: RiskFeedback?) {
        if (!active) return
        currentRisk = feedback
        vibration.update(feedback?.level)
        speakCurrentRisk()
    }

    private fun speakCurrentRisk() {
        val feedback = currentRisk ?: return
        policy.update(feedback, SystemClock.elapsedRealtime(), speech.isSpeaking, speech::speak)
    }

    fun clearRisk() {
        currentRisk = null
        policy.reset()
        vibration.reset()
        speech.stopWarning()
    }

    fun announceDestination(text: String?, afterCurrent: Boolean = false) {
        if (active) speech.announceDestination(text, afterCurrent)
    }

    fun sample(withVibration: Boolean) {
        if (!active) return
        if (withVibration) vibration.sampleCaution()
        if (connecting) sampleRequested = true else playSample()
    }

    private fun playSample() {
        if (!speech.speakSample("샘플 경고입니다. 정면에서 자전거가 접근 중입니다.")) {
            onMessage(problem ?: "현재 안내가 끝난 뒤 다시 들어 주세요.")
        }
    }

    override fun close() {
        stop()
        speech.close()
    }
}
