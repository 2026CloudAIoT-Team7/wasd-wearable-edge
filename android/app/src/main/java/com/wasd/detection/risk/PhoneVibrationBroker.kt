package com.wasd.detection.risk

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.wasd.detection.voice.MqttAudio
import com.wasd.detection.voice.Recording
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal interface VibrationOutput : AutoCloseable {
    fun start()
    fun submit(level: Int?)
}

internal enum class PhoneBrokerState { WAITING, ONLINE, UNAVAILABLE }

internal class PhoneVibrationBroker(
    private val deviceId: String,
    pairingKey: ByteArray,
    private val onStatus: (String) -> Unit,
    private val saveRecording: (Recording) -> Boolean,
    private val vibrationEnabled: Boolean,
    private val onLinkChanged: (PhoneBrokerState) -> Unit = {},
) : VibrationOutput {
    private data class Sample(val level: Int, val time: Long)

    private val main = Handler(Looper.getMainLooper())
    private val listener = Executors.newSingleThreadExecutor()
    private val deliveryThread = Executors.newSingleThreadScheduledExecutor()
    private val clients = ThreadPoolExecutor(0, 3, 15, TimeUnit.SECONDS, SynchronousQueue())
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val delivery = VibrationDelivery()
    private val tls = PhoneBrokerTls(deviceId, pairingKey)
    @Volatile private var closed = false
    @Volatile private var server: ServerSocket? = null
    @Volatile private var sample: Sample? = null
    private var session: PhoneMqttSession? = null
    private var online = false
    private var lastStatus = ""

    override fun start() {
        deliveryThread.scheduleWithFixedDelay(::publishLatest, 0, 100, TimeUnit.MILLISECONDS)
        listener.execute {
            try {
                ServerSocket().use {
                    server = it
                    if (closed) return@execute
                    it.reuseAddress = true
                    it.bind(InetSocketAddress("0.0.0.0", PORT), 4)
                    onDeliveryThread {
                        reportLink(PhoneBrokerState.WAITING)
                        show("휴대폰 MQTT 브로커 대기 · TLS-PSK $PORT")
                    }
                    while (!closed) accept(it.accept())
                }
            } catch (e: Exception) {
                if (!closed) {
                    Log.w("PhoneVibrationBroker", "Could not start the phone's MQTT listener", e)
                    onDeliveryThread {
                        reportLink(PhoneBrokerState.UNAVAILABLE)
                        show("휴대폰 MQTT 브로커를 열 수 없습니다.")
                    }
                }
            }
        }
    }

    override fun submit(level: Int?) {
        if (vibrationEnabled) sample = level?.let { Sample(it, SystemClock.elapsedRealtime()) }
    }

    private fun accept(socket: Socket) {
        if (closed) {
            closeQuietly(socket)
            return
        }
        sockets.add(socket)
        try {
            clients.execute {
                try {
                    socket.use { handleClient(it) }
                } finally {
                    sockets.remove(socket)
                }
            }
        } catch (_: RejectedExecutionException) {
            sockets.remove(socket)
            closeQuietly(socket)
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 5000
            val channel = tls.accept(socket)
            val peer = PhoneMqttSession(socket, channel.inputStream, channel.outputStream, deviceId,
                { connected ->
                    onDeliveryThread {
                        closeQuietly(session)
                        session = connected
                        online = false
                        reportLink(PhoneBrokerState.WAITING)
                        delivery.reset()
                        show("C6 접속 · 진동 준비 대기")
                    }
                },
                { publisher, topic, payload ->
                    onDeliveryThread { if (session === publisher) receive(publisher, topic, payload) }
                })
            try {
                peer.run()
            } finally {
                onDeliveryThread {
                    if (session === peer) disconnect()
                }
            }
        } catch (e: IOException) {
            if (!closed) Log.d("PhoneVibrationBroker", "MQTT session closed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun receive(peer: PhoneMqttSession, topic: String, payload: ByteArray) {
        if (topic == peer.recording) {
            try {
                MqttAudio.receipt(payload, saveRecording)?.let(peer::audioReceipt)
            } catch (_: IOException) {
                closeQuietly(peer)
                disconnect()
            }
            return
        }
        val data = try {
            JSONObject(payload.toString(Charsets.UTF_8))
        } catch (_: JSONException) {
            return
        }
        if (topic == peer.status && data.optInt("v") == 2) {
            val next = data.opt("online") as? Boolean ?: return
            if (online != next) delivery.reset()
            online = next
            reportLink(if (online) PhoneBrokerState.ONLINE else PhoneBrokerState.WAITING)
            show(if (online) "C6 온라인 · 휴대폰 MQTT 연결됨" else "C6 오프라인")
            return
        }

        if (topic != peer.events || !online) return
        val result = data.optString("status")
        if (result != "applied" && result != "rejected") return
        val command = delivery.acknowledge(data.optString("request_id")) ?: return
        show(if (result == "applied") "C6 진동 적용 확인 · ${levelName(command.level)}"
            else "C6가 진동 명령을 거절했습니다")
    }

    private fun publishLatest() {
        if (closed || !online || !vibrationEnabled) return
        val peer = session ?: return
        val now = SystemClock.elapsedRealtime()
        val fresh = sample?.takeIf { now - it.time <= 2000 }
        if (fresh == null) {
            delivery.reset()
            show("C6 온라인 · 카메라 판정 대기")
            return
        }
        val command = delivery.next(fresh.level, now) ?: return
        val data = JSONObject().put("request_id", command.id).put("level", command.level)
        try {
            peer.command(data.toString().toByteArray(Charsets.UTF_8))
            show("C6 진동 응답 대기 · ${levelName(command.level)}")
        } catch (_: IOException) {
            closeQuietly(peer)
            disconnect()
        }
    }

    private fun disconnect() {
        session = null
        online = false
        reportLink(PhoneBrokerState.WAITING)
        delivery.reset()
        show("C6 오프라인 · 휴대폰 MQTT 브로커 대기")
    }

    private fun reportLink(state: PhoneBrokerState) {
        main.post { if (!closed) onLinkChanged(state) }
    }

    private fun show(status: String) {
        if (lastStatus == status) return
        lastStatus = status
        main.post { if (!closed) onStatus(status) }
    }

    private fun onDeliveryThread(run: () -> Unit) {
        try {
            deliveryThread.execute { if (!closed) run() }
        } catch (_: RejectedExecutionException) {
            // Connection callbacks can arrive as the Activity closes the broker.
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        closeQuietly(server)
        listener.execute {
            sockets.forEach(::closeQuietly)
        }
        listener.shutdown()
        clients.shutdown()
        deliveryThread.shutdown()
    }

    private fun closeQuietly(resource: AutoCloseable?) {
        try {
            resource?.close()
        } catch (_: IOException) {
        }
    }

    private fun levelName(level: Int) = when (level) {
        2 -> "강"
        1 -> "약"
        else -> "정지"
    }

    companion object { const val PORT = 8883 }
}
