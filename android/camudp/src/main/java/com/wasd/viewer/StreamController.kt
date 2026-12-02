package com.wasd.viewer

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** JNI and recording have one owner. Native socket reading runs independently of decoding. */
class StreamController(
    context: Context,
    private val listener: Listener,
    private val analyzer: FrameAnalyzer? = null,
    private val onFrame: ((ReceivedFrame, Bitmap) -> Unit)? = null,
) {
    interface Listener {
        fun onState(active: Boolean, recording: Boolean)
        fun onStatus(message: String)
        fun onRecordingStatus(message: String) = onStatus(message)
        fun onPreview(bitmap: Bitmap) {}
        fun onStats(message: String) {}
        fun onSaved(uri: Uri)
    }

    private enum class RecordRequest { IDLE, RECORD, STOP }

    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val recordRequest = AtomicReference(RecordRequest.IDLE)
    private val preview = AtomicReference<Bitmap?>(null)
    private val previewQueued = AtomicBoolean(false)
    private var worker: Thread? = null

    val recordingRequested: Boolean get() = recordRequest.get() == RecordRequest.RECORD
    val savingRecording: Boolean get() = recordRequest.get() == RecordRequest.STOP

    // Controls are called on the main thread; stop lets the worker finalize the MP4.
    fun start() {
        if (worker != null) return
        running.set(true)
        recordRequest.set(RecordRequest.IDLE)
        listener.onState(true, false)
        listener.onStatus("UDP 5000 포트를 여는 중입니다.")
        worker = Thread(::receive, "camera-frames").apply { start() }
    }
    fun setRecording(enabled: Boolean) {
        if (!running.get()) return
        val accepted = if (enabled) recordRequest.compareAndSet(RecordRequest.IDLE, RecordRequest.RECORD)
            else recordRequest.compareAndSet(RecordRequest.RECORD, RecordRequest.STOP)
        if (accepted) listener.onRecordingStatus(
            if (enabled) "다음 프레임부터 녹화합니다." else "녹화를 저장하고 있습니다."
        )
    }
    fun stop() { running.set(false) }
    private fun state(active: Boolean, recording: Boolean) = main.post { listener.onState(active, recording) }
    private fun status(message: String) = main.post { listener.onStatus(message) }
    private fun recordingStatus(message: String) = main.post { listener.onRecordingStatus(message) }

    private fun publishPreview(bitmap: Bitmap) {
        preview.set(bitmap)
        if (previewQueued.compareAndSet(false, true)) main.post {
            previewQueued.set(false)
            preview.getAndSet(null)?.let { listener.onPreview(it) }
        }
    }

    private fun receive() {
        var handle = 0L
        var failure: String? = null
        val recorder = VideoRecorder(context)
        val analysis = analyzer?.let(::LatestFrameAnalyzer)
        fun finishRecording(reportEmpty: Boolean = false) {
            if (!recorder.isRecording && !reportEmpty) return
            try {
                val uri = recorder.stop()
                if (uri != null) main.post { listener.onSaved(uri) }
                else recordingStatus("저장할 영상 프레임이 없습니다.")
            } catch (e: Exception) {
                Log.e("StreamController", "Recording finalization failed", e)
                recordingStatus("녹화 저장 실패 · ${e.message}")
            }
        }
        try {
            handle = NativeReceiver.start(5000)
            status("영상 대기 중 · ESP32의 수신 IP가 이 휴대폰 주소인지 확인하세요.")
            var session: Long? = null
            var lastFrameAt = SystemClock.elapsedRealtime()
            var statsAt = lastFrameAt
            var decoded = 0
            var bytes = 0L
            var badFrames = 0
            var announcedVideo = false
            while (running.get()) {
                if (savingRecording) {
                    finishRecording(reportEmpty = true)
                    recordRequest.set(RecordRequest.IDLE)
                    state(true, false)
                }
                val frame = NativeReceiver.nextFrame(handle)
                val now = SystemClock.elapsedRealtime()
                if (frame != null && running.get()) {
                    if (session != null && session != frame.session) {
                        val request = recordRequest.getAndUpdate {
                            if (it == RecordRequest.RECORD) RecordRequest.STOP else it
                        }
                        if (request != RecordRequest.IDLE) {
                            recordingStatus("카메라가 다시 연결되었습니다. 녹화는 새로 시작해 주세요.")
                            finishRecording()
                            recordRequest.set(RecordRequest.IDLE)
                            state(true, false)
                        }
                        status("카메라가 다시 연결되었습니다.")
                    }
                    session = frame.session
                    val bitmap = frame.decodeCameraBitmap()
                    if (bitmap != null) {
                        lastFrameAt = now
                        decoded++
                        bytes += frame.jpeg.size
                        if (!announcedVideo) {
                            status("영상 수신 중 · ${bitmap.width} × ${bitmap.height}")
                            announcedVideo = true
                        }
                        analysis?.offer(frame)
                        if (onFrame == null) publishPreview(bitmap) else onFrame.invoke(frame, bitmap)
                        if (recordingRequested) {
                            try {
                                if (!recorder.isRecording) {
                                    recorder.start(bitmap.width, bitmap.height)
                                    state(true, true)
                                    if (recordingRequested) recordingStatus("녹화 중 · MP4")
                                }
                                recorder.writeFrame(bitmap, frame.captureUs)
                            } catch (e: Exception) {
                                Log.e("StreamController", "Recording failed", e)
                                recordRequest.set(RecordRequest.STOP)
                                finishRecording()
                                recordRequest.set(RecordRequest.IDLE)
                                recordingStatus("녹화 오류 · ${e.message}")
                                state(true, false)
                            }
                        }
                    } else badFrames++
                }
                if (now - statsAt >= 1000) {
                    val fps = decoded * 1000.0 / (now - statsAt)
                    val kb = if (decoded == 0) 0.0 else bytes / decoded / 1024.0
                    val gap = (now - lastFrameAt) / 1000
                    val message = if (gap >= 2) "영상 대기 ${gap}초 · Wi-Fi/IP 설정을 확인하세요."
                    else String.format(Locale.US, "디코딩 %.1f FPS · JPEG %.1f KB · 오류 %d", fps, kb, badFrames)
                    main.post { listener.onStats(message) }
                    statsAt = now; decoded = 0; bytes = 0
                }
            }
        } catch (e: Exception) {
            Log.e("StreamController", "Receiver failed", e)
            failure = "수신 오류: ${e.message}"
        } finally {
            running.set(false)
            if (handle != 0L) NativeReceiver.stop(handle)
            finishRecording(reportEmpty = recordRequest.getAndSet(RecordRequest.IDLE) != RecordRequest.IDLE)
            analysis?.close()
            main.post {
                worker = null
                listener.onStatus(failure ?: "수신을 중지했습니다.")
                listener.onState(false, false)
            }
        }
    }
}
