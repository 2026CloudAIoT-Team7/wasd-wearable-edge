package com.wasd.detection

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.text.InputType
import android.util.Base64
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.wasd.detection.voice.NavigationStompConfig
import com.wasd.detection.voice.VoiceConfig
import java.security.KeyStore
import java.security.SecureRandom
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.roundToInt

internal class SettingCipher(private val alias: String) {
    data class Value(val iv: String, val encrypted: String)

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return generator.generateKey()
    }

    fun decrypt(iv: String, encrypted: String): JSONObject {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        val bytes = cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP))
        return JSONObject(bytes.toString(Charsets.UTF_8))
    }

    fun encrypt(value: JSONObject): Value {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(value.toString().toByteArray(Charsets.UTF_8))
        return Value(Base64.encodeToString(cipher.iv, Base64.NO_WRAP), Base64.encodeToString(encrypted, Base64.NO_WRAP))
    }
}

internal class CloudSettings(context: Context) {
    private val prefs = context.getSharedPreferences("phone_audio", Context.MODE_PRIVATE)
    private val cipher = SettingCipher("wasd-cloud-login")

    fun read(): VoiceConfig? {
        val uri = prefs.getString("api", null) ?: return null
        val secrets = cipher.decrypt(prefs.getString("iv", "").orEmpty(), prefs.getString("password", "").orEmpty())
        val stomp = secrets.optJSONObject("navigationStomp")?.let {
            NavigationStompConfig(it.getString("address"), it.getString("virtualHost"),
                it.getString("username"), it.getString("password"))
        }
        return VoiceConfig(secrets.getString("pairingKey"), secrets.getString("openAiKey"), uri, stomp)
    }

    fun save(config: VoiceConfig) {
        val secrets = JSONObject().put("pairingKey", config.pairingKey).put("openAiKey", config.openAiKey)
        config.navigationStomp?.let {
            secrets.put("navigationStomp", JSONObject().put("address", it.address).put("virtualHost", it.virtualHost)
                .put("username", it.username).put("password", it.password))
        }
        val encrypted = cipher.encrypt(secrets)
        check(prefs.edit().putString("api", config.apiBaseUrl)
            .putString("iv", encrypted.iv).putString("password", encrypted.encrypted).commit()) {
            "연결 설정을 저장할 수 없습니다."
        }
    }
}

internal fun LinearLayout.settingsField(label: Int, value: String, hintText: String, variation: Int): EditText {
    val field = EditText(context).apply {
        id = View.generateViewId()
        inputType = InputType.TYPE_CLASS_TEXT or variation
        isSingleLine = true
        setText(value)
        hint = hintText
    }
    addView(TextView(context).apply { setText(label); labelFor = field.id })
    addView(field)
    return field
}

internal fun Activity.showCloudSettings(current: VoiceConfig?, onSave: (VoiceConfig) -> Unit) {
    val pad = (20 * resources.displayMetrics.density).roundToInt()
    val fields = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad / 2, pad, pad / 2)
    }
    val scroll = ScrollView(this).apply { addView(fields) }
    val freshKey = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    val pairing = fields.settingsField(R.string.pairing_label, current?.pairingKey ?: freshKey, "", InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
    pairing.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    val openAi = fields.settingsField(R.string.openai_key_label, current?.openAiKey.orEmpty(), "", InputType.TYPE_TEXT_VARIATION_PASSWORD)
    openAi.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    val api = fields.settingsField(R.string.api_label, current?.apiBaseUrl ?: "https://cloudaiot.ssammwu.info", "", InputType.TYPE_TEXT_VARIATION_URI)
    val stomp = current?.navigationStomp
    val broker = fields.settingsField(R.string.navigation_stomp_address, stomp?.address.orEmpty(),
        "stomps://broker.example.com:61614", InputType.TYPE_TEXT_VARIATION_URI)
    val vhost = fields.settingsField(R.string.navigation_stomp_vhost, stomp?.virtualHost ?: "/", "/",
        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
    val brokerUser = fields.settingsField(R.string.navigation_stomp_username, stomp?.username.orEmpty(), "",
        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
    val brokerPassword = fields.settingsField(R.string.navigation_stomp_password, stomp?.password.orEmpty(), "",
        InputType.TYPE_TEXT_VARIATION_PASSWORD)
    brokerPassword.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    val error = TextView(this).apply { setTextColor(0xFFFFB4AB.toInt()); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    fields.addView(error)
    fields.isFocusableInTouchMode = true
    fields.requestFocus()
    val dialog = AlertDialog.Builder(this).setTitle(R.string.settings).setView(scroll)
        .setNegativeButton("취소", null).setPositiveButton("저장 및 연결", null).create()
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
                val address = broker.text.toString().trim()
                val navBroker = address.takeIf(String::isNotEmpty)?.let {
                    NavigationStompConfig(it, vhost.text.toString().trim(), brokerUser.text.toString().trim(),
                        brokerPassword.text.toString())
                }
                val config = VoiceConfig(pairing.text.toString().trim(), openAi.text.toString().trim(),
                    api.text.toString().trim(), navBroker)
                onSave(config)
                dialog.dismiss()
            } catch (e: IllegalArgumentException) {
                error.text = e.message
            } catch (_: Exception) {
                error.text = "설정을 저장할 수 없습니다. 기기의 잠금을 해제하고 다시 시도해 주세요."
            }
        }
    }
    dialog.show()
}
