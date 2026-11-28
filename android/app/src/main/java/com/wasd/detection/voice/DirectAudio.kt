package com.wasd.detection.voice

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class Recording(val id: String, val pcm: ByteArray)

internal class AudioProtocol(key: ByteArray) {
    private val key = SecretKeySpec(key, "AES")
    private val random = SecureRandom()

    fun decode(header: ByteArray, input: DataInputStream): Recording {
        val fields = ByteBuffer.wrap(header)
        if (fields.int != 0x57415331) throw IOException("Invalid recording header")
        val id = fields.long
        val bytes = fields.int
        if (bytes !in 2..160000 || bytes % 2 != 0) throw IOException("Invalid recording length")
        val encrypted = ByteArray(bytes + TAG_SIZE)
        input.readFully(encrypted)
        val nonce = header.copyOfRange(16, HEADER_SIZE)
        return Recording(java.lang.Long.toHexString(id).padStart(16, '0'),
            cipher(Cipher.DECRYPT_MODE, nonce, header).doFinal(encrypted))
    }

    fun receipt(header: ByteArray, accepted: Boolean): ByteArray {
        val nonce = ByteArray(12).also(random::nextBytes)
        nonce[0] = (nonce[0].toInt() or 0x80).toByte()
        val aad = header.copyOf().also { it[2] = 'A'.code.toByte() }
        val status = byteArrayOf(if (accepted) 1 else 0)
        return nonce + cipher(Cipher.ENCRYPT_MODE, nonce, aad).doFinal(status)
    }

    private fun cipher(mode: Int, nonce: ByteArray, aad: ByteArray) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, nonce))
            updateAAD(aad)
        }

    companion object {
        const val HEADER_SIZE = 28
        private const val TAG_SIZE = 16
    }
}

internal class DirectAudioReceiver(key: ByteArray, private val receive: (Recording) -> Boolean) : AutoCloseable {
    private val server = ServerSocket()
    private val protocol = AudioProtocol(key)

    fun listen() {
        server.reuseAddress = true
        server.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), PORT), 4)
    }

    fun accept() {
        server.accept().use { socket ->
            try {
                socket.soTimeout = 4000
                val input = DataInputStream(socket.getInputStream())
                val header = ByteArray(AudioProtocol.HEADER_SIZE)
                input.readFully(header)
                val record = protocol.decode(header, input)
                val accepted = receive(record)
                socket.getOutputStream().write(protocol.receipt(header, accepted))
            } catch (_: GeneralSecurityException) {
                // Ignore unauthenticated recordings and never send them to transcription.
            } catch (_: IOException) {
                // A partial upload is retried by the device using the same recording ID.
            }
        }
    }

    override fun close() = server.close()

    companion object { const val PORT = 5001 }
}

internal fun wavFromPcm(pcm: ByteArray): ByteArray =
    ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + pcm.size)
        .put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
        .putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
        .put("data".toByteArray(Charsets.US_ASCII)).putInt(pcm.size).put(pcm).array()
