package com.wasd.detection.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class Recording(val id: String, val pcm: ByteArray)

internal object MqttAudio {
    private const val ID_BYTES = Long.SIZE_BYTES
    const val MAX_PAYLOAD = ID_BYTES + 160000

    // TLS authenticates the sender. PCM is little endian and the recording ID is big endian.
    fun receipt(payload: ByteArray, save: (Recording) -> Boolean): ByteArray? {
        if (payload.size !in (ID_BYTES + 2)..MAX_PAYLOAD || payload.size % 2 != 0) return null
        val id = ByteBuffer.wrap(payload).long.toULong().toString(16).padStart(16, '0')
        val saved = save(Recording(id, payload.copyOfRange(ID_BYTES, payload.size)))
        return payload.copyOf(ID_BYTES + 1).apply { this[ID_BYTES] = if (saved) 1 else 0 }
    }
}

internal fun wavFromPcm(pcm: ByteArray): ByteArray =
    ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + pcm.size)
        .put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
        .putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
        .put("data".toByteArray(Charsets.US_ASCII)).putInt(pcm.size).put(pcm).array()
