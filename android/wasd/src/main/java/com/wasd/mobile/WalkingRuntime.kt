package com.wasd.mobile

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.WindowManager
import com.wasd.detection.PhoneLocation
import com.wasd.detection.risk.PhoneBrokerState
import com.wasd.detection.risk.PhoneVibrationBroker
import com.wasd.detection.voice.NavigationController
import com.wasd.detection.voice.NavigationCue
import com.wasd.detection.voice.NavigationUi
import com.wasd.detection.voice.VoiceController

internal data class WalkingState(
    val connectionRequested: Boolean = false,
    val analyzing: Boolean = false,
    val camera: String = "수신 대기",
    val cameraConnected: Boolean = false,
    val analysis: String = "시작 전",
    val audio: String = "확인 전",
    val audioConnected: Boolean = false,
    val routeActive: Boolean = false,
    val routeRetry: Boolean = false,
    val routeMessage: String = "",
    val voiceMessage: String = "",
)

/** Only the trip and its application-scoped location source survive a configuration change. */
internal class WalkingTrip(context: Context) {
    val location = PhoneLocation(context.applicationContext) {}
    var updates: ((NavigationUi, NavigationCue?) -> Unit)? = null
    val navigation = NavigationController(location::navigationFix) { ui, cue -> updates?.invoke(ui, cue) }
}

internal class WalkingRuntime(
    private val activity: Activity,
    private val speech: WasdSpeechSettings,
    retainedTrip: WalkingTrip? = null,
    onPreview: (WalkingPreviewFrame?) -> Unit,
    private val onState: (WalkingState) -> Unit,
) : AutoCloseable {
    private val context = activity.applicationContext
    private val prefs = context.getSharedPreferences("walking", Context.MODE_PRIVATE)
    private val settings = WasdConnectionSettings(context)
    private var config: WasdConnection? = null
    private var foreground = false
    private var requestingPermission = false
    private var pendingConnectPermission = false
    private var broker: PhoneVibrationBroker? = null
    private var brokerUnavailable = false
    private var voice: VoiceController? = null
    private val trip = retainedTrip ?: WalkingTrip(context)
    private val location = trip.location
    private val navigation = trip.navigation
    private var retainingTrip = false
    private val onNavigation: (NavigationUi, NavigationCue?) -> Unit = { ui, cue ->
        publish(state.copy(routeMessage = ui.message, routeActive = ui.canStop, routeRetry = ui.canRetry))
        if (foreground && cue != null) speech.announceDestination(cue.text, cue.afterCurrent)
    }
    private val camera = WalkingCamera(context, { status, connected, analysis, analyzing ->
        publish(state.copy(camera = status, cameraConnected = connected, analysis = analysis, analyzing = analyzing))
    }, onPreview, { feedback ->
        speech.onRisk(feedback)
        broker?.submit(feedback?.level)
    }, {
        speech.clearRisk()
        broker?.submit(null)
    })

    var state = WalkingState(
        connectionRequested = prefs.getBoolean("connectionRequested", false),
    )
        private set

    private fun publish(next: WalkingState) {
        if (state == next) return
        state = next
        updateScreenFlag()
        onState(next)
    }

    private fun updateScreenFlag() {
        if (foreground && (state.cameraConnected || state.analyzing || state.routeActive)) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun rememberConnection(requested: Boolean) {
        prefs.edit().putBoolean("connectionRequested", requested).apply()
        publish(state.copy(connectionRequested = requested))
    }

    fun start() {
        foreground = true
        trip.updates = onNavigation
        updateScreenFlag()
        navigation.resume()
        if (!prefs.contains("connectionRequested") && runCatching { settings.read() != null }.getOrDefault(false)) {
            rememberConnection(true)
        }
        if (state.connectionRequested) {
            startLinks()
            if (pendingConnectPermission) {
                pendingConnectPermission = false
                requestMissingPermission(retry = false)
            }
        }
    }

    fun beginConnection() {
        if (!state.connectionRequested) rememberConnection(true)
        if (!foreground) {
            pendingConnectPermission = true
            return
        }
        startLinks()
        requestMissingPermission(retry = false)
    }

    fun checkConnection() {
        if (!state.connectionRequested) rememberConnection(true)
        if (!foreground) return
        if (brokerUnavailable) closeBroker()
        startLinks()
        requestMissingPermission(retry = true)
    }

    fun startAnalysis() {
        if (foreground && state.cameraConnected) camera.startAnalysis()
    }

    fun stopAnalysis() {
        if (foreground && state.cameraConnected) camera.stopAnalysis()
    }

    fun disconnect() {
        pendingConnectPermission = false
        rememberConnection(false)
        navigation.stop()
        stopLinks()
        publish(WalkingState())
    }

    fun reloadConnectionSettings() {
        val oldVoice = config?.voice
        closeBroker()
        if (!prefs.contains("connectionRequested")) {
            beginConnection()
            return
        }
        if (foreground && state.connectionRequested) {
            startLinks()
            if (oldVoice?.apiBaseUrl != config?.voice?.apiBaseUrl ||
                oldVoice?.navigationStomp != config?.voice?.navigationStomp) navigation.stop()
            requestMissingPermission(retry = false)
        }
    }

    private fun startLinks() {
        if (needsNetwork()) {
            publish(state.copy(camera = "권한 필요", audio = "권한 필요", cameraConnected = false,
                audioConnected = false, analyzing = false, analysis = "시작 전"))
            return
        }
        camera.listen()
        if (broker != null) return
        config = null
        config = try {
            settings.read()
        } catch (_: Exception) {
            publish(state.copy(audio = "설정 확인", audioConnected = false))
            return
        }
        val connection = config
        if (connection == null) {
            publish(state.copy(audio = "연결 키 필요", audioConnected = false))
            return
        }
        val voiceConfig = connection.voice
        val inbox = voiceConfig?.let {
            location.start { voice?.locationAvailable() }
            VoiceController(context, it, location::coordinates, {}, { message, cue ->
                publish(state.copy(voiceMessage = message))
                if (foreground && cue != null) speech.announceDestination(cue)
            }, { recording, place ->
                navigation.select(it.apiBaseUrl, recording, place, it.navigationStomp)
            }, navigation::stop).also { controller -> controller.start() }
        }
        voice = inbox
        publish(state.copy(audio = "연결 대기", audioConnected = false,
            voiceMessage = when {
                inbox == null -> "음성 목적지를 사용하려면 연결 정보에 OpenAI API 키를 입력해 주세요."
                !location.permitted() -> "목적지 검색과 경로 안내에 위치 권한이 필요해요."
                else -> ""
            }))
        broker = PhoneVibrationBroker(connection.deviceId, connection.pairingKey, {},
            { recording -> inbox?.receive(recording) ?: false }, true) { link ->
            brokerUnavailable = link == PhoneBrokerState.UNAVAILABLE
            val label = when (link) {
                PhoneBrokerState.ONLINE -> if (inbox == null) "진동 연결됨" else "연결됨"
                PhoneBrokerState.WAITING -> "연결 대기"
                PhoneBrokerState.UNAVAILABLE -> "연결 오류"
            }
            publish(state.copy(audio = label, audioConnected = link == PhoneBrokerState.ONLINE))
        }.also { it.start() }
    }

    private fun closeBroker() {
        broker?.close()
        broker = null
        brokerUnavailable = false
        voice?.close()
        voice = null
        location.stop()
        if (state.audioConnected) publish(state.copy(audioConnected = false, audio = "확인 전"))
    }

    private fun stopLinks() {
        camera.stop()
        closeBroker()
        speech.announceDestination(null)
    }

    fun stopNavigation() = navigation.stop()
    fun retryNavigation() = navigation.retry()

    private fun needsNetwork() = Build.VERSION.SDK_INT >= 37 &&
        activity.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED

    private fun requestMissingPermission(retry: Boolean) {
        if (requestingPermission) return
        if (needsNetwork()) {
            ask(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK), NETWORK, "askedNetwork", retry)
        } else if (config?.voice != null && !location.permitted()) {
            ask(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION),
                LOCATION, "askedLocation", retry)
        }
    }

    private fun ask(permissions: Array<String>, code: Int, key: String, retry: Boolean) {
        val asked = prefs.getBoolean(key, false)
        if (asked && !retry) return
        if (asked && !activity.shouldShowRequestPermissionRationale(permissions.first())) {
            activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}")))
            return
        }
        requestingPermission = true
        prefs.edit().putBoolean(key, true).apply()
        activity.requestPermissions(permissions, code)
    }

    fun onPermissionsResult(code: Int) {
        if (code != NETWORK && code != LOCATION) return
        requestingPermission = false
        if (!foreground || !state.connectionRequested) return
        if (code == NETWORK) {
            startLinks()
            if (!needsNetwork()) requestMissingPermission(retry = false)
        } else if (location.permitted()) {
            location.start { voice?.locationAvailable() }
            publish(state.copy(voiceMessage = ""))
        }
    }

    fun stop() {
        foreground = false
        navigation.pause()
        trip.updates = null
        stopLinks()
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        publish(state.copy(cameraConnected = false, audioConnected = false, camera = "수신 대기",
            analyzing = false, analysis = "시작 전", audio = "확인 전"))
    }

    fun retainTrip(): WalkingTrip {
        retainingTrip = true
        return trip
    }

    override fun close() {
        if (foreground) stop()
        if (!retainingTrip) navigation.close()
        camera.close()
    }

    private companion object {
        const val NETWORK = 310
        const val LOCATION = 311
    }
}
