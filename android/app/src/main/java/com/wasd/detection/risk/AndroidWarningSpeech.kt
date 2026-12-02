package com.wasd.detection.risk

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale

/** Owns the selected Android TTS engine. Call it from the main thread. */
internal class AndroidWarningSpeech(
    private val context: Context,
    private val onStatus: (String?) -> Unit,
    private val onVoiceChanged: (String?, String?) -> Unit,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var ready = false
    private var closed = false
    private var binding = 0
    private var utteranceId: String? = null
    private enum class Playback { WARNING, DESTINATION, SAMPLE }
    private var playback: Playback? = null
    private var pendingDestination: String? = null
    private var queuedDestination: String? = null
    private var nextId = 0L
    private var statusReported = false
    private var reportedProblem: String? = null

    val isSpeaking: Boolean
        get() = playback == Playback.WARNING

    fun connect(useSamsung: Boolean, preferredVoice: String?) {
        if (closed || engine != null) return
        val token = ++binding
        onVoiceChanged(null, null)
        val requested = if (useSamsung) SAMSUNG_ENGINE else null
        if (useSamsung && !samsungAvailable(context)) {
            report("삼성 TTS를 찾을 수 없습니다. Galaxy Store에서 삼성 TTS를 확인하거나 휴대폰 기본 TTS를 선택해 주세요.")
            return
        }
        try {
            engine = TextToSpeech(context.applicationContext, { result ->
                main.post { if (token == binding) initialize(result, requested, preferredVoice) }
            }, requested)
        } catch (_: RuntimeException) {
            report("Android 음성 출력을 시작할 수 없습니다.")
        }
    }

    fun koreanVoices(): List<Voice> = try {
        engine?.voices.orEmpty().filter { it.isKorean() && it.isInstalled() }
            .sortedWith(compareBy({ it.isNetworkConnectionRequired }, { it.name }))
    } catch (_: RuntimeException) {
        emptyList()
    }

    private fun initialize(result: Int, requested: String?, preferredVoice: String?) {
        val tts = engine ?: return
        if (closed) return
        if (result != TextToSpeech.SUCCESS) {
            report(if (requested == SAMSUNG_ENGINE) "삼성 TTS에 연결할 수 없습니다. 삼성 TTS 설정을 확인해 주세요."
                else "Android 음성 출력을 시작할 수 없습니다.")
            return
        }

        val setupProblem = try {
            // The engine loads its configured voice at connection time. Keep it when it is Korean.
            val chosen = preferredVoice?.let { name -> koreanVoices().find { it.name == name } }
            val applied = chosen != null && tts.setVoice(chosen) == TextToSpeech.SUCCESS
            val current = tts.voice
            val koreanReady = applied || (current != null && current.isKorean() && current.isInstalled()) ||
                (tts.setLanguage(Locale.KOREA) >= TextToSpeech.LANG_AVAILABLE && tts.voice?.isInstalled() != false)
            if (!koreanReady) {
                if (requested == SAMSUNG_ENGINE) "삼성 TTS 설정에서 한국어 음성 데이터를 설치해 주세요."
                else "Android 음성 출력 설정에서 한국어 음성 데이터를 확인해 주세요."
            } else {
                val listener = object : UtteranceProgressListener() {
                    override fun onStart(id: String?) = Unit
                    override fun onDone(id: String?) = complete(id)
                    override fun onStop(id: String?, interrupted: Boolean) = complete(id)

                    @Suppress("OVERRIDE_DEPRECATION")
                    override fun onError(id: String?) =
                        complete(id, "Android 음성을 재생할 수 없습니다.")
                }
                tts.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build())
                if (tts.setOnUtteranceProgressListener(listener) != TextToSpeech.SUCCESS)
                    "Android 음성 출력을 시작할 수 없습니다."
                else null
            }
        } catch (_: RuntimeException) {
            "Android 음성 출력을 시작할 수 없습니다."
        }

        ready = setupProblem == null
        val enginePackage = requested ?: tts.defaultEngine
        val label = tts.engines.orEmpty().firstOrNull { it.name == enginePackage }?.label ?: enginePackage
        onVoiceChanged(label, if (ready) tts.voice?.name else null)
        report(setupProblem)
        playDestinationWhenIdle()
    }

    fun speak(text: String, interrupt: Boolean): Boolean {
        if (isSpeaking && !interrupt) return false
        return play(text, Playback.WARNING)
    }

    /** Real warnings and route announcements can interrupt a settings preview. */
    fun speakSample(text: String): Boolean {
        if (playback == Playback.WARNING || playback == Playback.DESTINATION) return false
        return play(text, Playback.SAMPLE)
    }

    fun announceDestination(text: String?, afterCurrent: Boolean = false) {
        if (text != null && afterCurrent && pendingDestination != null) {
            queuedDestination = text
            return
        }
        queuedDestination = null
        pendingDestination = text
        if (playback == Playback.DESTINATION || (text != null && playback == Playback.SAMPLE)) stopActiveUtterance()
        playDestinationWhenIdle()
    }

    private fun playDestinationWhenIdle() {
        val text = pendingDestination ?: return
        if (ready && utteranceId == null && !play(text, Playback.DESTINATION)) {
            pendingDestination = null
            queuedDestination = null
        }
    }

    private fun play(text: String, kind: Playback): Boolean {
        val tts = engine ?: return false
        if (!ready || closed || text.isBlank()) return false
        val previous = utteranceId
        val previousPlayback = playback
        val id = "${kind.name}-${nextId++}"
        utteranceId = id
        playback = kind
        val accepted = try {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.SUCCESS
        } catch (_: RuntimeException) {
            false
        }
        if (accepted) {
            main.post { if (id == utteranceId) report(null) }
        } else {
            utteranceId = previous
            playback = previousPlayback
            report("Android 음성을 재생할 수 없습니다.")
        }
        return accepted
    }

    private fun complete(id: String?, problem: String? = null) {
        main.post {
            if (id != null && id == utteranceId && !closed) {
                if (playback == Playback.DESTINATION) {
                    pendingDestination = queuedDestination
                    queuedDestination = null
                }
                utteranceId = null
                playback = null
                report(problem)
                playDestinationWhenIdle()
            }
        }
    }

    private fun report(problem: String?) {
        if (closed || (statusReported && problem == reportedProblem)) return
        statusReported = true
        reportedProblem = problem
        onStatus(problem)
    }

    fun stopWarning() {
        if (!isSpeaking) return
        stopActiveUtterance()
        playDestinationWhenIdle()
    }

    fun stop() {
        pendingDestination = null
        queuedDestination = null
        stopActiveUtterance()
    }

    private fun stopActiveUtterance() {
        utteranceId = null
        playback = null
        try {
            engine?.stop()
        } catch (_: RuntimeException) {
            // A disconnected engine has no utterance left to stop.
        }
    }

    /** Resume pending directions when a settings change requires binding a new engine. */
    fun switchEngine(useSamsung: Boolean, preferredVoice: String?) {
        val pending = pendingDestination
        val queued = queuedDestination
        disconnect()
        pendingDestination = pending
        queuedDestination = queued
        connect(useSamsung, preferredVoice)
    }

    fun disconnect() {
        ++binding
        ready = false
        statusReported = false
        stop()
        try {
            engine?.shutdown()
        } catch (_: RuntimeException) {
            // The service may have disconnected already.
        } finally {
            engine = null
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        disconnect()
    }

    private fun Voice.isKorean() = locale.language == Locale.KOREAN.language || locale.language == "kor"

    private fun Voice.isInstalled() = TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in features.orEmpty()

    companion object {
        const val SAMSUNG_ENGINE = "com.samsung.SMT"

        fun samsungAvailable(context: Context): Boolean {
            val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE).setPackage(SAMSUNG_ENGINE)
            return context.packageManager.queryIntentServices(intent, 0).isNotEmpty()
        }
    }
}
