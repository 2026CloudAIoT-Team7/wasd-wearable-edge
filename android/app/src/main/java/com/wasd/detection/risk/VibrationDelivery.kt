package com.wasd.detection.risk

import java.util.UUID

internal data class VibrationCommand(val id: String, val level: Int)

internal class VibrationDelivery {
    private var lastLevel = 0
    private var pending: VibrationCommand? = null
    private var retryAt = 0L

    fun next(level: Int, now: Long): VibrationCommand? {
        val command = pending
        if (command?.level == level) {
            if (now < retryAt) return null
            retryAt = now + ACK_TIMEOUT_MS
            return command
        }
        if (command == null && level == lastLevel) return null

        return VibrationCommand("fb-" + UUID.randomUUID().toString(), level).also {
            pending = it
            retryAt = now + ACK_TIMEOUT_MS
        }
    }

    fun acknowledge(requestId: String): VibrationCommand? {
        val command = pending?.takeIf { it.id == requestId } ?: return null
        lastLevel = command.level
        pending = null
        return command
    }

    fun reset() {
        lastLevel = 0
        pending = null
    }

    companion object { const val ACK_TIMEOUT_MS = 1000L }
}
