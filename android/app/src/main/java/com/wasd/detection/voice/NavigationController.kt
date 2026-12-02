package com.wasd.detection.voice

import android.location.Location
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.Executors

internal data class NavigationUi(val message: String, val canStop: Boolean = false, val canRetry: Boolean = false)

/** Schedules one network operation at a time. Call lifecycle and control methods on the main thread. */
internal class NavigationController(
    private val location: () -> NavigationFix?,
    private val onUpdate: (NavigationUi, NavigationCue?) -> Unit,
) : AutoCloseable {
    private class Trip(val api: NavigationApi, val destination: DestinationCandidate, var requestId: String,
                       val stompConfig: NavigationStompConfig?) {
        var origin: Coordinates? = null
        var summary: RouteSummary? = null
        var lastFixNanos: Long? = null
        var lastRouteAttempt: Long? = null
        var failed = false
        var rerouting = false
        val announcements = ManeuverAnnouncements()
        var stomp: NavigationStompClient? = null

        fun closeStomp() {
            stomp?.close()
            stomp = null
            if (stompConfig != null) lastFixNanos = null
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val tick = Runnable(::poll)
    @Volatile private var trip: Trip? = null
    private var ui = NavigationUi("")
    @Volatile private var visible = false
    private var inFlight = false
    private var closed = false

    fun select(baseUrl: String, recordingId: String, destination: DestinationCandidate,
               stompConfig: NavigationStompConfig?) {
        trip?.closeStomp()
        trip = Trip(NavigationApi(baseUrl), destination, "route-$recordingId", stompConfig)
        publish(NavigationUi("${destination.name}까지 경로를 준비하고 있습니다.", canStop = true))
        schedule(0)
    }

    fun resume() {
        visible = true
        onUpdate(ui, null)
        schedule(0)
    }

    fun pause() {
        visible = false
        main.removeCallbacks(tick)
        trip?.closeStomp()
    }

    fun retry() {
        val active = trip?.takeIf { it.failed } ?: return
        active.failed = false
        active.lastRouteAttempt = null
        publish(NavigationUi("${active.destination.name}까지 경로를 다시 요청합니다.", canStop = true))
        schedule(0)
    }

    fun stop() = finish("경로 안내를 종료했습니다.")

    private fun arrive() = finish("목적지 도착했습니다. 경로 안내를 종료합니다.")

    private fun finish(text: String) {
        val active = trip ?: return
        active.closeStomp()
        trip = null
        main.removeCallbacks(tick)
        publish(NavigationUi(text), NavigationCue(text))
    }

    override fun close() {
        closed = true
        pause()
        trip = null
    }

    private fun schedule(delayMs: Long = UPDATE_INTERVAL_MS) {
        main.removeCallbacks(tick)
        if (visible && trip?.failed == false && !inFlight) main.postDelayed(tick, delayMs)
    }

    private fun poll() {
        val active = trip ?: return
        if (!visible || inFlight || active.failed) return
        val fix = location()
        if (fix == null) {
            publish(NavigationUi("${active.destination.name}까지 안내하려면 현재 GPS 위치가 필요합니다.", canStop = true))
            schedule()
            return
        }
        if (isNearDestination(fix.coordinates, active.destination.coordinates)) {
            arrive()
            return
        }
        if (active.summary == null) {
            val left = active.lastRouteAttempt?.let { REROUTE_INTERVAL_MS - (SystemClock.elapsedRealtime() - it) }
            if (active.rerouting && left != null && left > 0) {
                schedule(left)
                return
            }
            createRoute(active, fix)
        } else if (active.lastFixNanos != fix.elapsedNanos) {
            advance(active, fix)
        } else {
            schedule()
        }
    }

    private fun isNearDestination(current: Coordinates, destination: Coordinates): Boolean {
        val distance = FloatArray(1)
        Location.distanceBetween(current.latitude, current.longitude,
            destination.latitude, destination.longitude, distance)
        return distance[0] <= ARRIVAL_RADIUS_METRES
    }

    private fun createRoute(active: Trip, fix: NavigationFix) {
        val origin = active.origin ?: fix.coordinates.also { active.origin = it }
        active.lastRouteAttempt = SystemClock.elapsedRealtime()
        publish(NavigationUi("${active.destination.name}까지 보행 경로를 요청하고 있습니다.", canStop = true))
        request(active, { active.api.createRoute(active.requestId, origin, active.destination) }) { result ->
            result.fold(onSuccess = { summary ->
                active.summary = summary
                active.lastFixNanos = null
                publish(NavigationUi("${summaryLine(active, summary)}\n다음 안내를 기다리고 있습니다.", canStop = true))
                schedule(0)
            }, onFailure = { failure ->
                active.failed = true
                val text = failure.message ?: "경로를 만들지 못했습니다."
                publish(NavigationUi("${active.destination.name} · $text", canStop = true, canRetry = true),
                    NavigationCue("경로를 만들지 못했습니다. 앱에서 경로 재시도를 눌러 주세요."))
            })
        }
    }

    private fun advance(active: Trip, fix: NavigationFix) {
        val stomp = active.stomp ?: active.stompConfig?.let { NavigationStompClient(it).also { client -> active.stomp = client } }
        active.lastFixNanos = fix.elapsedNanos
        request(active, { stomp?.updateLocation(fix) ?: active.api.updateLocation(fix) }) { result ->
            if (!visible) {
                active.lastFixNanos = null
            } else if (stomp == null || active.stomp === stomp) {
                result.fold(onSuccess = { guide(active, it) }, onFailure = { failure ->
                    if (stomp != null) active.lastFixNanos = null
                    val text = failure.message ?: "경로 진행 상태를 받지 못했습니다."
                    publish(NavigationUi("${active.destination.name} · $text", canStop = true))
                })
            }
            schedule()
        }
    }

    private fun guide(active: Trip, guidance: Guidance) {
        when (guidance.status) {
            "ARRIVED" -> arrive()
            "OFFROUTE" -> {
                val newOffroute = !active.rerouting
                if (newOffroute) active.announcements.reset()
                active.rerouting = true
                if (active.stompConfig != null) {
                    val text = "경로를 이탈하여 재탐색합니다."
                    publish(NavigationUi(text, canStop = true), if (newOffroute) NavigationCue(text) else null)
                    return
                }
                active.summary = null
                active.origin = null
                active.requestId = "route-${UUID.randomUUID()}"
                val text = "경로를 이탈했습니다. 현재 위치에서 다시 찾습니다."
                publish(NavigationUi(text, canStop = true), if (newOffroute) NavigationCue(text) else null)
            }
            "NAVIGATING" -> {
                active.rerouting = false
                val summary = checkNotNull(active.summary)
                val sentence = guidance.sentence()
                val status = if (sentence.isEmpty()) summaryLine(active, summary) else "${summaryLine(active, summary)}\n$sentence"
                publish(NavigationUi(status, canStop = true),
                    active.announcements.cue(guidance, summary, active.destination.name))
            }
        }
    }

    private fun summaryLine(active: Trip, summary: RouteSummary) =
        "${active.destination.name}까지 ${summary.distanceMetres}m · 약 ${summary.estimatedMinutes}분"

    private fun <T> request(active: Trip, send: () -> T, complete: (Result<T>) -> Unit) {
        inFlight = true
        io.execute {
            val result = if (visible && trip === active) runCatching(send) else null
            main.post {
                inFlight = false
                if (closed) return@post
                if (result != null && trip === active) complete(result) else schedule(0)
            }
        }
    }

    private fun publish(next: NavigationUi, speech: NavigationCue? = null) {
        if (ui == next && speech == null) return
        ui = next
        if (visible) onUpdate(next, speech)
    }

    private companion object {
        const val ARRIVAL_RADIUS_METRES = 20f
        const val UPDATE_INTERVAL_MS = 3000L
        const val REROUTE_INTERVAL_MS = 12_000L
        val io = Executors.newSingleThreadExecutor()
    }
}
