package com.wasd.sensors

import java.net.URL
import java.time.Instant
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

internal object LocationApi {
    private const val ENDPOINT = "https://cloudaiot.ssammwu.info/location"

    data class Response(val code: Int, val body: String)

    fun send(latitude: Double, longitude: Double, heading: Float?, measuredAtMs: Long): Response {
        val data = JSONObject()
            .put("request_id", UUID.randomUUID().toString())
            .put("latitude", latitude)
            .put("longitude", longitude)
            .put("timestamp", Instant.ofEpochMilli(measuredAtMs).toString())
            .apply { if (heading != null) put("heading", heading.toDouble()) }
            .toString().toByteArray(Charsets.UTF_8)

        val connection = URL(ENDPOINT).openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setFixedLengthStreamingMode(data.size)
            connection.outputStream.use { it.write(data) }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                val buffer = CharArray(4096)
                var count = 0
                while (count < buffer.size) {
                    val read = reader.read(buffer, count, buffer.size - count)
                    if (read == -1) break
                    count += read
                }
                String(buffer, 0, count)
            }.orEmpty()
            return Response(code, body)
        } finally {
            connection.disconnect()
        }
    }
}
