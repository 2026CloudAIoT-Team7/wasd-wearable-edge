package com.wasd.detection.risk

import java.net.URI
import java.net.URISyntaxException

internal class VibrationConfig(
    broker: String,
    val deviceId: String,
    val username: String,
    val password: String,
) {
    val brokerUri: String

    init {
        require(Regex("[A-Za-z0-9_-]{1,32}").matches(deviceId)) {
            "C6 장치 ID에는 영문, 숫자, 밑줄, 하이픈을 1~32자로 입력해 주세요."
        }
        require(username.isNotBlank() && password.isNotBlank()) {
            "MQTT 계정과 비밀번호를 입력해 주세요."
        }
        val uri = try {
            URI(broker.trim())
        } catch (_: URISyntaxException) {
            null
        }
        require(uri != null && uri.scheme in setOf("mqtts", "ssl") && !uri.host.isNullOrBlank() &&
            uri.port in -1..65535 && uri.port != 0 && uri.userInfo == null && uri.query == null &&
            uri.fragment == null && uri.path in setOf("", "/")) {
            "MQTT 브로커 주소를 mqtts://호스트:8883 형식으로 입력해 주세요."
        }
        brokerUri = URI("ssl", null, uri.host, if (uri.port == -1) 8883 else uri.port, null, null, null).toASCIIString()
    }
}
