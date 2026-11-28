package com.wasd.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** JNI and recording have one owner. Native socket reading runs independently of decoding. */
class StreamController(context: Context, private val listener: Listener, private val analyzer: FrameAnalyzer? = null) {
    interface Listener {
        fun onState(active: Boolean, recording: Boolean)
        fun onStatus(message: String)
        fun onPreview(bitmap: Bitmap)
        fun onStats(message: String)
        fun onSaved(uri: Uri)
    }
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val recordRequested = AtomicBoolean(false)
    private val preview = AtomicReference<Bitmap?>(null)
    private val previewQueued = AtomicBoolean(false)
    private var worker: Thread? = null

    // Controls are called on the main thread; stop lets the worker finalize the MP4.
    fun start() {
        if (worker != null) return
        running.set(true)
        recordRequested.set(false)
        listener.onState(true, false)
        listener.onStatus("UDP 5000 포트를 여는 중입니다.")
        worker = Thread(::receive, "camera-frames").apply { start() }
    }
    fun setRecording(enabled: Boolean) {
        if (running.get()) {
            recordRequested.set(enabled)
            listener.onStatus(if (enabled) "다음 프레임부터 녹화합니다." else "녹화를 저장하고 있습니다.")
        }
    }
    fun stop() { recordRequested.set(false); running.set(false) }
    private fun state(active: Boolean, recording: Boolean) = main.post { listener.onState(active, recording) }
    private fun status(message: String) = main.post { listener.onStatus(message) }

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
        fun finishRecording() {
            if (!recorder.isRecording) return
            try {
                val uri = recorder.stop()
                if (uri != null) main.post { listener.onSaved(uri) }
                else status("저장할 영상 프레임이 없습니다.")
            } catch (e: Exception) {
                Log.e("StreamController", "Recording finalization failed", e)
                failure = "녹화 저장 실패: ${e.message}"
                status(checkNotNull(failure))
            }
            state(true, false)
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
                if (!recordRequested.get()) finishRecording()
                val frame = NativeReceiver.nextFrame(handle)
                val now = SystemClock.elapsedRealtime()
                if (frame != null && running.get()) {
                    if (session != null && session != frame.session) {
                        recordRequested.set(false)
                        finishRecording()
                        state(true, false)
                        status("카메라가 다시 연결되었습니다. 녹화는 새로 시작해 주세요.")
                    }
                    session = frame.session
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size, bounds)
                    val bitmap = if (bounds.outWidth == 640 && bounds.outHeight == 480) {
                        BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size,
                            BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })
                    } else null
                    if (bitmap != null) {
                        lastFrameAt = now
                        decoded++
                        bytes += frame.jpeg.size
                        if (!announcedVideo) { status("VGA 640 × 480 영상 수신 중"); announcedVideo = true }
                        analysis?.offer(frame)
                        if (recordRequested.get()) {
                            try {
                                if (!recorder.isRecording) {
                                    recorder.start(bitmap.width, bitmap.height)
                                    state(true, true)
                                    status("녹화 중 · MP4로 저장합니다.")
                                }
                                recorder.writeFrame(bitmap, frame.captureUs)
                            } catch (e: Exception) {
                                Log.e("StreamController", "Recording failed", e)
                                recordRequested.set(false)
                                finishRecording()
                                state(true, false)
                                status("녹화 오류: ${e.message}")
                            }
                        }
                        publishPreview(bitmap)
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
            recordRequested.set(false)
            finishRecording()
            if (handle != 0L) NativeReceiver.stop(handle)
            analysis?.close()
            main.post {
                worker = null
                listener.onState(false, false)
                listener.onStatus(failure ?: "수신을 중지했습니다.")
            }
        }
    }
}
