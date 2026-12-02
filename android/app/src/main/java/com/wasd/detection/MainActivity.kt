package com.wasd.detection

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.wasd.detection.glasses.GlassesSetupActivity
import com.wasd.detection.risk.AndroidWarningSpeech
import com.wasd.detection.risk.MqttVibration
import com.wasd.detection.risk.PhoneVibrationBroker
import com.wasd.detection.risk.PhoneWarningVibration
import com.wasd.detection.risk.RiskSpeechPolicy
import com.wasd.detection.risk.VibrationConfig
import com.wasd.detection.risk.VibrationOutput
import com.wasd.detection.voice.NavigationController
import com.wasd.detection.voice.VoiceConfig
import com.wasd.detection.voice.VoiceController
import com.wasd.viewer.ReceivedFrame
import com.wasd.viewer.StreamController
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger()
    private var streaming = false
    private var camera: StreamController? = null
    private var videoPlaying = false
    private var startStreamAfterPermission = false
    private lateinit var status: TextView
    private lateinit var analysisFps: TextView
    private lateinit var details: TextView
    private lateinit var preview: DetectionPreview
    private lateinit var sample: Button
    private lateinit var photo: Button
    private lateinit var video: Button
    private lateinit var stream: Button
    private lateinit var record: Button
    private lateinit var recordingStatus: TextView
    private lateinit var riskResult: TextView
    private lateinit var warningSpeech: AndroidWarningSpeech
    private var samsungTts = false
    private var samsungVoice: String? = null
    private lateinit var warningVibration: PhoneWarningVibration
    private val speechPolicy = RiskSpeechPolicy()
    private var currentFeedback: RiskFeedback? = null
    private var foreground = false
    private lateinit var vibrationStatus: TextView
    private lateinit var voiceConnection: TextView
    private lateinit var voiceResult: TextView
    private lateinit var locationButton: Button
    private lateinit var retryButton: Button
    private lateinit var voiceSettings: CloudSettings
    private lateinit var vibrationSettings: VibrationSettings
    private lateinit var location: PhoneLocation
    private lateinit var navigation: NavigationController
    private var voiceConfig: VoiceConfig? = null
    private var vibrationConfig: VibrationConfig? = null
    private var voice: VoiceController? = null
    private var vibration: VibrationOutput? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.detection_main)
        status = findViewById(R.id.status)
        analysisFps = findViewById(R.id.analysis_fps)
        details = findViewById(R.id.details)
        preview = findViewById(R.id.preview)
        sample = findViewById(R.id.sample)
        photo = findViewById(R.id.photo)
        video = findViewById(R.id.video)
        stream = findViewById(R.id.stream)
        record = findViewById(R.id.record)
        recordingStatus = findViewById(R.id.recording_status)
        riskResult = findViewById(R.id.risk_result)
        warningVibration = PhoneWarningVibration(this)
        val speechStatus = findViewById<TextView>(R.id.risk_speech_status)
        val speechVoice = findViewById<TextView>(R.id.speech_voice)
        val prefs = getPreferences(MODE_PRIVATE)
        samsungTts = prefs.getBoolean("useSamsungTts", false)
        samsungVoice = prefs.getString("samsungVoice", null)
        warningSpeech = AndroidWarningSpeech(applicationContext, { error ->
            if (error != null && speechVoice.text == getString(R.string.tts_connecting)) {
                speechVoice.setText(R.string.tts_unavailable)
            }
            speechStatus.text = error
            speechStatus.visibility = if (error == null) View.GONE else View.VISIBLE
            riskResult.accessibilityLiveRegion =
                if (error == null) View.ACCESSIBILITY_LIVE_REGION_NONE else View.ACCESSIBILITY_LIVE_REGION_POLITE
            if (error == null) speakCurrentWarning()
        }, { engine, voice ->
            if (engine == null && voice == null) {
                speechVoice.setText(R.string.tts_connecting)
            } else {
                val format = if (samsungTts) R.string.tts_requested_voice_info else R.string.tts_voice_info
                speechVoice.text = getString(format, engine ?: getString(R.string.tts_unknown),
                    voice ?: getString(R.string.tts_unknown))
            }
        })
        findViewById<Button>(R.id.tts_settings).setOnClickListener { openSpeechSettings() }
        vibrationStatus = findViewById(R.id.vibration_status)
        voiceConnection = findViewById(R.id.voice_connection)
        voiceResult = findViewById(R.id.voice_result)
        retryButton = findViewById(R.id.retry)
        locationButton = findViewById(R.id.location_access)
        voiceSettings = CloudSettings(this)
        vibrationSettings = VibrationSettings(this)
        voiceConfig = try { voiceSettings.read() } catch (_: Exception) { null }
        vibrationConfig = try { vibrationSettings.read() } catch (_: Exception) { null }
        location = PhoneLocation(this) { findViewById<TextView>(R.id.location_status).text = it }
        val routeStatus = findViewById<TextView>(R.id.route_status)
        val routeStop = findViewById<Button>(R.id.route_stop)
        val routeRetry = findViewById<Button>(R.id.route_retry)
        navigation = NavigationController(location::navigationFix) { state, announcement ->
            routeStatus.text = state.message
            routeStatus.visibility = if (state.message.isBlank()) View.GONE else View.VISIBLE
            routeStop.visibility = if (state.canStop) View.VISIBLE else View.GONE
            routeRetry.visibility = if (state.canRetry) View.VISIBLE else View.GONE
            if (state.canStop) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (foreground && announcement != null) {
                warningSpeech.announceDestination(announcement.text, announcement.afterCurrent)
            }
        }
        routeStop.setOnClickListener { navigation.stop() }
        routeRetry.setOnClickListener { navigation.retry() }
        savedInstanceState?.getString("voice_result")?.let { voiceResult.text = it }
        sample.setOnClickListener {
            runAnalysis("Python 예제 실행 중…") { token ->
                val result = AnalysisPipeline(this).sampleWithRisk()
                present(token, "예제 검출값 · 3프레임", null, result)
            }
        }
        photo.setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                .addCategory(Intent.CATEGORY_OPENABLE), PHOTO)
        }
        video.setOnClickListener {
            if (videoPlaying) stopVideo()
            else startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*")
                .addCategory(Intent.CATEGORY_OPENABLE), VIDEO)
        }
        stream.setOnClickListener {
            if (streaming) stopStream()
            else if (needsLocalNetwork()) requestLocalNetwork(startCamera = true)
            else startStream()
        }
        record.setOnClickListener {
            val controller = camera ?: return@setOnClickListener
            controller.setRecording(!controller.recordingRequested)
            updateRecordButton()
        }
        val glassesLinkStatus = findViewById<TextView>(R.id.glasses_link_status)
        savedInstanceState?.getCharSequence("glasses_link_status")?.let { glassesLinkStatus.text = it }
        findViewById<Button>(R.id.glasses_link).setOnClickListener {
            startActivityForResult(Intent(this, GlassesSetupActivity::class.java), GLASSES_SETUP)
        }
        findViewById<Button>(R.id.settings).setOnClickListener {
            showCloudSettings(voiceConfig) { next ->
                voiceSettings.save(next)
                if (voiceConfig?.apiBaseUrl != next.apiBaseUrl ||
                    voiceConfig?.navigationStomp != next.navigationStomp) navigation.stop()
                voiceConfig = next
                voiceResult.setText(R.string.voice_hint)
                connectVoice()
                connectVibration()
                if (needsLocalNetwork()) requestLocalNetwork(startCamera = false)
                else if (!location.permitted() && !askedLocation()) requestLocation()
            }
        }
        findViewById<Button>(R.id.vibration_settings).setOnClickListener {
            openVibrationSettings()
        }
        retryButton.setOnClickListener { voice?.retry() }
        locationButton.setOnClickListener { requestLocation() }
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        warningSpeech.connect(samsungTts, samsungVoice.takeIf { samsungTts })
        val ips = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
                .mapNotNull { it.hostAddress }.distinct()
        } catch (_: SocketException) { emptyList() }
        findViewById<TextView>(R.id.address).text = "휴대폰 IPv4  " +
            ips.joinToString(" / ").ifEmpty { "연결 대기" } + "  ·  영상 UDP 5000 / 녹음·진동 MQTT 8883"
        refreshLocation()
        connectVoice()
        navigation.resume()
        connectVibration()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == NETWORK) {
            val openCamera = startStreamAfterPermission
            startStreamAfterPermission = false
            connectVoice()
            connectVibration()
            if (needsLocalNetwork()) {
                if (openCamera) status.text = "카메라 수신을 위해 로컬 네트워크 권한을 허용해 주세요."
                return
            }
            if (openCamera && !streaming && stream.isEnabled) startStream()
            if (voiceConfig != null && !location.permitted() && !askedLocation()) requestLocation()
        }
        if (code == LOCATION) refreshLocation()
    }

    private fun needsLocalNetwork() = Build.VERSION.SDK_INT >= 37 &&
        checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED

    private fun requestLocalNetwork(startCamera: Boolean) {
        val prefs = getPreferences(MODE_PRIVATE)
        if (prefs.getBoolean("askedNetwork", false) &&
            !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_LOCAL_NETWORK)) {
            openAppSettings()
            return
        }
        prefs.edit().putBoolean("askedNetwork", true).apply()
        startStreamAfterPermission = startCamera
        requestPermissions(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK), NETWORK)
    }

    private fun connectVoice() {
        voice?.close()
        voice = null
        warningSpeech.announceDestination(null)
        val config = voiceConfig
        if (config == null) {
            voiceConnection.text = "연결 설정에서 C6 연결 키와 OpenAI API 키를 등록해 주세요."
        } else {
            voiceConnection.text = "녹음 수신 대기 · MQTT"
            voice = VoiceController(applicationContext, config, location::coordinates,
                { voiceConnection.text = it }, { message, announcement ->
                    voiceResult.text = message
                    if (foreground) warningSpeech.announceDestination(announcement)
                }, { recordingId, destination ->
                    navigation.select(config.apiBaseUrl, recordingId, destination, config.navigationStomp)
                }, onStopNavigation = navigation::stop)
                .also { it.start() }
        }
        retryButton.isEnabled = voice != null
    }

    private fun openSpeechSettings() {
        AlertDialog.Builder(this).setTitle(R.string.tts_settings)
            .setItems(arrayOf("휴대폰 기본 TTS", "삼성 TTS", "삼성 한국어 음성 선택")) { _, option ->
                when (option) {
                    0 -> {
                        samsungTts = false
                        saveSpeechSettings()
                    }
                    1 -> {
                        samsungTts = true
                        saveSpeechSettings()
                    }
                    2 -> chooseSamsungVoice()
                }
            }.show()
    }

    private fun chooseSamsungVoice() {
        val voices = if (samsungTts) warningSpeech.koreanVoices() else emptyList()
        if (voices.isEmpty()) {
            val message = if (samsungTts) "삼성 TTS 설정에서 한국어 음성 데이터를 확인해 주세요."
                else "TTS 설정에서 삼성 TTS를 먼저 선택해 주세요."
            AlertDialog.Builder(this).setMessage(message).setPositiveButton(android.R.string.ok, null).show()
            return
        }
        val choices = listOf("삼성 기본 한국어 음성") + voices.map { it.name }
        AlertDialog.Builder(this).setTitle("삼성 한국어 음성 선택")
            .setSingleChoiceItems(choices.toTypedArray(), voices.indexOfFirst { it.name == samsungVoice } + 1) { dialog, option ->
                samsungVoice = voices.getOrNull(option - 1)?.name
                dialog.dismiss()
                saveSpeechSettings()
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun saveSpeechSettings() {
        getPreferences(MODE_PRIVATE).edit().putBoolean("useSamsungTts", samsungTts)
            .putString("samsungVoice", samsungVoice).apply()
        warningSpeech.disconnect()
        warningSpeech.connect(samsungTts, samsungVoice.takeIf { samsungTts })
    }

    private fun connectVibration() {
        vibration?.close()
        vibration = null
        val setStatus = { message: String -> vibrationStatus.text = message }
        val mode = vibrationSettings.mode()
        val saveRecording = voice?.let { it::receive }
        vibration = when (mode) {
            "phone", "off" -> {
                if (mode == "off" && saveRecording == null) {
                    setStatus("진동 연결이 꺼져 있습니다.")
                    return
                }
                val key = voiceConfig?.audioKey
                if (key == null) {
                    setStatus("휴대폰 MQTT에는 음성 목적지 연결 설정의 C6 연결 키가 필요합니다.")
                    return
                }
                if (needsLocalNetwork()) {
                    setStatus("휴대폰 MQTT를 사용하려면 로컬 네트워크 권한을 허용해 주세요.")
                    return
                }
                PhoneVibrationBroker(vibrationSettings.phoneDevice(), key, setStatus,
                    { recording -> saveRecording?.invoke(recording) ?: false }, mode == "phone")
            }
            "external" -> vibrationConfig?.let { MqttVibration(it, setStatus, saveRecording) }
            else -> null
        }
        setStatus(if (vibration == null) "진동을 사용하려면 MQTT를 설정해 주세요." else "진동 MQTT 시작 중")
        vibration?.start()
    }

    private fun openVibrationSettings() {
        val modes = arrayOf("휴대폰 브로커", "외부 브로커", "진동 연결 해제")
        AlertDialog.Builder(this).setTitle(R.string.vibration_settings).setItems(modes) { _, item ->
            when (item) {
                0 -> showPhoneBrokerSettings(vibrationSettings.phoneDevice()) { device ->
                    vibrationSettings.savePhone(device)
                    connectVibration()
                    if (needsLocalNetwork()) requestLocalNetwork(startCamera = false)
                }
                1 -> showVibrationSettings(vibrationConfig) { next ->
                    vibrationSettings.save(next)
                    vibrationConfig = next
                    connectVibration()
                }
                2 -> try {
                    vibrationSettings.disable()
                    connectVibration()
                } catch (_: Exception) {
                    Toast.makeText(this, "진동 연결 설정을 저장할 수 없습니다.", Toast.LENGTH_LONG).show()
                }
            }
        }.show()
    }

    private fun refreshLocation() {
        location.start { voice?.locationAvailable() }
        locationButton.visibility = if (location.permitted()) View.GONE else View.VISIBLE
    }

    private fun askedLocation() = getPreferences(MODE_PRIVATE).getBoolean("askedLocation", false)

    private fun requestLocation() {
        if (askedLocation() && !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            openAppSettings()
            return
        }
        getPreferences(MODE_PRIVATE).edit().putBoolean("askedLocation", true).apply()
        requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), LOCATION)
    }

    private fun openAppSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    @Deprecated("Platform document picker callback")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (result != RESULT_OK) return
        if (code == GLASSES_SETUP) {
            val name = data?.getStringExtra(GlassesSetupActivity.EXTRA_NAME) ?: return
            findViewById<TextView>(R.id.glasses_link_status).text = getString(R.string.glasses_configured, name)
            return
        }
        val uri = data?.data ?: return
        if (code == PHOTO) analyzePhoto(uri)
        if (code == VIDEO) analyzeVideo(uri)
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
            val result = AnalysisPipeline(this).analyzeWithRisk(model.detect(bitmap), 0, bitmap.width, bitmap.height, 0)
            present(token, "사진 · 1프레임", bitmap, result)
        }
    }

    private fun analyzeVideo(uri: Uri) {
        videoPlaying = true
        runAnalysis(getString(R.string.video_opening)) { token ->
            var analyzedFrames = 0L
            YoloDetector(this).use { model ->
                val pipeline = AnalysisPipeline(this)
                readRecordedVideo(this, uri, { generation.get() == token }) { bitmap, positionUs, frameId ->
                    val result = pipeline.analyzeWithRisk(model.detect(bitmap), positionUs,
                        bitmap.width, bitmap.height, frameId)
                    analyzedFrames++
                    val source = getString(R.string.video_progress, positionUs / 1_000_000.0, analyzedFrames)
                    present(token, source, bitmap, result, sendVibration = true)
                }
            }
            update(token) {
                vibration?.submit(0)
                currentFeedback = null
                status.text = getString(R.string.video_complete, analyzedFrames)
            }
        }
    }

    private fun startStream() {
        val frames = ArrayBlockingQueue<Pair<ReceivedFrame, Bitmap>>(1)
        val controller = StreamController(applicationContext, object : StreamController.Listener {
            override fun onState(active: Boolean, recording: Boolean) {
                if (isDestroyed) return
                if (active) {
                    updateRecordButton()
                    return
                }
                camera = null
                if (streaming) {
                    generation.incrementAndGet()
                    streaming = false
                    clearRisk()
                }
                controls(busy = false)
            }

            override fun onStatus(message: String) {
                if (!isDestroyed && streaming) status.text = message
            }

            override fun onRecordingStatus(message: String) {
                if (!isDestroyed) showRecordingStatus(message)
            }

            override fun onSaved(uri: Uri) {
                if (!isDestroyed) showRecordingStatus(getString(R.string.record_saved))
            }
        }, onFrame = { frame, bitmap ->
            // Retain only the latest frame for inference, independently of the recorder.
            frames.poll()
            frames.offer(frame to bitmap)
        })
        camera = controller
        streaming = true
        showRecordingStatus(null)
        analysisFps.setText(R.string.analysis_fps_pending)
        runAnalysis("UDP 5000 · 카메라 영상 대기 중") { token ->
            YoloDetector(this).use { model ->
                var pipeline = AnalysisPipeline(this)
                var lastSession: Long? = null
                var sampleStartedAt = SystemClock.elapsedRealtime()
                var lastFrameAt = sampleStartedAt
                var analyzedFrames = 0
                while (generation.get() == token) {
                    val next = frames.poll(50, TimeUnit.MILLISECONDS)
                    val now = SystemClock.elapsedRealtime()
                    val intervalMs = now - sampleStartedAt
                    if (intervalMs >= 1_000) {
                        val fps = analyzedFrames * 1_000.0 / intervalMs
                        val stale = now - lastFrameAt >= 2000
                        update(token) {
                            analysisFps.text = getString(R.string.analysis_fps, fps)
                            if (stale) clearRisk()
                        }
                        sampleStartedAt = now
                        analyzedFrames = 0
                    }
                    val (frame, bitmap) = next ?: continue
                    if (lastSession != null && lastSession != frame.session) {
                        pipeline = AnalysisPipeline(this)
                        update(token) { resetWarningFeedback() }
                    }
                    lastSession = frame.session
                    val start = SystemClock.elapsedRealtime()
                    val result = pipeline.analyzeWithRisk(model.detect(bitmap), frame.captureUs,
                        bitmap.width, bitmap.height, frame.id)
                    lastFrameAt = now
                    analyzedFrames++
                    present(token, "UDP · 프레임 ${frame.id} · 분석 ${SystemClock.elapsedRealtime() - start} ms",
                        bitmap, result, sendVibration = true)
                }
            }
        }
        controller.start()
    }

    private fun runAnalysis(message: String, task: (Int) -> Unit) {
        val token = generation.incrementAndGet()
        controls(busy = true)
        details.text = ""
        clearRisk()
        preview.show(null, 640, 480, org.json.JSONArray())
        status.text = message
        worker.execute {
            if (generation.get() != token) return@execute
            try {
                task(token)
            } catch (e: Exception) {
                Log.e("WasdDetection", "Analysis failed", e)
                update(token) {
                    status.text = "분석 오류 · ${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}"
                    vibration?.submit(if (videoPlaying) 0 else null)
                    resetWarningFeedback()
                    riskResult.setText(R.string.risk_unavailable)
                }
            } finally {
                update(token) {
                    if (streaming) camera?.stop()
                    streaming = false
                    videoPlaying = false
                    controls(busy = camera != null)
                }
            }
        }
    }

    private fun present(token: Int, source: String, bitmap: Bitmap?, analysis: FrameAnalysis, sendVibration: Boolean = false) {
        val result = analysis.tracking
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
            val feedback = analysis.feedback
            val message = if (feedback == null)
                listOfNotNull(getString(R.string.risk_unavailable), analysis.riskError).joinToString("\n")
            else listOfNotNull(feedback.name, feedback.sentence).joinToString("\n")
            if (riskResult.text != message) riskResult.text = message
            if (foreground) {
                currentFeedback = feedback
                warningVibration.update(feedback?.level)
                speakCurrentWarning()
            }
            if (sendVibration) vibration?.submit(feedback?.level)
        }
    }

    private fun speakCurrentWarning() {
        if (!foreground) return
        val feedback = currentFeedback ?: return
        speechPolicy.update(feedback, SystemClock.elapsedRealtime(), warningSpeech.isSpeaking, warningSpeech::speak)
    }

    private fun resetWarningFeedback() {
        currentFeedback = null
        speechPolicy.reset()
        warningSpeech.stopWarning()
        warningVibration.reset()
    }

    private fun clearRisk(vibrationLevel: Int? = null) {
        vibration?.submit(vibrationLevel)
        resetWarningFeedback()
        riskResult.setText(R.string.risk_waiting)
    }

    private fun update(token: Int, block: () -> Unit) = runOnUiThread {
        if (!isDestroyed && generation.get() == token) block()
    }

    private fun controls(busy: Boolean) {
        sample.isEnabled = !busy
        photo.isEnabled = !busy
        video.isEnabled = !busy || videoPlaying
        video.setText(if (videoPlaying) R.string.video_stop else R.string.video_test)
        stream.isEnabled = !busy || streaming
        stream.text = if (streaming) "수신 중지" else "UDP 수신"
        updateRecordButton()
        analysisFps.visibility = if (streaming) View.VISIBLE else View.GONE
        preview.keepScreenOn = streaming || videoPlaying
    }

    private fun updateRecordButton() {
        val controller = camera
        record.visibility = if (streaming) View.VISIBLE else View.GONE
        record.isEnabled = streaming && controller != null && !controller.savingRecording
        record.setText(if (controller?.recordingRequested == true) R.string.record_stop else R.string.record_start)
    }

    private fun showRecordingStatus(message: CharSequence?) {
        recordingStatus.text = message
        recordingStatus.visibility = if (message == null) View.GONE else View.VISIBLE
    }

    private fun stopStream() {
        generation.incrementAndGet()
        streaming = false
        camera?.let { controller ->
            if (controller.recordingRequested || controller.savingRecording) {
                showRecordingStatus(getString(R.string.record_saving))
            }
            controller.stop()
        }
        clearRisk()
        controls(busy = camera != null)
        status.text = "UDP 수신을 중지했습니다."
    }

    private fun stopVideo() {
        generation.incrementAndGet()
        videoPlaying = false
        clearRisk(vibrationLevel = 0)
        controls(busy = false)
        status.setText(R.string.video_stopped)
    }

    override fun onStop() {
        foreground = false
        navigation.pause()
        warningSpeech.disconnect()
        when {
            streaming -> stopStream()
            videoPlaying -> stopVideo()
            else -> resetWarningFeedback()
        }
        location.stop()
        voice?.close()
        voice = null
        vibration?.close()
        vibration = null
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("voice_result", voiceResult.text.toString())
        outState.putCharSequence("glasses_link_status", findViewById<TextView>(R.id.glasses_link_status).text)
    }

    override fun onDestroy() {
        generation.incrementAndGet()
        warningSpeech.close()
        navigation.close()
        worker.shutdown()
        super.onDestroy()
    }

    private companion object {
        const val PHOTO = 10
        const val NETWORK = 11
        const val LOCATION = 12
        const val VIDEO = 14
        const val GLASSES_SETUP = 15
    }
}
