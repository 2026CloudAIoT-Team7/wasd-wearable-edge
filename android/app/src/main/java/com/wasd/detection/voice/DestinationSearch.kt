package com.wasd.detection.voice

import java.io.IOException
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

data class Coordinates(val latitude: Double, val longitude: Double) {
    internal fun valid() = latitude in -90.0..90.0 && longitude in -180.0..180.0
}

internal class VoiceConfig(
    val pairingKey: String,
    val openAiKey: String,
    apiBaseUrl: String,
    val navigationStomp: NavigationStompConfig? = null,
) {
    val apiBaseUrl: String
    val audioKey: ByteArray

    init {
        require(pairingKey.matches(Regex("[0-9a-fA-F]{64}"))) { "연결 키는 64자리 16진수여야 합니다." }
        require(openAiKey.matches(Regex("[!-~]{1,512}"))) { "OpenAI API 키를 확인해 주세요." }
        audioKey = pairingKey.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val uri = try { URI(apiBaseUrl.trim()) } catch (_: java.net.URISyntaxException) { null }
        require(uri != null && uri.scheme == "https" && !uri.host.isNullOrBlank() &&
            uri.port in -1..65535 && uri.port != 0 && uri.userInfo == null && uri.query == null && uri.fragment == null) {
            "목적지 검색 서버의 HTTPS 주소를 입력해 주세요."
        }
        this.apiBaseUrl = uri.toASCIIString().trimEnd('/')
    }
}

internal class SearchFailure(message: String, val transient: Boolean) : Exception(message)

internal data class DestinationCandidate(val placeId: String, val name: String, val address: String, val coordinates: Coordinates) {
    fun label() = if (address.isEmpty()) name else "$name · $address"

    fun toJson(): JSONObject = JSONObject().put("place_id", placeId).put("name", name).put("address", address)
        .put("latitude", coordinates.latitude).put("longitude", coordinates.longitude)
}

internal class DestinationSearch(private val baseUrl: String) {
    internal fun requestUrl(text: String, position: Coordinates): URL {
        val encoded = URLEncoder.encode(text, "UTF-8")
        return URL("$baseUrl/destination/search?search_query=$encoded&top_k=$TOP_K" +
            "&current_latitude=${position.latitude}&current_longitude=${position.longitude}")
    }

    fun find(text: String, position: Coordinates): List<DestinationCandidate> {
        val connection = requestUrl(text, position).openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 8000
            connection.readTimeout = 12000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            val status = connection.responseCode
            if (status != 200) {
                throw SearchFailure("검색 서버가 HTTP $status 응답을 보냈습니다.",
                    status == 408 || status == 429 || status in 500..599)
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val result = StringBuilder()
                val buffer = CharArray(4096)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    if (result.length + count > 131072) throw SearchFailure("검색 응답 크기가 너무 큽니다.", false)
                    result.append(buffer, 0, count)
                }
                result.toString()
            }
            return candidates(body)
        } catch (_: IOException) {
            throw SearchFailure("검색 서버에 연결할 수 없습니다.", true)
        } finally {
            connection.disconnect()
        }
    }

    internal fun candidates(body: String): List<DestinationCandidate> {
        try {
            return readCandidates(JSONObject(body).getJSONArray("search_results"))
        } catch (_: JSONException) {
            throw SearchFailure("검색 응답의 형식이 올바르지 않습니다.", false)
        }
    }

    companion object {
        private const val TOP_K = 3

        fun readCandidates(rows: JSONArray): List<DestinationCandidate> = (0 until minOf(rows.length(), TOP_K)).map { index ->
            val row = rows.getJSONObject(index)
            val name = (row.opt("name") as? String)?.trim()
            val address = (row.opt("address") as? String)?.trim()
            val placeId = row.opt("place_id") as? String
            val coordinates = Coordinates(row.getDouble("latitude"), row.getDouble("longitude"))
            if (name.isNullOrEmpty() || placeId.isNullOrBlank() || address == null || !coordinates.valid()) {
                throw SearchFailure("검색 후보 형식이 올바르지 않습니다.", false)
            }
            DestinationCandidate(placeId, name, address, coordinates)
        }
    }
}
