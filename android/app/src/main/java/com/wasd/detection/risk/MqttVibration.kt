package com.wasd.detection.risk

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.wasd.detection.voice.MqttAudio
import com.wasd.detection.voice.Recording
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttException
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocketFactory

/**
 * Sends vibration commands independently of camera and STT work. Only fresh decisions can be sent.
 * A timed-out request keeps its ID, so C6 can acknowledge it without restarting the motor.
 */
internal class MqttVibration(
    private val config: VibrationConfig,
    private val onStatus: (String) -> Unit,
    private val saveRecording: ((Recording) -> Boolean)?,
) : VibrationOutput {
    private data class Sample(val level: Int, val time: Long)

    private val root = "wasd/v2/${config.deviceId}"
    private val commandTopic = "$root/commands/vibration"
    private val replyTopic = "$root/events/vibration"
    private val statusTopic = "$root/status"
    private val recordingTopic = "$root/audio/recording"
    private val recordingAckTopic = "$root/audio/ack"
    private val delivery = VibrationDelivery()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var sample: Sample? = null
    @Volatile private var closed = false
    private var mqtt: MqttAsyncClient? = null
    private var c6Online = false
    private var reconnectAt = 0L
    private var lastStatus = ""

    override fun start() {
        worker.scheduleWithFixedDelay(::tick, 0, 100, TimeUnit.MILLISECONDS)
    }

    override fun submit(level: Int?) {
        sample = level?.let { Sample(it, SystemClock.elapsedRealtime()) }
    }

    override fun close() {
        closed = true
        worker.execute(::disconnect)
        worker.shutdown()
    }

    private fun show(status: String) {
        if (lastStatus == status) return
        lastStatus = status
        main.post { if (!closed) onStatus(status) }
    }

    private fun tick() {
        if (closed) return
        val now = SystemClock.elapsedRealtime()
        val client = mqtt
        if (client == null || !client.isConnected) {
            if (now >= reconnectAt) connect()
            return
        }
        if (!c6Online) return

        val fresh = sample?.takeIf { now - it.time <= FRAME_TIMEOUT_MS }
        if (fresh == null) {
            delivery.reset()
            show("C6 온라인 · 카메라 판정 대기")
            return
        }
        val command = delivery.next(fresh.level, now) ?: return
        try {
            val data = JSONObject().put("request_id", command.id).put("level", command.level)
            client.publish(commandTopic, data.toString().toByteArray(Charsets.UTF_8), 1, false)
            show("C6 진동 응답 대기 · ${levelName(command.level)}")
        } catch (_: MqttException) {
            disconnect()
            show("진동 MQTT 재연결 대기")
        }
    }

    private fun connect() {
        disconnect()
        reconnectAt = SystemClock.elapsedRealtime() + 5000
        show("진동 MQTT 연결 중")
        try {
            val id = UUID.randomUUID().toString().replace("-", "").take(16)
            val client = MqttAsyncClient(config.brokerUri, "phone-$id", MemoryPersistence())
            mqtt = client
            client.setCallback(object : MqttCallback {
                override fun connectionLost(cause: Throwable?) {
                    onWorker {
                        if (mqtt === client) {
                            disconnect()
                            show("진동 MQTT 재연결 대기")
                        }
                    }
                }
                override fun messageArrived(topic: String, message: MqttMessage) {
                    onWorker {
                        if (mqtt !== client) return@onWorker
                        if (topic == recordingTopic) receiveRecording(client, message)
                        else receive(topic, message)
                    }
                }
                override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
            })
            val options = MqttConnectOptions().apply {
                mqttVersion = MqttConnectOptions.MQTT_VERSION_3_1_1
                isCleanSession = true
                connectionTimeout = 5
                keepAliveInterval = 20
                socketFactory = SSLSocketFactory.getDefault()
                setHttpsHostnameVerificationEnabled(true)
                userName = config.username
                password = config.password.toCharArray()
            }
            client.connect(options).waitForCompletion(6000)
            val subscription = client.subscribe(arrayOf(replyTopic, statusTopic), intArrayOf(1, 1))
            subscription.waitForCompletion(3000)
            if (!subscription.grantedQos.contentEquals(intArrayOf(1, 1))) {
                disconnect()
                show("진동 MQTT 구독 권한을 확인해 주세요")
                return
            }
            if (saveRecording != null) {
                try {
                    client.subscribe(recordingTopic, 1).waitForCompletion(3000)
                } catch (_: MqttException) {
                    // Some external brokers grant access to vibration topics only.
                }
            }
            show("진동 MQTT 연결됨 · C6 상태 대기")
        } catch (_: MqttException) {
            disconnect()
            show("진동 MQTT 연결 실패 · 주소와 계정을 확인해 주세요")
        }
    }

    private fun receiveRecording(client: MqttAsyncClient, message: MqttMessage) {
        val save = saveRecording ?: return
        if (message.isRetained || message.qos != 1) return
        val receipt = MqttAudio.receipt(message.payload, save) ?: return
        try {
            client.publish(recordingAckTopic, receipt, 1, false)
        } catch (_: MqttException) {
            // The sender can retry the same recording ID after reconnecting.
        }
    }

    private fun receive(topic: String, message: MqttMessage) {
        if (message.payload.size > 4096) return
        val data = try {
            JSONObject(message.payload.toString(Charsets.UTF_8))
        } catch (_: JSONException) {
            return
        }
        if (topic == statusTopic && data.optInt("v") == 2) {
            val online = data.opt("online") as? Boolean ?: return
            if (c6Online != online) delivery.reset()
            c6Online = online
            show(if (online) "C6 온라인 · 진동 연결됨" else "C6 오프라인")
            return
        }

        if (topic != replyTopic || message.isRetained || !c6Online) return
        val result = data.optString("status")
        if (result != "applied" && result != "rejected") return
        val command = delivery.acknowledge(data.optString("request_id")) ?: return
        show(if (result == "applied") "C6 진동 적용 확인 · ${levelName(command.level)}"
            else "C6가 진동 명령을 거절했습니다")
    }

    private fun onWorker(action: () -> Unit) {
        try {
            worker.execute { if (!closed) action() }
        } catch (_: RejectedExecutionException) {
            // A final callback may arrive while this Activity is closing.
        }
    }

    private fun disconnect() {
        val client = mqtt
        mqtt = null
        c6Online = false
        delivery.reset()
        if (client == null) return
        try {
            if (client.isConnected) client.disconnectForcibly(0, 500)
        } catch (_: MqttException) {
        } finally {
            try { client.close(true) } catch (_: MqttException) { }
        }
    }

    private fun levelName(level: Int) = when (level) {
        2 -> "강"
        1 -> "약"
        else -> "정지"
    }

    companion object { private const val FRAME_TIMEOUT_MS = 2000L }
}
