package com.wasd.detection.risk

import com.wasd.detection.voice.MqttAudio
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer

/** MQTT 3.1.1 wire handling for the paired device's audio and vibration topics. */
internal class PhoneMqttSession(
    private val socket: Socket,
    input: InputStream,
    private val output: OutputStream,
    deviceId: String,
    private val onConnect: (PhoneMqttSession) -> Unit,
    private val onPublish: (PhoneMqttSession, String, ByteArray) -> Unit,
) : AutoCloseable {
    private val input = DataInputStream(BufferedInputStream(input))
    private val root = "wasd/v2/$deviceId"
    private val command = "$root/commands/vibration"
    val events = "$root/events/vibration"
    val status = "$root/status"
    val recording = "$root/audio/recording"
    private val receipt = "$root/audio/ack"
    private val identity = "c6-$deviceId"
    private var publishId = 0
    private var vibrationSubscribed = false
    private var audioSubscribed = false

    fun run() {
        val connection = packet()
        if (connection.header != 0x10) invalid()
        val fields = connection.fields
        if (fields.text() != "MQTT" || fields.byte() != 4) {
            write(0x20, byteArrayOf(0, 1))
            return
        }
        val flags = fields.byte()
        if (flags and 0xC3 != 0x02) invalid()
        val keepAlive = fields.number()
        if (fields.text() != identity) {
            write(0x20, byteArrayOf(0, 5))
            return
        }
        if (flags and 4 != 0) {
            if (fields.text() != status) invalid()
            fields.bytes(fields.number())
        }
        fields.end()
        write(0x20, byteArrayOf(0, 0))
        socket.soTimeout = (keepAlive.coerceIn(5, 30) * 1500)
        onConnect(this)

        while (true) {
            val message = packet()
            val body = message.fields
            when {
                message.header == 0x82 -> {
                    val id = body.id()
                    val requestedTopic = body.text()
                    val quality = body.byte()
                    val accepted = quality == 1 && (requestedTopic == command || requestedTopic == receipt)
                    if (accepted && requestedTopic == command) vibrationSubscribed = true
                    if (accepted && requestedTopic == receipt) audioSubscribed = true
                    body.end()
                    write(0x90, id.asBytes() + byteArrayOf(if (accepted) 1 else 0x80.toByte()))
                }
                message.header and 0xF6 == 0x32 -> {
                    val topic = body.text()
                    val packetId = body.id()
                    val allowed = when (topic) {
                        status -> vibrationSubscribed && body.remaining <= CONTROL_LIMIT
                        events -> vibrationSubscribed && body.remaining <= CONTROL_LIMIT
                        recording -> audioSubscribed && body.remaining <= MqttAudio.MAX_PAYLOAD
                        else -> false
                    }
                    if (!allowed || (topic != status && message.header and 1 != 0)) invalid()
                    val payload = body.bytes(body.remaining)
                    write(0x40, packetId.asBytes())
                    onPublish(this, topic, payload)
                }
                message.header == 0x40 -> { body.id(); body.end() }
                message.header == 0xC0 -> { body.end(); write(0xD0, byteArrayOf()) }
                message.header == 0xE0 -> { body.end(); return }
                else -> invalid()
            }
        }
    }

    fun command(payload: ByteArray) = publish(command, payload)

    fun audioReceipt(payload: ByteArray) = publish(receipt, payload)

    @Synchronized private fun publish(name: String, payload: ByteArray) {
        publishId = publishId % 65535 + 1
        val topic = name.toByteArray(Charsets.UTF_8)
        write(0x32, topic.size.asBytes() + topic + publishId.asBytes() + payload)
    }

    @Synchronized private fun write(header: Int, payload: ByteArray) {
        val headerBytes = ByteArray(3)
        headerBytes[0] = header.toByte()
        var headerSize = 1
        var size = payload.size
        do {
            val digit = size % 128
            size /= 128
            headerBytes[headerSize++] = (if (size == 0) digit else digit or 0x80).toByte()
        } while (size != 0)
        output.write(headerBytes.copyOf(headerSize) + payload)
        output.flush()
    }

    private fun packet(): Packet {
        val header = input.readUnsignedByte()
        var size = 0
        for (index in 0..2) {
            val digit = input.readUnsignedByte()
            size += (digit and 127) shl (index * 7)
            if (digit and 128 != 0) continue
            val limit = if (header and 0xF6 == 0x32) MqttAudio.MAX_PAYLOAD + 128 else CONTROL_LIMIT
            if (size > limit || (index > 0 && digit == 0)) invalid()
            val bytes = ByteArray(size)
            input.readFully(bytes)
            return Packet(header, Fields(ByteBuffer.wrap(bytes)))
        }
        invalid()
    }

    override fun close() = socket.close()

    private class Packet(val header: Int, val fields: Fields)

    private class Fields(private val data: ByteBuffer) {
        val remaining: Int get() = data.remaining()
        fun byte(): Int = if (remaining >= 1) data.get().toInt() and 255 else throw EOFException()
        fun number(): Int = (byte() shl 8) or byte()
        fun id(): Int = number().also { if (it == 0) invalid() }
        fun bytes(count: Int): ByteArray =
            if (count <= remaining) ByteArray(count).also(data::get) else throw EOFException()
        fun text(): String = bytes(number()).toString(Charsets.UTF_8)
        fun end() { if (remaining != 0) invalid() }
    }

    companion object {
        private const val CONTROL_LIMIT = 1024
        private fun invalid(): Nothing = throw IOException("Invalid paired-device MQTT packet")
        private fun Int.asBytes() = byteArrayOf((this shr 8).toByte(), toByte())
    }
}
