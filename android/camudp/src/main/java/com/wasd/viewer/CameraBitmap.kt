package com.wasd.viewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix

/** Rotates the VGA camera JPEG 90° clockwise into an upright 480 × 640 bitmap. */
fun ReceivedFrame.decodeCameraBitmap(): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
    if (options.outWidth != 640 || options.outHeight != 480) return null

    options.inJustDecodeBounds = false
    options.inPreferredConfig = Bitmap.Config.ARGB_8888
    val source = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: return null
    return try {
        val rotation = Matrix().apply { setRotate(90f) }
        Bitmap.createBitmap(source, 0, 0, source.width, source.height, rotation, false)
    } finally {
        source.recycle()
    }
}
