package com.wasd.mobile

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import com.wasd.detection.glasses.GlassesSetupActivity

class WasdActivity : Activity() {
    private val pages = mutableListOf(WasdPage.HOME)
    private val settings by lazy { WasdConnectionSettings(applicationContext) }
    private var deviceId = "glasses-01"
    private lateinit var screens: WasdScreens
    private lateinit var speech: WasdSpeechSettings
    private lateinit var runtime: WalkingRuntime

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.getStringArrayList("pages")?.mapNotNull { name ->
            WasdPage.entries.find { it.name == name }
        }?.takeIf { it.firstOrNull() == WasdPage.HOME }?.let {
            pages.clear()
            pages.addAll(it)
        }
        deviceId = runCatching { settings.read()?.deviceId }.getOrNull() ?: deviceId
        screens = WasdScreens(this, ::handle)
        speech = WasdSpeechSettings(this, ::render, ::message)
        runtime = WalkingRuntime(this, speech, lastNonConfigurationInstance as? WalkingTrip,
            onPreview = screens::showPreview) { render() }
        installContent()
        render()
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::back)
        }
    }

    @Suppress("DEPRECATION")
    private fun installContent() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(0xfff5f8fd.toInt())
            addView(screens.view)
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                insets
            }
        } else {
            window.decorView.systemUiVisibility = window.decorView.systemUiVisibility or
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        setContentView(root)
    }

    private fun render() {
        val state = runtime.state
        screens.show(pages.last(), WasdUiState(
            deviceId = deviceId,
            connected = state.cameraConnected || state.audioConnected,
            cameraConnected = state.cameraConnected,
            audioConnected = state.audioConnected,
            connectionRequested = state.connectionRequested,
            cameraStatus = state.camera,
            voiceStatus = state.audio,
            analysisStatus = state.analysis,
            analyzing = state.analyzing,
            samsungTts = speech.samsungSelected,
            voiceLabel = speech.preferredVoice.takeIf { speech.samsungSelected } ?: "한국어",
            guidanceActive = state.routeActive,
            routeMessage = state.routeMessage,
            routeRetry = state.routeRetry,
            voiceMessage = state.voiceMessage,
        ))
    }

    private fun go(page: WasdPage) {
        if (page == WasdPage.HOME) pages.clear()
        if (pages.lastOrNull() != page) pages.add(page)
        render()
    }

    private fun back() {
        if (pages.size == 1) finish() else {
            pages.removeAt(pages.lastIndex)
            render()
        }
    }

    // API 33+ uses the OnBackInvokedDispatcher registered in onCreate.
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Android 12L 이하의 뒤로 가기")
    override fun onBackPressed() = back()

    override fun onRetainNonConfigurationInstance(): Any = runtime.retainTrip()

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putStringArrayList("pages", ArrayList(pages.map { it.name }))
        super.onSaveInstanceState(outState)
    }

    private fun handle(action: WasdAction) {
        when (action) {
            WasdAction.BACK -> back()
            WasdAction.HOME -> go(WasdPage.HOME)
            WasdAction.SETTINGS -> go(WasdPage.SETTINGS)
            WasdAction.DEVICE -> {
                go(WasdPage.DEVICE)
                runtime.beginConnection()
            }
            WasdAction.WIFI -> go(WasdPage.WIFI)
            WasdAction.CHECK -> {
                go(WasdPage.CHECK)
                runtime.checkConnection()
            }
            WasdAction.REFRESH -> runtime.checkConnection()
            WasdAction.GLASSES -> go(WasdPage.GLASSES)
            WasdAction.SPEECH -> go(WasdPage.SPEECH)
            WasdAction.WARNING -> go(WasdPage.WARNING)
            WasdAction.DESTINATION -> go(WasdPage.DESTINATION)
            WasdAction.START_ANALYSIS -> runtime.startAnalysis()
            WasdAction.STOP_ANALYSIS -> runtime.stopAnalysis()
            WasdAction.DISCONNECT -> runtime.disconnect()
            WasdAction.EDIT_DEVICE -> editDevice()
            WasdAction.CONNECTION_OPTIONS -> connectionOptions()
            WasdAction.WIFI_SETTINGS -> openSystemNetwork(Settings.ACTION_WIFI_SETTINGS)
            WasdAction.HOTSPOT_SETTINGS -> openSystemNetwork("android.settings.TETHER_SETTINGS")
            WasdAction.DEFAULT_TTS -> speech.selectEngine(false)
            WasdAction.SAMSUNG_TTS -> speech.selectEngine(true)
            WasdAction.CHOOSE_VOICE -> chooseVoice()
            WasdAction.SAMPLE_SPEECH -> speech.sample(withVibration = false)
            WasdAction.SAMPLE_WARNING -> speech.sample(withVibration = true)
            WasdAction.END_GUIDANCE -> runtime.stopNavigation()
            WasdAction.RETRY_GUIDANCE -> runtime.retryNavigation()
        }
    }

    private fun connectionOptions() {
        AlertDialog.Builder(this).setTitle("연결 정보")
            .setItems(arrayOf("장치 ID와 연결 키", "안경에 Wi-Fi 등록 (Bluetooth)")) { _, which ->
                if (which == 0) editDevice()
                else startActivityForResult(Intent(this, GlassesSetupActivity::class.java)
                    .putExtra(GlassesSetupActivity.EXTRA_RETURN_ON_CONNECTION, true), SETUP)
            }.show()
    }

    private fun editDevice() {
        val current = try {
            settings.read()
        } catch (_: Exception) {
            message("저장된 설정을 읽지 못했어요. 연결 정보를 다시 입력해 주세요.")
            null
        }
        editConnection(current) { connection ->
            settings.save(connection)
            deviceId = connection.deviceId
            runtime.reloadConnectionSettings()
            render()
        }
    }

    private fun openSystemNetwork(action: String) {
        for (target in listOf(action, Settings.ACTION_WIRELESS_SETTINGS, Settings.ACTION_SETTINGS)) {
            try {
                startActivity(Intent(target))
                return
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
        }
        message("휴대폰 설정에서 네트워크를 확인해 주세요.")
    }

    private fun chooseVoice() {
        val voices = speech.voices
        if (voices.isEmpty()) {
            message("삼성 TTS에서 설치된 한국어 음성을 확인해 주세요.")
            return
        }
        val names = listOf("기본 한국어 음성") + voices
        AlertDialog.Builder(this).setTitle("한국어 음성")
            .setSingleChoiceItems(names.toTypedArray(), voices.indexOf(speech.preferredVoice) + 1) { dialog, index ->
                speech.selectVoice(voices.getOrNull(index - 1))
                dialog.dismiss()
            }.setNegativeButton("취소", null).show()
    }

    private fun message(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    @Deprecated("안경 Wi-Fi 등록 결과")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == SETUP && resultCode == RESULT_OK) {
            go(WasdPage.DEVICE)
            runtime.beginConnection()
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        runtime.onPermissionsResult(code)
    }

    override fun onStart() {
        super.onStart()
        speech.start()
        runtime.start()
    }

    override fun onStop() {
        runtime.stop()
        speech.stop()
        super.onStop()
    }

    override fun onDestroy() {
        runtime.close()
        speech.close()
        super.onDestroy()
    }

    private companion object { const val SETUP = 410 }
}
