package com.wasd.mobile

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.wasd.detection.AnalysisPipeline
import com.wasd.detection.DetectionBox
import com.wasd.detection.RiskFeedback
import com.wasd.detection.YoloDetector
import com.wasd.detection.readDetectionBoxes
import com.wasd.viewer.ReceivedFrame
import com.wasd.viewer.StreamController
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class WalkingPreviewFrame(val bitmap: Bitmap, val boxes: List<DetectionBox> = emptyList())

/** Publishes raw frames until inference is ready, then each result with its own upright frame. */
internal class WalkingCamera(
    private val context: Context,
    private val onStatus: (camera: String, connected: Boolean, analysis: String, analyzing: Boolean) -> Unit,
    private val onPreview: (WalkingPreviewFrame?) -> Unit,
    private val onRisk: (RiskFeedback?) -> Unit,
    private val clearRisk: () -> Unit,
) : AutoCloseable {
    private data class Sample(val frame: ReceivedFrame, val bitmap: Bitmap, val receivedAt: Long, val stream: Long)
    private data class Evaluation(
        val generation: Int,
        val sample: Sample,
        val boxes: List<DetectionBox>,
    )
    private class Capture {
        val frames = ArrayBlockingQueue<Sample>(1)
        val latest = AtomicReference<Sample?>(null)
        val evaluated = AtomicReference<Evaluation?>(null)
        val previewPosted = AtomicBoolean()
    }

    private val main = Handler(Looper.getMainLooper())
    private val inference = Executors.newSingleThreadExecutor()
    @Volatile private var generation = 0
    @Volatile private var analyzing = false
    private var capture: Capture? = null
    private var controller: StreamController? = null
    private var listening = false
    private var closed = false
    private var stoppedStream: Long? = null
    private var fresh = false
    private var previewVisible = false
    private var annotatedStream: Long? = null
    private var annotatedAt = 0L
    private var feedbackAt: Long? = null
    private var feedbackStream: Long? = null
    private var analysis = "시작 전"
    private val retry = Runnable { openIfNeeded() }
    private val heartbeat = object : Runnable {
        override fun run() {
            if (!listening || capture == null) return
            val now = SystemClock.elapsedRealtime()
            val latest = capture?.latest?.get()
            val receiving = latest?.let { now - it.receivedAt < FRAME_TIMEOUT } == true
            if (!receiving) {
                stoppedStream = null
                if (previewVisible) clearPreview()
            }
            val staleFeedback = feedbackAt?.let {
                now - it >= FRAME_TIMEOUT || latest?.stream != feedbackStream
            } == true
            if ((fresh && !receiving) || staleFeedback) {
                feedbackAt = null
                clearRisk()
                if (analyzing) analysis = if (receiving) "준비 중" else "일시 중지"
            }
            fresh = receiving
            reportStatus(receiving)
            main.postDelayed(this, 350)
        }
    }

    fun listen() {
        listening = true
        openIfNeeded()
    }

    fun startAnalysis() {
        val input = capture ?: return
        if (liveSample(input) == null) return
        stoppedStream = null
        setAnalysis(input, enabled = true)
        reportStatus(receiving = true)
    }

    fun stopAnalysis() {
        val input = capture ?: return
        val latest = liveSample(input) ?: return
        stoppedStream = latest.stream
        setAnalysis(input, enabled = false)
        reportStatus(receiving = true)
    }

    private fun liveSample(input: Capture): Sample? =
        input.latest.get()?.takeIf { SystemClock.elapsedRealtime() - it.receivedAt < FRAME_TIMEOUT }

    private fun reportStatus(receiving: Boolean) {
        onStatus(if (receiving) "수신 중" else "수신 대기", receiving, analysis, receiving && analyzing)
    }

    private fun setAnalysis(input: Capture, enabled: Boolean) {
        if (analyzing == enabled) return
        generation++
        analyzing = enabled
        analysis = if (enabled) "준비 중" else "시작 전"
        feedbackAt = null
        clearRisk()
        input.frames.clear()
        resumeRawPreview(input)
        if (enabled) {
            // Feed the first returning frame even if the sender has yet to send another one.
            liveSample(input)?.let(input.frames::offer)
            analyze(input)
        }
    }

    private fun openIfNeeded() {
        if (closed || !listening || controller != null) return
        main.removeCallbacks(retry)
        val input = Capture()
        capture = input
        lateinit var owner: StreamController
        val listener = object : StreamController.Listener {
            override fun onStatus(message: String) = Unit
            override fun onSaved(uri: Uri) = Unit
            override fun onState(active: Boolean, recording: Boolean) {
                if (active || controller !== owner) return
                controller = null
                if (closed || !listening) return
                if (capture !== input) {
                    // The previous foreground session has released its socket.
                    openIfNeeded()
                } else {
                    invalidateCapture()
                    onStatus("수신 오류", false, analysis, false)
                    main.postDelayed(retry, 1500)
                }
            }
        }
        owner = StreamController(context, listener, onFrame = { frame, bitmap ->
            val now = SystemClock.elapsedRealtime()
            val previous = input.latest.get()
            // JPEG delivery can stop while fragments still keep the native camera session open.
            val stream = if (previous != null && previous.frame.session == frame.session &&
                now - previous.receivedAt < FRAME_TIMEOUT) previous.stream else (previous?.stream ?: 0L) + 1
            val sample = Sample(frame, bitmap, now, stream)
            input.latest.set(sample)
            schedulePreview(input)
            if (analyzing) {
                input.frames.poll()
                input.frames.offer(sample)
            }
        })
        controller = owner
        setAnalysis(input, enabled = true)
        owner.start()
        heartbeat.run()
    }

    private fun schedulePreview(input: Capture) {
        if (!input.previewPosted.compareAndSet(false, true)) return
        main.post {
            input.previewPosted.set(false)
            if (capture !== input) return@post
            val latest = input.latest.get() ?: return@post
            val now = SystemClock.elapsedRealtime()
            if (now - latest.receivedAt >= FRAME_TIMEOUT) return@post
            if (!analyzing && stoppedStream != latest.stream) {
                stoppedStream = null
                setAnalysis(input, enabled = true)
                reportStatus(receiving = true)
                return@post
            }
            val result = input.evaluated.getAndSet(null)
            if (result != null && result.generation == generation && result.sample.stream == latest.stream &&
                now - result.sample.receivedAt < FRAME_TIMEOUT) {
                annotatedStream = latest.stream
                annotatedAt = result.sample.receivedAt
                onPreview(WalkingPreviewFrame(result.sample.bitmap, result.boxes))
            } else if (annotatedStream != latest.stream || now - annotatedAt >= FRAME_TIMEOUT) {
                annotatedStream = null
                onPreview(WalkingPreviewFrame(latest.bitmap))
            }
            previewVisible = true
        }
    }

    private fun applyFeedback(stream: Long, feedback: RiskFeedback?, reset: Boolean) {
        if (reset) clearRisk()
        if (feedback == null) {
            analysis = "분석 오류"
            feedbackAt = null
        } else {
            analysis = "분석 중"
            feedbackStream = stream
            feedbackAt = SystemClock.elapsedRealtime()
        }
        onRisk(feedback)
    }

    private fun resumeRawPreview(input: Capture) {
        annotatedStream = null
        input.evaluated.set(null)
        val latest = input.latest.get()
        if (latest != null && SystemClock.elapsedRealtime() - latest.receivedAt < FRAME_TIMEOUT) {
            previewVisible = true
            onPreview(WalkingPreviewFrame(latest.bitmap))
        } else {
            clearPreview()
        }
    }

    private fun clearPreview() {
        previewVisible = false
        annotatedStream = null
        onPreview(null)
    }

    private fun analyze(input: Capture) {
        val token = generation
        inference.execute {
            var lastStream: Long? = null
            try {
                if (generation != token) return@execute
                YoloDetector(context).use { model ->
                    var pipeline = AnalysisPipeline(context)
                    var lastCaptureUs = -1L
                    while (generation == token) {
                        val sample = input.frames.poll(200, TimeUnit.MILLISECONDS) ?: continue
                        val frame = sample.frame
                        if (generation != token || input.latest.get()?.stream != sample.stream ||
                            SystemClock.elapsedRealtime() - sample.receivedAt >= FRAME_TIMEOUT) continue
                        if (lastStream == sample.stream && frame.captureUs <= lastCaptureUs) continue
                        val reset = lastStream != null && lastStream != sample.stream
                        if (reset) pipeline = AnalysisPipeline(context)
                        lastStream = sample.stream
                        lastCaptureUs = frame.captureUs
                        val bitmap = sample.bitmap
                        val result = pipeline.analyzeWithRisk(model.detect(bitmap), frame.captureUs,
                            bitmap.width, bitmap.height, frame.id)
                        val frames = result.tracking.getJSONArray("frames")
                        val detections = frames.getJSONObject(frames.length() - 1).getJSONArray("detections")
                        val boxes = readDetectionBoxes(detections, bitmap.width, bitmap.height)
                        input.evaluated.set(Evaluation(token, sample, boxes))
                        schedulePreview(input)
                        main.post {
                            val latest = input.latest.get() ?: return@post
                            if (generation != token || latest.stream != sample.stream ||
                                SystemClock.elapsedRealtime() - latest.receivedAt >= FRAME_TIMEOUT) return@post
                            applyFeedback(sample.stream, result.feedback, reset)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("WalkingCamera", "Walking analysis failed", e)
                main.post {
                    if (generation == token) {
                        val latest = liveSample(input)
                        stoppedStream = lastStream ?: latest?.stream
                        setAnalysis(input, enabled = false)
                        analysis = "분석 오류"
                        reportStatus(receiving = latest != null)
                        schedulePreview(input)
                    }
                }
            }
        }
    }

    private fun invalidateCapture() {
        generation++
        capture?.frames?.clear()
        capture?.latest?.set(null)
        capture?.evaluated?.set(null)
        capture = null
        stoppedStream = null
        analyzing = false
        clearPreview()
        fresh = false
        feedbackAt = null
        analysis = "시작 전"
        main.removeCallbacks(heartbeat)
        clearRisk()
    }

    fun stop() {
        listening = false
        main.removeCallbacks(retry)
        invalidateCapture()
        controller?.stop()
    }

    override fun close() {
        closed = true
        stop()
        inference.shutdown()
    }

    private companion object { const val FRAME_TIMEOUT = 2_000L }
}
