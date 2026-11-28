package com.wasd.viewer

/** Complete CAM2 JPEG. captureUs is the ESP32 clock, not Android wall time. */
data class ReceivedFrame(val id: Long, val captureUs: Long, val session: Long, val jpeg: ByteArray)

object NativeReceiver {
    init { System.loadLibrary("viewer") }
    external fun start(port: Int): Long
    external fun nextFrame(handle: Long): ReceivedFrame?
    external fun stop(handle: Long)
}
