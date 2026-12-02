package com.wasd.detection

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import com.wasd.detection.voice.Coordinates
import com.wasd.detection.voice.NavigationFix
import java.util.concurrent.TimeUnit

internal class PhoneLocation(private val context: Context, private val onStatus: (String) -> Unit) : LocationListener {
    private val manager = context.getSystemService(LocationManager::class.java)
    @Volatile private var latest: Location? = null
    private var onCoordinatesAvailable: (() -> Unit)? = null

    fun permitted() = has(Manifest.permission.ACCESS_FINE_LOCATION) || has(Manifest.permission.ACCESS_COARSE_LOCATION)
    private fun has(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun coordinates(): Coordinates? = recentFix(60)?.let { Coordinates(it.latitude, it.longitude).takeIf(Coordinates::valid) }

    fun navigationFix(): NavigationFix? {
        val fix = recentFix(12) ?: return null
        val point = Coordinates(fix.latitude, fix.longitude)
        if (!point.valid() || fix.time <= 0) return null
        val heading = fix.bearing.takeIf { fix.hasBearing() && it.isFinite() && it >= 0f && it < 360f }
        return NavigationFix(point, fix.time, fix.elapsedRealtimeNanos, heading)
    }

    private fun recentFix(maxAgeSeconds: Long): Location? {
        val fix = latest ?: return null
        val age = SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos
        return fix.takeIf { age in 0..TimeUnit.SECONDS.toNanos(maxAgeSeconds) }
    }

    fun start(onCoordinatesAvailable: (() -> Unit)? = null) {
        stop()
        this.onCoordinatesAvailable = onCoordinatesAvailable
        if (!permitted()) {
            onStatus("목적지 검색과 경로 안내에 위치 권한이 필요합니다.")
            return
        }
        val service = manager ?: return onStatus("휴대폰 위치 서비스를 사용할 수 없습니다.")
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { it in service.allProviders }
            .filter { it != LocationManager.GPS_PROVIDER || has(Manifest.permission.ACCESS_FINE_LOCATION) }
        var enabled = false
        for (provider in providers) {
            try {
                service.requestLocationUpdates(provider, 3_000L, 0f, this, Looper.getMainLooper())
                if (service.isProviderEnabled(provider)) {
                    enabled = true
                    service.getLastKnownLocation(provider)?.let { accept(it) }
                }
            } catch (_: SecurityException) {
                // Another allowed provider may still offer a location.
            }
        }
        onStatus(when {
            coordinates() != null -> "현재 위치 수신 중"
            enabled -> "현재 위치 신호를 기다리고 있습니다."
            else -> "휴대폰에서 위치 서비스를 켜 주세요."
        })
    }

    private fun accept(location: Location) {
        if (location.elapsedRealtimeNanos < (latest?.elapsedRealtimeNanos ?: 0L)) return
        val hadCoordinates = coordinates() != null
        latest = location
        if (!hadCoordinates && coordinates() != null) onCoordinatesAvailable?.invoke()
    }

    override fun onLocationChanged(location: Location) {
        accept(location)
        if (coordinates() != null) onStatus("현재 위치 수신 중")
    }

    override fun onProviderEnabled(provider: String) { onStatus("현재 위치 신호를 기다리고 있습니다.") }
    override fun onProviderDisabled(provider: String) {
        if (latest?.provider == provider) latest = null
        if (coordinates() == null) onStatus("현재 위치 신호를 확인해 주세요.")
    }
    @Deprecated("Android 10 호환")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    fun stop() {
        try { manager?.removeUpdates(this) } catch (_: SecurityException) { }
        latest = null
        onCoordinatesAvailable = null
    }
}
