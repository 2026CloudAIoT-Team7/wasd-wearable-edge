package com.wasd.detection

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.TextView
import com.wasd.viewer.NativeReceiver
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import org.json.JSONObject

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger()
    private var streaming = false
    private lateinit var status: TextView
    private lateinit var analysisFps: TextView
    private lateinit var details: TextView
    private lateinit var preview: DetectionPreview
    private lateinit var sample: Button
    private lateinit var photo: Button
    private lateinit var stream: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.detection_main)
        status = findViewById(R.id.status)
        analysisFps = findViewById(R.id.analysis_fps)
        details = findViewById(R.id.details)
        preview = findViewById(R.id.preview)
        sample = findViewById(R.id.sample)
        photo = findViewById(R.id.photo)
        stream = findViewById(R.id.stream)
        sample.setOnClickListener {
            runAnalysis("Python 예제 실행 중…") { token ->
                val result = AnalysisPipeline(this).sample()
                present(token, "예제 검출값 · 3프레임", null, result)
            }
        }
        photo.setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                .addCategory(Intent.CATEGORY_OPENABLE), PHOTO)
        }
        stream.setOnClickListener {
            if (streaming) stopStream()
            else if (Build.VERSION.SDK_INT >= 37 &&
                checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK), NETWORK)
            } else startStream()
        }
    }

    override fun onStart() {
        super.onStart()
        val ips = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
                .mapNotNull { it.hostAddress }.distinct()
        } catch (_: SocketException) { emptyList() }
        findViewById<TextView>(R.id.address).text = "휴대폰 IPv4  " +
            ips.joinToString(" / ").ifEmpty { "연결 대기" } + "   ·   UDP 5000"
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == NETWORK && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) startStream()
        else if (code == NETWORK) status.text = "UDP 수신을 위해 로컬 네트워크 권한을 허용해 주세요."
    }

    @Deprecated("Platform photo picker callback")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        val uri = data?.data ?: return
        if (code == PHOTO && result == RESULT_OK) analyzePhoto(uri)
    }

    private fun analyzePhoto(uri: Uri) = runAnalysis("사진 분석 중…") { token ->
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, info, _ ->
            val size = info.size
            val ratio = minOf(1.0, 640.0 / maxOf(size.width, size.height))
            decoder.setTargetSize((size.width * ratio).roundToInt().coerceAtLeast(1),
                (size.height * ratio).roundToInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        YoloDetector(this).use { model ->
            val result = AnalysisPipeline(this).analyze(model.detect(bitmap), 0, bitmap.width, bitmap.height, 0)
            present(token, "사진 · 1프레임", bitmap, result)
        }
    }

    private fun startStream() {
        streaming = true
        analysisFps.setText(R.string.analysis_fps_pending)
        runAnalysis("UDP 5000 · 카메라 영상 대기 중") { token ->
            val handle = NativeReceiver.start(5000)
            try {
                YoloDetector(this).use { model ->
                    var pipeline = AnalysisPipeline(this)
                    var lastSession: Long? = null
                    var sampleStartedAt = SystemClock.elapsedRealtime()
                    var analyzedFrames = 0
                    while (generation.get() == token) {
                        val frame = NativeReceiver.nextFrame(handle)
                        val now = SystemClock.elapsedRealtime()
                        val intervalMs = now - sampleStartedAt
                        if (intervalMs >= 1_000) {
                            val fps = analyzedFrames * 1_000.0 / intervalMs
                            update(token) { analysisFps.text = getString(R.string.analysis_fps, fps) }
                            sampleStartedAt = now
                            analyzedFrames = 0
                        }
                        if (frame == null) continue
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size, bounds)
                        if (bounds.outWidth != 640 || bounds.outHeight != 480) continue
                        val bitmap = BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size) ?: continue
                        if (lastSession != null && lastSession != frame.session) pipeline = AnalysisPipeline(this)
                        lastSession = frame.session
                        val start = SystemClock.elapsedRealtime()
                        val result = pipeline.analyze(model.detect(bitmap), frame.captureUs,
                            bitmap.width, bitmap.height, frame.id)
                        analyzedFrames++
                        present(token, "UDP · 프레임 ${frame.id} · 분석 ${SystemClock.elapsedRealtime() - start} ms",
                            bitmap, result)
                    }
                }
            } finally { NativeReceiver.stop(handle) }
        }
    }

    private fun runAnalysis(message: String, task: (Int) -> Unit) {
        val token = generation.incrementAndGet()
        controls(busy = true)
        details.text = ""
        preview.show(null, 640, 480, org.json.JSONArray())
        status.text = message
        worker.execute {
            if (generation.get() != token) return@execute
            try {
                task(token)
            } catch (e: Exception) {
                Log.e("WasdDetection", "Analysis failed", e)
                update(token) { status.text = "분석 오류 · ${e.message ?: e.javaClass.simpleName}" }
            } finally {
                update(token) { streaming = false; controls(busy = false) }
            }
        }
    }

    private fun present(token: Int, source: String, bitmap: Bitmap?, result: JSONObject) {
        val frames = result.getJSONArray("frames")
        val boxes = frames.getJSONObject(frames.length() - 1).getJSONArray("detections")
        val tracks = result.getJSONArray("tracks")
        val summary = (0 until tracks.length()).joinToString("\n\n") { i ->
            val t = tracks.getJSONObject(i)
            fun measure(key: String, unit: String) = if (t.isNull(key)) "—" else "${t.get(key)} $unit"
            val confidence = t.optDouble("confidence")
            val confidencePercent = if (confidence.isFinite()) "${(confidence * 100).roundToInt()}%" else "—"
            val path = if (t.isNull("path")) "—" else t.getString("path")
            val reliable = if (t.optBoolean("reliable")) "" else " · 추정 불확실"
            "#${t.getInt("track_id")} ${t.getString("class_name")} · 경로 $path$reliable\n" +
                "거리 ${measure("distance_m", "m")} · TTC ${measure("ttc_s", "s")} · 방위 ${measure("bearing_deg", "°")}\n" +
                "접근 속도 ${measure("closing_speed_mps", "m/s")} · 검출 신뢰도 $confidencePercent"
        }
        update(token) {
            preview.show(bitmap, result.getInt("image_width"), result.getInt("image_height"), boxes)
            status.text = "$source\n검출 ${boxes.length()}개 · 추적 ${tracks.length()}개"
            details.text = summary
        }
    }

    private fun update(token: Int, block: () -> Unit) = runOnUiThread {
        if (!isDestroyed && generation.get() == token) block()
    }

    private fun controls(busy: Boolean) {
        sample.isEnabled = !busy
        photo.isEnabled = !busy
        stream.isEnabled = !busy || streaming
        stream.text = if (streaming) "수신 중지" else "UDP 수신"
        analysisFps.visibility = if (streaming) View.VISIBLE else View.GONE
        preview.keepScreenOn = streaming
    }

    private fun stopStream() {
        generation.incrementAndGet()
        streaming = false
        controls(busy = false)
        status.text = "UDP 수신을 중지했습니다."
    }

    override fun onStop() {
        if (streaming) stopStream()
        super.onStop()
    }

    override fun onDestroy() {
        generation.incrementAndGet()
        worker.shutdown()
        super.onDestroy()
    }

    private companion object {
        const val PHOTO = 10
        const val NETWORK = 11
    }
}
