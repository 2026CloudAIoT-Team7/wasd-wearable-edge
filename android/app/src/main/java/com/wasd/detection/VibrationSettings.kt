package com.wasd.detection

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.wasd.detection.risk.VibrationConfig
import org.json.JSONObject
import kotlin.math.roundToInt

internal class VibrationSettings(context: Context) {
    private val prefs = context.getSharedPreferences("vibration", Context.MODE_PRIVATE)
    private val cipher = SettingCipher("wasd-vibration-login")

    fun mode() = prefs.getString("mode", null)
        ?: if (prefs.contains("host")) "external" else "phone"

    fun phoneDevice() = prefs.getString("phoneDevice", "glasses-01").orEmpty()

    fun savePhone(device: String) {
        require(device.matches(Regex("[A-Za-z0-9_-]{1,32}"))) {
            "장치 ID에는 영문, 숫자, 밑줄, 하이픈을 1~32자로 입력해 주세요."
        }
        check(prefs.edit().putString("mode", "phone").putString("phoneDevice", device).commit())
    }

    fun disable() {
        check(prefs.edit().putString("mode", "off").commit())
    }

    fun read(): VibrationConfig? {
        val host = prefs.getString("host", null) ?: return null
        val device = prefs.getString("device", "").orEmpty()
        val secrets = cipher.decrypt(prefs.getString("iv", "").orEmpty(), prefs.getString("auth", "").orEmpty())
        return VibrationConfig(host, device, secrets.getString("username"), secrets.getString("password"))
    }

    fun save(config: VibrationConfig?) {
        val editor = prefs.edit()
        if (config == null) {
            check(editor.remove("host").remove("device").remove("iv").remove("auth")
                .putString("mode", "off").commit()) { "진동 연결 설정을 지울 수 없습니다." }
            return
        }
        val encrypted = cipher.encrypt(JSONObject().put("username", config.username).put("password", config.password))
        check(editor.putString("host", config.brokerUri).putString("device", config.deviceId)
            .putString("iv", encrypted.iv).putString("auth", encrypted.encrypted)
            .putString("mode", "external").commit()) {
            "진동 연결 설정을 저장할 수 없습니다."
        }
    }
}

internal fun Activity.showPhoneBrokerSettings(current: String, onSave: (String) -> Unit) {
    val fields = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val padding = (20 * resources.displayMetrics.density).roundToInt()
        setPadding(padding, padding / 2, padding, padding / 2)
    }
    val device = fields.settingsField(R.string.vibration_device, current, "glasses-01",
        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
    val error = TextView(this).apply { setTextColor(0xFFFFB4AB.toInt()) }
    fields.addView(error)
    val dialog = AlertDialog.Builder(this).setTitle("휴대폰 MQTT 브로커")
        .setMessage("같은 Wi-Fi의 안경이 휴대폰의 TLS 8883 포트로 녹음과 진동을 주고받습니다. 양쪽에 같은 장치 ID와 C6 연결 키를 입력해 주세요.")
        .setView(fields).setNegativeButton("취소", null)
        .setPositiveButton("사용", null).create()
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
                onSave(device.text.toString().trim())
                dialog.dismiss()
            } catch (e: IllegalArgumentException) {
                error.text = e.message
            } catch (_: Exception) {
                error.text = "휴대폰 브로커 설정을 저장할 수 없습니다."
            }
        }
    }
    dialog.show()
}

internal fun Activity.showVibrationSettings(current: VibrationConfig?, onSave: (VibrationConfig?) -> Unit) {
    val pad = (20 * resources.displayMetrics.density).roundToInt()
    val fields = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad / 2, pad, pad / 2)
        isFocusableInTouchMode = true
    }
    val scroll = ScrollView(this).apply { addView(fields) }
    val host = fields.settingsField(R.string.vibration_broker, current?.brokerUri.orEmpty(),
        "mqtts://broker.example.com:8883", InputType.TYPE_TEXT_VARIATION_URI)
    val device = fields.settingsField(R.string.vibration_device, current?.deviceId ?: "glasses-01",
        "", InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
    val user = fields.settingsField(R.string.vibration_username, current?.username.orEmpty(),
        "app-glasses-01", InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
    val password = fields.settingsField(R.string.vibration_password, current?.password.orEmpty(),
        "", InputType.TYPE_TEXT_VARIATION_PASSWORD)
    password.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    val error = TextView(this).apply {
        setTextColor(0xFFFFB4AB.toInt())
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    fields.addView(error)
    fields.requestFocus()

    val builder = AlertDialog.Builder(this).setTitle(R.string.vibration_settings).setView(scroll)
        .setNegativeButton("취소", null).setPositiveButton("저장 및 연결", null)
    if (current != null) builder.setNeutralButton("연결 해제", null)
    val dialog = builder.create()
    fun save(config: () -> VibrationConfig?) {
        try {
            onSave(config())
            dialog.dismiss()
        } catch (e: IllegalArgumentException) {
            error.text = e.message
        } catch (_: Exception) {
            error.text = "진동 연결 설정을 저장할 수 없습니다."
        }
    }
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            save {
                VibrationConfig(host.text.toString(), device.text.toString().trim(),
                    user.text.toString().trim(), password.text.toString())
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { save { null } }
    }
    dialog.show()
}
