package com.wasd.sensors

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import com.wasd.sensors.databinding.ActivitySensorsBinding
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import org.json.JSONException
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var ui: ActivitySensorsBinding
    private lateinit var reader: SensorReader
    private val requestWorker = Executors.newSingleThreadExecutor()
    private var latestFix: Location? = null
    private var latestHeading: Float? = null
    private var sending = false
    private val directions by lazy { resources.getStringArray(R.array.directions) }
    private val timeFormat by lazy { DateFormat.getTimeInstance(DateFormat.MEDIUM) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivitySensorsBinding.inflate(layoutInflater)
        setContentView(ui.root)
        reader = SensorReader(this, ::showLocation, ::showHeading)
        ui.sendLocation.setOnClickListener { sendLocation() }
        ui.locationAction.setOnClickListener {
            when {
                hasPreciseLocation() -> startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                needsAppSettings() -> startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)))
                else -> requestPermissions(arrayOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION), LOCATION_REQUEST)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        reader.start()
    }

    override fun onPause() {
        reader.stop()
        latestFix = null
        latestHeading = null
        updateSendButton()
        super.onPause()
    }

    override fun onDestroy() {
        requestWorker.shutdown()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == LOCATION_REQUEST && grantResults.isNotEmpty()) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("requested_location", true).apply()
            // onResume starts the reader with the new permissions after the system dialog closes.
            updateLocationAction()
        }
    }

    private fun hasPreciseLocation() =
        checkSelfPermission(ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun needsAppSettings() = getPreferences(MODE_PRIVATE).getBoolean("requested_location", false) &&
        !shouldShowRequestPermissionRationale(ACCESS_FINE_LOCATION)

    private fun updateLocationAction() {
        val locations = getSystemService(LocationManager::class.java)
        val action = when {
            !hasPreciseLocation() -> if (needsAppSettings()) R.string.app_settings else R.string.allow_location
            locations?.allProviders?.contains(LocationManager.GPS_PROVIDER) == true &&
                !locations.isProviderEnabled(LocationManager.GPS_PROVIDER) -> R.string.location_settings
            else -> null
        }
        ui.locationAction.visibility = if (action == null) View.GONE else View.VISIBLE
        if (action != null) ui.locationAction.setText(action)
    }

    private fun showLocation(fix: Location?, status: String) {
        latestFix = fix
        val empty = getString(R.string.empty_value)
        fun coordinate(value: Double?) = value?.let { String.format(Locale.US, "%.6f", it) } ?: empty
        ui.coordinates.text = getString(R.string.coordinates, coordinate(fix?.latitude), coordinate(fix?.longitude))
        ui.gpsNote.text = if (fix == null) status else {
            val time = timeFormat.format(Date(fix.time))
            if (fix.hasAccuracy()) getString(R.string.fix_detail, fix.accuracy, time) else getString(R.string.fix_time, time)
        }
        updateLocationAction()
        updateSendButton()
    }

    private fun showHeading(degrees: Float?, status: String) {
        latestHeading = degrees?.takeIf { it.isFinite() }
        val value = if (degrees == null) getString(R.string.empty_value) else {
            val rounded = degrees.roundToInt() % 360
            getString(R.string.heading_value, rounded, directions[((rounded + 22) / 45) % 8])
        }
        if (ui.heading.text != value) ui.heading.text = value
        if (ui.compassNote.text != status) ui.compassNote.text = status
    }

    private fun updateSendButton() {
        ui.sendLocation.isEnabled = !sending && latestFix != null
    }

    private fun sendLocation() {
        val fix = latestFix ?: return
        val heading = latestHeading
        if (sending || !hasPreciseLocation()) return
        if (SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos > 30_000_000_000L) {
            ui.sendResult.setText(R.string.location_stale)
            return
        }
        sending = true
        updateSendButton()
        ui.sendResult.setText(R.string.sending_location)
        requestWorker.execute {
            val message = try {
                val response = LocationApi.send(fix.latitude, fix.longitude, heading, fix.time)
                val label = if (response.code in 200..299) R.string.send_success else R.string.send_failed
                val body = try {
                    JSONObject(response.body).toString(2)
                } catch (_: JSONException) {
                    response.body
                }
                listOf(getString(label, response.code), body).filter { it.isNotBlank() }.joinToString("\n")
            } catch (e: IOException) {
                getString(R.string.send_connection_failed, e.localizedMessage ?: e.javaClass.simpleName)
            }
            runOnUiThread {
                if (!isDestroyed) {
                    sending = false
                    ui.sendResult.text = message
                    updateSendButton()
                }
            }
        }
    }

    private companion object {
        const val LOCATION_REQUEST = 1
    }
}
