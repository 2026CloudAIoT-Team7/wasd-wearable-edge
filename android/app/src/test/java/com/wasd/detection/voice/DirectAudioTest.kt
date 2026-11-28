package com.wasd.detection.voice

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DirectAudioTest {
    private val key = ByteArray(32) { it.toByte() }
    private val nonce = ByteArray(12) { (it + 16).toByte() }
    private val pcm = byteArrayOf(0, 1, 2, 3, 4, 5)

    @Test fun receivesAuthenticatedAudioAndBindsReceiptToItsHeader() {
        val header = ByteBuffer.allocate(28).putInt(0x57415331).putLong(0x0123456789abcdefL)
            .putInt(pcm.size).put(nonce).array()
        val protocol = AudioProtocol(key)
        val ciphertext = cipher(Cipher.ENCRYPT_MODE, nonce, header).doFinal(pcm)
        fun stream() = DataInputStream(ByteArrayInputStream(ciphertext))
        val recording = protocol.decode(header, stream())
        assertEquals("0123456789abcdef", recording.id)
        assertArrayEquals(pcm, recording.pcm)
        val receipt = protocol.receipt(header, true)
        val ack = header.copyOf().also { it[2] = 'A'.code.toByte() }
        assertArrayEquals(byteArrayOf(1), cipher(Cipher.DECRYPT_MODE, receipt.copyOfRange(0, 12), ack)
            .doFinal(receipt, 12, 17))
        header[4] = 0x77
        assertThrows(AEADBadTagException::class.java) { protocol.decode(header, stream()) }
    }

    @Test fun pcmIsWrappedInTheExpectedWavFormat() {
        val wav = wavFromPcm(pcm)
        val data = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals(16000, data.getInt(24))
        assertEquals(pcm.size, data.getInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
    }

    private fun cipher(mode: Int, iv: ByteArray, aad: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        updateAAD(aad)
    }
}
