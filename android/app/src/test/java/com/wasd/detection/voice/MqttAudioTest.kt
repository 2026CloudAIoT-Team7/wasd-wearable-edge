package com.wasd.detection.voice

import com.wasd.detection.risk.PhoneMqttSession
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MqttAudioTest {
    private val pcm = byteArrayOf(0, 1, 2, 3, 4, 5)

    @Test fun brokerReceivesFiveSecondsOfAudioAlongsideVibrationMessages() {
        val root = "wasd/v2/glasses-01"
        val id = ByteBuffer.allocate(8).putLong(0x8123456789abcdefUL.toLong()).array()
        val audio = ByteArray(160000) { it.toByte() }
        val inputs = packet(0x10, field("MQTT") + byteArrayOf(4, 2, 0, 15) + field("c6-glasses-01")) +
            packet(0x82, byteArrayOf(0, 1) + field("$root/commands/vibration") + byteArrayOf(1)) +
            packet(0x82, byteArrayOf(0, 2) + field("$root/audio/ack") + byteArrayOf(1)) +
            packet(0x32, field("$root/audio/recording") + byteArrayOf(0, 3) + id + audio) +
            packet(0x32, field("$root/events/vibration") + byteArrayOf(0, 4) + byteArrayOf(42)) +
            packet(0xE0, byteArrayOf())
        val output = ByteArrayOutputStream()
        var received = 0
        Socket().use { socket ->
            PhoneMqttSession(socket, ByteArrayInputStream(inputs), output, "glasses-01", {}, { peer, name, payload ->
                received++
                if (name == peer.recording) {
                    val receipt = checkNotNull(MqttAudio.receipt(payload) {
                        assertEquals("8123456789abcdef", it.id)
                        assertArrayEquals(audio, it.pcm)
                        true
                    })
                    peer.audioReceipt(receipt)
                } else {
                    assertEquals(peer.events, name)
                    assertArrayEquals(byteArrayOf(42), payload)
                }
            }).run()
        }
        assertEquals(2, received)
        assertArrayEquals(packet(0x20, byteArrayOf(0, 0)) +
            packet(0x90, byteArrayOf(0, 1, 1)) + packet(0x90, byteArrayOf(0, 2, 1)) +
            packet(0x40, byteArrayOf(0, 3)) +
            packet(0x32, field("$root/audio/ack") + byteArrayOf(0, 1) + id + byteArrayOf(1)) +
            packet(0x40, byteArrayOf(0, 4)), output.toByteArray())
    }

    @Test fun receiptReportsStorageRejectionAndRejectsInvalidPcmLengths() {
        val id = ByteArray(8) { it.toByte() }
        assertArrayEquals(id + byteArrayOf(0), MqttAudio.receipt(id + pcm) { false })
        assertNull(MqttAudio.receipt(id) { error("Empty recording") })
        assertNull(MqttAudio.receipt(id + byteArrayOf(1)) { error("Odd PCM size") })
        assertNull(MqttAudio.receipt(ByteArray(MqttAudio.MAX_PAYLOAD + 2)) { error("Oversize recording") })
    }

    @Test fun pcmIsWrappedInTheExpectedWavFormat() {
        val wav = wavFromPcm(pcm)
        val data = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals(16000, data.getInt(24))
        assertEquals(pcm.size, data.getInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
    }

    private fun field(text: String): ByteArray {
        val bytes = text.toByteArray()
        return ByteBuffer.allocate(2 + bytes.size).putShort(bytes.size.toShort()).put(bytes).array()
    }

    private fun packet(header: Int, body: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write(header)
        var remaining = body.size
        do {
            val digit = remaining and 127
            remaining = remaining ushr 7
            write(if (remaining == 0) digit else digit or 128)
        } while (remaining != 0)
        write(body)
    }.toByteArray()
}
