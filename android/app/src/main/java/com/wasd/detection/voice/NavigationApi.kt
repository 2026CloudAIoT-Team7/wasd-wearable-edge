package com.wasd.detection.voice

import java.io.IOException
import java.net.URL
import java.time.Instant
import java.util.Locale
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import kotlin.math.roundToInt
import org.json.JSONException
import org.json.JSONObject

internal data class NavigationFix(
    val coordinates: Coordinates,
    val measuredAtMs: Long,
    val elapsedNanos: Long,
    val heading: Float?,
)

internal data class RouteSummary(val distanceMetres: Int, val estimatedSeconds: Int) {
    val estimatedMinutes: Long get() = (estimatedSeconds.toLong() + 59) / 60
}

internal data class Guidance(
    val status: String,
    val remainingMetres: Int?,
    val instruction: String?,
    val instructionMetres: Int?,
    val instructionKey: String?,
    val stepSpeech: StepSpeech?,
) {
    fun sentence(): String = listOfNotNull(
        remainingMetres?.let { "목적지까지 약 ${it}미터 남았습니다." },
        instruction?.let { if (instructionMetres == null) it else "약 ${instructionMetres}미터 앞, $it" },
    ).joinToString(" ")
}

internal class NavigationFailure(message: String) : Exception(message)

internal class NavigationApi(private val baseUrl: String) {
    fun createRoute(requestId: String, current: Coordinates, destination: DestinationCandidate): RouteSummary =
        routeSummary(post("/route", routeBody(requestId, current, destination)))

    fun updateLocation(fix: NavigationFix): Guidance = guidance(post("/location", locationBody(fix)))

    private fun post(path: String, body: JSONObject): JSONObject {
        val data = body.toString().toByteArray(Charsets.UTF_8)
        val connection = URL(baseUrl + path).openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8000
            connection.readTimeout = 12000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            connection.setFixedLengthStreamingMode(data.size)
            connection.outputStream.use { it.write(data) }
            val code = connection.responseCode
            if (code !in 200..299) throw NavigationFailure("경로 서버 응답 HTTP $code")
            val result = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val text = StringBuilder()
                val buffer = CharArray(4096)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    if (text.length + count > MAX_RESPONSE_CHARS) throw NavigationFailure("경로 서버 응답이 너무 큽니다.")
                    text.append(buffer, 0, count)
                }
                JSONObject(text.toString())
            }
            if (result.optString("status") == "ERROR") throw NavigationFailure("경로 서버에서 요청을 처리하지 못했습니다.")
            return result
        } catch (_: IOException) {
            throw NavigationFailure("경로 서버에 연결할 수 없습니다.")
        } catch (_: JSONException) {
            throw NavigationFailure("경로 서버 응답을 읽을 수 없습니다.")
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val MAX_RESPONSE_CHARS = 512_000

        internal fun routeBody(id: String, current: Coordinates, destination: DestinationCandidate) = JSONObject()
            .put("request_id", id)
            .put("current", position(current))
            .put("destination", position(destination.coordinates).put("name", destination.name))

        internal fun locationBody(fix: NavigationFix) = position(fix.coordinates)
            .put("request_id", UUID.randomUUID().toString())
            .put("timestamp", Instant.ofEpochMilli(fix.measuredAtMs).toString())
            .apply { fix.heading?.let { put("heading", it.toDouble()) } }

        private fun position(point: Coordinates) = JSONObject()
            .put("latitude", point.latitude).put("longitude", point.longitude)

        internal fun routeSummary(body: JSONObject): RouteSummary {
            val distance = nonNegative(body, "total_distance_m")
            val duration = nonNegative(body, "estimated_time_sec")
            val points = body.optJSONArray("route_points")
            if (distance == null || duration == null || points == null || points.length() == 0 ||
                !validPoint(points.optJSONObject(0)) || !validPoint(points.optJSONObject(points.length() - 1))) {
                throw NavigationFailure("경로 좌표·거리·시간을 받지 못했습니다.")
            }
            return RouteSummary(distance, duration)
        }

        private fun validPoint(json: JSONObject?): Boolean = json != null &&
            Coordinates(json.optDouble("latitude"), json.optDouble("longitude")).valid()

        internal fun guidance(body: JSONObject): Guidance {
            val status = body.optString("status")
            if (status !in setOf("NAVIGATING", "ARRIVED", "OFFROUTE")) {
                throw NavigationFailure("서버에서 경로 진행 상태를 확인할 수 없습니다.")
            }
            val step = body.optJSONObject("next_instruction")?.takeIf { status == "NAVIGATING" }
            val type = step?.optString("type").orEmpty().trim().uppercase(Locale.ROOT)
            val key = numericTurns[type.toIntOrNull()] ?: type
            val description = (step?.opt("description") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: directions[key]
            val pointIndex = step?.opt("point_index")?.takeUnless { it == JSONObject.NULL }
            val stepKey = description?.let { "$key|${pointIndex ?: it}" }
            val speech = turns[key] ?: directions[key]?.let { StepSpeech(it) }
            return Guidance(status, nonNegative(body, "remaining_distance_m"), description,
                step?.let { nonNegative(it, "distance_m") }, stepKey, speech)
        }

        private fun nonNegative(body: JSONObject, name: String): Int? = body.optDouble(name)
            .takeIf { it.isFinite() && it in 0.0..Int.MAX_VALUE.toDouble() }?.roundToInt()

        private val directions = mapOf(
            "STRAIGHT" to "직진하세요.", "TURN_LEFT" to "좌회전하세요.", "TURN_RIGHT" to "우회전하세요.",
            "U_TURN" to "돌아서 반대 방향으로 이동하세요.", "OVERPASS" to "육교가 있습니다.",
            "UNDERPASS" to "지하도가 있습니다.", "STAIRS" to "계단이 있습니다.", "RAMP" to "경사로가 있습니다.",
            "STAIRS_AND_RAMP" to "계단과 경사로가 있습니다.", "CROSSWALK" to "횡단보도가 있습니다.",
            "CROSSWALK_LEFT" to "왼쪽에 횡단보도가 있습니다.", "CROSSWALK_RIGHT" to "오른쪽에 횡단보도가 있습니다.",
            "ELEVATOR" to "엘리베이터가 있습니다.",
        )
        private val turns = mapOf(
            "TURN_LEFT" to StepSpeech("앞에서 좌회전합니다.", "지금 좌회전하세요."),
            "TURN_RIGHT" to StepSpeech("앞에서 우회전합니다.", "지금 우회전하세요."),
            "U_TURN" to StepSpeech("앞에서 방향을 돌립니다.", "지금 돌아서 반대 방향으로 이동하세요."),
        )
        private val numericTurns = mapOf(
            11 to "STRAIGHT", 12 to "TURN_LEFT", 13 to "TURN_RIGHT", 14 to "U_TURN", 16 to "TURN_LEFT",
            17 to "TURN_LEFT", 18 to "TURN_RIGHT", 19 to "TURN_RIGHT", 125 to "OVERPASS", 126 to "UNDERPASS",
            127 to "STAIRS", 128 to "RAMP", 129 to "STAIRS_AND_RAMP", 211 to "CROSSWALK",
            212 to "CROSSWALK_LEFT", 213 to "CROSSWALK_RIGHT", 214 to "CROSSWALK_LEFT", 215 to "CROSSWALK_LEFT",
            216 to "CROSSWALK_RIGHT", 217 to "CROSSWALK_RIGHT", 218 to "ELEVATOR", 233 to "STRAIGHT",
        )
    }
}
