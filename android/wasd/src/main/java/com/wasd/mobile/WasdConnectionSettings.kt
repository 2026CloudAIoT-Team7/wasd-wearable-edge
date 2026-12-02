package com.wasd.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.wasd.detection.SettingCipher
import com.wasd.detection.voice.NavigationStompConfig
import com.wasd.detection.voice.VoiceConfig
import org.json.JSONObject
import kotlin.math.roundToInt

private const val DEFAULT_SERVER = "https://cloudaiot.ssammwu.info"

internal class WasdConnection(
    val deviceId: String,
    val keyHex: String,
    val voice: VoiceConfig?,
) {
    init {
        require(deviceId.matches(Regex("[A-Za-z0-9_-]{1,32}"))) {
            "장치 ID는 영문, 숫자, 밑줄, 하이픈을 사용해 1~32자로 입력해 주세요."
        }
        require(keyHex.matches(Regex("[0-9a-fA-F]{64}"))) {
            "안경에 설정된 64자리 16진수 연결 키를 입력해 주세요."
        }
    }

    val pairingKey = keyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

internal class WasdConnectionSettings(context: Context) {
    private val prefs = context.getSharedPreferences("walking_connection", Context.MODE_PRIVATE)
    private val cipher = SettingCipher("wasd-walking-connection")

    fun read(): WasdConnection? {
        val data = prefs.getString("data", null) ?: return null
        val value = cipher.decrypt(checkNotNull(prefs.getString("iv", null)), data)
        val key = value.getString("key")
        val voice = value.optJSONObject("voice")?.let { settings ->
            val stomp = settings.optJSONObject("stomp")?.let {
                NavigationStompConfig(it.getString("address"), it.getString("host"),
                    it.getString("user"), it.getString("password"))
            }
            VoiceConfig(key, settings.getString("openAi"), settings.getString("api"), stomp)
        }
        return WasdConnection(value.getString("device"), key, voice)
    }

    fun save(connection: WasdConnection) {
        val value = JSONObject().put("device", connection.deviceId).put("key", connection.keyHex)
        connection.voice?.let { voice ->
            val settings = JSONObject().put("openAi", voice.openAiKey).put("api", voice.apiBaseUrl)
            voice.navigationStomp?.let {
                settings.put("stomp", JSONObject().put("address", it.address).put("host", it.virtualHost)
                    .put("user", it.username).put("password", it.password))
            }
            value.put("voice", settings)
        }
        val encrypted = cipher.encrypt(value)
        check(prefs.edit().putString("iv", encrypted.iv).putString("data", encrypted.encrypted).commit())
    }
}

internal fun Activity.editConnection(current: WasdConnection?, onSave: (WasdConnection) -> Unit) {
    val fields = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val pad = (24 * resources.displayMetrics.density).roundToInt()
        setPadding(pad, pad / 2, pad, pad / 2)
        isFocusableInTouchMode = true
    }

    fun LinearLayout.field(label: String, value: String, secret: Boolean = false): EditText {
        val input = EditText(context).apply {
            id = View.generateViewId()
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD
                else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setText(value)
        }
        addView(TextView(context).apply { text = label; labelFor = input.id })
        addView(input)
        return input
    }

    val device = fields.field("장치 ID", current?.deviceId ?: "glasses-01")
    val key = fields.field("안경 연결 키 · 64자리", current?.keyHex.orEmpty(), secret = true)
    val openAi = fields.field("음성 목적지용 OpenAI API 키 (선택)", current?.voice?.openAiKey.orEmpty(), secret = true)
    val advanced = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }
    fields.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
        text = "목적지 서버 설정"
        setOnClickListener {
            advanced.visibility = if (advanced.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
    })
    fields.addView(advanced)
    val api = advanced.field("목적지 API 기본 주소", current?.voice?.apiBaseUrl ?: DEFAULT_SERVER)
    val previous = current?.voice?.navigationStomp
    val address = advanced.field("경로 안내 STOMP 주소 (비우면 HTTPS)", previous?.address.orEmpty())
    val vhost = advanced.field("가상 호스트", previous?.virtualHost ?: "/")
    val user = advanced.field("사용자 이름", previous?.username.orEmpty())
    val password = advanced.field("비밀번호", previous?.password.orEmpty(), secret = true)
    val error = TextView(this).apply {
        setTextColor(Color.rgb(161, 34, 34))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    fields.addView(error)
    val dialog = AlertDialog.Builder(this).setTitle("장치 ID와 연결 키")
        .setView(ScrollView(this).apply { addView(fields) })
        .setNegativeButton("취소", null).setPositiveButton("저장", null).create()
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
                val pairing = key.text.toString().trim()
                val voice = openAi.text.toString().trim().takeIf(String::isNotEmpty)?.let { token ->
                    val stomp = address.text.toString().trim().takeIf(String::isNotEmpty)?.let {
                        NavigationStompConfig(it, vhost.text.toString().trim(),
                            user.text.toString().trim(), password.text.toString())
                    }
                    VoiceConfig(pairing, token, api.text.toString().trim(), stomp)
                }
                onSave(WasdConnection(device.text.toString().trim(), pairing, voice))
                dialog.dismiss()
            } catch (invalid: IllegalArgumentException) {
                error.text = invalid.message
            } catch (_: Exception) {
                error.text = "설정을 저장하지 못했어요. 휴대폰 잠금을 해제한 뒤 다시 시도해 주세요."
            }
        }
    }
    dialog.show()
}
