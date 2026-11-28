package com.wasd.sensors

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import kotlin.math.atan2

class SensorReader(
    private val context: Context,
    private val onLocation: (Location?, String) -> Unit,
    private val onHeading: (Float?, String) -> Unit,
) : LocationListener, SensorEventListener {
    private val locations = context.getSystemService(LocationManager::class.java)
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val rotation = FloatArray(9)
    private val gravity = FloatArray(3)
    private var hasGravity = false
    private var active = false
    private var listeningForGps = false

    fun start() {
        if (active) return
        active = true
        startCompass()
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            onLocation(null, "정확한 위치 권한이 필요합니다.")
            return
        }
        val gps = LocationManager.GPS_PROVIDER
        if (locations == null || gps !in locations.allProviders) {
            onLocation(null, "이 기기에서 GPS를 지원하지 않습니다.")
            return
        }
        try {
            locations.requestLocationUpdates(gps, 1_000L, 0f, this, Looper.getMainLooper())
            listeningForGps = true
            if (locations.isProviderEnabled(gps)) onProviderEnabled(gps) else onProviderDisabled(gps)
        } catch (_: SecurityException) {
            onLocation(null, "정확한 위치 권한이 필요합니다.")
        }
    }

    private fun startCompass() {
        onHeading(null, "방위 측정을 기다리고 있습니다.")
        val manager = sensors
        if (manager == null) {
            onHeading(null, "이 기기에서 나침반 센서를 사용할 수 없습니다.")
            return
        }
        val vector = manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: manager.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
        if (vector != null && manager.registerListener(this, vector, 100_000)) return

        val accel = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val magnetic = manager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        if (accel != null && magnetic != null && manager.registerListener(this, accel, 100_000) &&
            manager.registerListener(this, magnetic, 100_000)
        ) return
        manager.unregisterListener(this)
        onHeading(null, "이 기기에서 나침반 센서를 사용할 수 없습니다.")
    }

    fun stop() {
        active = false
        if (listeningForGps) locations?.removeUpdates(this)
        listeningForGps = false
        sensors?.unregisterListener(this)
        hasGravity = false
    }

    override fun onLocationChanged(location: Location) {
        if (active) onLocation(location, "GPS 수신 중")
    }

    override fun onProviderEnabled(provider: String) {
        if (active) onLocation(null, "GPS 신호를 기다리고 있습니다.")
    }

    override fun onProviderDisabled(provider: String) {
        if (active) onLocation(null, "휴대폰 설정에서 위치를 켜 주세요.")
    }

    @Deprecated("Required for Android 10")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    override fun onSensorChanged(event: SensorEvent) {
        if (!active) return
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR ->
                SensorManager.getRotationMatrixFromVector(rotation, event.values)
            Sensor.TYPE_ACCELEROMETER -> {
                event.values.copyInto(gravity, endIndex = 3)
                hasGravity = true
                return
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                if (!hasGravity) return
                if (!SensorManager.getRotationMatrix(rotation, null, gravity, event.values)) {
                    onHeading(null, "방위를 측정하기 어렵습니다.")
                    return
                }
            }
            else -> return
        }
        // Device +Y points toward the top edge. Project it onto the east/north plane.
        val east = rotation[1]
        val north = rotation[4]
        if (east * east + north * north < 0.01f) {
            onHeading(null, "휴대폰을 조금 더 평평하게 들어 주세요.")
            return
        }
        val degrees = Math.toDegrees(atan2(east.toDouble(), north.toDouble()))
        val heading = ((degrees + 360.0) % 360.0).toFloat() % 360f
        val status = if (event.accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW)
            "정확도가 낮습니다. 주변 금속이나 자석에서 떨어져 주세요."
        else ""
        onHeading(heading, status)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
