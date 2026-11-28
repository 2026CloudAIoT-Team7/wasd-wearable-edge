package com.wasd.detection.voice

import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal class VoiceController(
    context: Context,
    config: VoiceConfig,
    private val location: () -> Coordinates?,
    private val onConnection: (String) -> Unit,
    private val onResult: (String, String?) -> Unit,
    private val onSelected: (String, DestinationCandidate) -> Unit,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val inbox = VoiceInbox.get(context.applicationContext)
    private val search = DestinationSearch(config.apiBaseUrl)
    private val transcriber = OpenAiTranscriber(config.openAiKey)
    private val scope = "phone/" + MessageDigest.getInstance("SHA-256").digest(config.audioKey)
        .joinToString("") { "%02x".format(it) }
    private val receiver = DirectAudioReceiver(config.audioKey, ::receive)
    private val socketWorker = Executors.newSingleThreadExecutor()
    private var poll: ScheduledFuture<*>? = null
    @Volatile private var closed = false

    fun start() {
        worker.execute {
            withInbox {
                inbox.recoverTranscriptions(scope)
                inbox.latest(scope)?.let { showResult(it) }
            }
        }
        poll = worker.scheduleWithFixedDelay(::processJobs, 0, 3, TimeUnit.SECONDS)
        socketWorker.execute {
            try {
                receiver.listen()
                post(onConnection, "녹음 수신 준비 · TCP ${DirectAudioReceiver.PORT}")
                while (!closed) receiver.accept()
            } catch (_: IOException) {
                post(onConnection, "녹음 수신 포트를 열 수 없습니다. 앱을 다시 열어 주세요.")
            } catch (_: SecurityException) {
                post(onConnection, "녹음 수신을 위해 로컬 네트워크 권한을 허용해 주세요.")
            } finally {
                receiver.close()
            }
        }
    }

    fun retry() {
        if (closed) return
        worker.execute {
            withInbox { inbox.retry(scope) }
            processJobs()
        }
    }

    override fun close() {
        closed = true
        poll?.cancel(false)
        receiver.close()
        socketWorker.shutdown()
    }

    private fun post(callback: (String) -> Unit, message: String) {
        main.post { if (!closed) callback(message) }
    }

    private fun showResult(message: String, announcement: String? = null) {
        main.post { if (!closed) onResult(message, announcement) }
    }

    private fun receive(record: Recording): Boolean {
        if (closed) return false
        try {
            val accepted = inbox.receive(scope, record)
            if (accepted) {
                post(onConnection, "C6 녹음 수신 · TCP ${DirectAudioReceiver.PORT}")
                worker.execute(::processJobs)
            }
            return accepted
        } catch (_: SQLiteException) {
            showResult("녹음을 저장할 수 없습니다.")
            return false
        }
    }

    private fun withInbox(work: () -> Unit) {
        if (closed) return
        try {
            work()
        } catch (_: SQLiteException) {
            showResult("음성 처리 기록을 저장하거나 읽을 수 없습니다.")
        }
    }

    private fun processJobs() = withInbox {
        inbox.nextRecording(scope)?.let { recording ->
            inbox.startTranscription(scope, recording.id)
            showResult("OpenAI로 음성을 인식하고 있습니다.")
            var text = ""
            val failure = try {
                text = transcriber.transcribe(wavFromPcm(recording.pcm))
                if (text.isBlank()) "인식된 음성이 없습니다. BOOT를 다시 눌러 말씀해 주세요." else null
            } catch (e: TranscriptionFailure) {
                e.message ?: "음성 인식이 실패했습니다. BOOT를 다시 눌러 말씀해 주세요."
            }
            val choices = inbox.choices(scope)
            if (failure == null) {
                handleTranscript(recording.id, text, choices)
            } else {
                val activeMenu = choices?.takeIf { it.selectedIndex == null }?.menu()
                val status = listOfNotNull(failure, activeMenu).joinToString("\n")
                inbox.finishTranscription(scope, recording.id, text, "stt_error", status, choices)
                showResult(status, failure)
            }
        }
        processPending()
    }

    private fun handleTranscript(id: String, text: String, choices: DestinationChoices?) {
        val heard = "인식한 음성 · $text"
        val active = choices?.takeIf { it.selectedIndex == null }
        when (val reply = interpretDestinationReply(text, active)) {
            is DestinationReply.Search -> {
                inbox.finishTranscription(scope, id, reply.query, "pending", heard, null)
                showResult(heard)
            }
            is DestinationReply.Select -> {
                val menu = checkNotNull(active)
                val place = menu.places[reply.index]
                val status = "$heard\n목적지 선택 완료 · ${place.label()}"
                inbox.finishTranscription(scope, id, text, "selected", status, menu.copy(selectedIndex = reply.index))
                showResult(status, "${reply.index + 1}번 ${place.name}을 목적지로 선택했습니다.")
                main.post { if (!closed) onSelected(id, place) }
            }
            DestinationReply.RetryInput -> {
                val prompt = "BOOT를 눌러 목적지를 다시 말씀해 주세요."
                val status = "$heard\n$prompt"
                inbox.finishTranscription(scope, id, text, "retry_input", status, null)
                showResult(status, prompt)
            }
            DestinationReply.RepeatChoices, DestinationReply.Clarify -> {
                val prompt = when {
                    active == null -> "BOOT를 눌러 목적지 이름을 말씀해 주세요."
                    reply == DestinationReply.RepeatChoices -> active.announcement()
                    else -> "후보를 구분하기 어렵습니다. ${active.announcement()}"
                }
                val screenHint = if (active == null) prompt else selectionHint
                val status = listOfNotNull(heard, active?.menu(), screenHint).joinToString("\n")
                inbox.finishTranscription(scope, id, text, "done", status, choices)
                showResult(status, prompt)
            }
        }
    }

    private fun processPending() = withInbox {
        for (job in inbox.due(scope)) {
            if (closed) break
            val position = try { location() } catch (_: SecurityException) { null }
            if (position == null || !position.valid()) {
                val status = "인식한 음성 · ${job.text}\n현재 위치를 기다리고 있습니다."
                inbox.update(scope, job, "pending", status, job.attempts, 10000)
                showResult(status)
                continue
            }
            showResult("인식한 음성 · ${job.text}\n목적지 후보를 검색하고 있습니다.")
            try {
                val places = search.find(job.text, position)
                val choices = if (places.isEmpty()) null else DestinationChoices(job.text, places)
                val emptyMessage = "검색 결과가 없습니다. BOOT를 눌러 목적지를 다시 말씀해 주세요."
                val detail = if (choices == null) emptyMessage else "${choices.menu()}\n$selectionHint"
                val status = "인식한 음성 · ${job.text}\n$detail"
                inbox.completeSearch(scope, job, status, choices)
                showResult(status, choices?.searchAnnouncement() ?: "${job.text} $emptyMessage")
            } catch (e: SearchFailure) {
                val attempt = job.attempts + 1
                val retry = e.transient && attempt <= retryDelays.size
                val detail = if (retry) "잠시 후 다시 검색합니다." else "다시 시도할 수 있습니다."
                val status = "인식한 음성 · ${job.text}\n${e.message} $detail"
                inbox.update(scope, job, if (retry) "pending" else "search_error", status, attempt,
                    if (retry) retryDelays[attempt - 1] else 0)
                showResult(status, if (retry) null else e.message)
            }
        }
    }

    private companion object {
        const val selectionHint = "BOOT를 눌러 후보 번호를 말씀해 주세요. 원하는 곳이 없으면 다시 또는 새 목적지를 말씀해 주세요."
        val retryDelays = longArrayOf(3000, 15000)
        // A single worker also serializes in-flight requests across Activity recreation.
        val worker = Executors.newSingleThreadScheduledExecutor()
    }
}
