package com.wasd.detection.glasses

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.provider.Settings
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.wasd.detection.R
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future

@SuppressLint("MissingPermission")
internal class GlassesSetupActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val settings by lazy { GlassesSettings(applicationContext) }
    private var scanning: Pair<BluetoothLeScanner, ScanCallback>? = null
    private val found = mutableSetOf<String>()
    private var savedDevices = emptyMap<String, SavedGlasses>()
    private var selected: Glasses? = null
    private var active: BleGlassesConnection? = null
    private var setupJob: Future<*>? = null
    private var completed = false

    private data class Glasses(val device: BluetoothDevice, val name: String) {
        fun savedDevice() = SavedGlasses(device.address, name)
    }

    private class SavedSettingsUnreadable : Exception()

    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var devices: LinearLayout
    private lateinit var search: Button
    private lateinit var form: View
    private lateinit var ssid: EditText
    private lateinit var password: EditText
    private lateinit var setupCode: EditText
    private lateinit var reveal: CheckBox
    private lateinit var connect: Button
    private lateinit var done: Button

    private val stopSearch = Runnable {
        endSearch()
        status.setText(when {
            found.isNotEmpty() -> R.string.glasses_choose
            savedDevices.isNotEmpty() -> R.string.glasses_saved_hint
            else -> R.string.glasses_not_found
        })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.glasses_setup)
        status = findViewById(R.id.setup_status)
        progress = findViewById(R.id.setup_progress)
        devices = findViewById(R.id.setup_devices)
        search = findViewById(R.id.setup_search)
        form = findViewById(R.id.setup_form)
        ssid = findViewById(R.id.setup_ssid)
        password = findViewById(R.id.setup_password)
        setupCode = findViewById(R.id.setup_code)
        reveal = findViewById(R.id.setup_reveal)
        connect = findViewById(R.id.setup_connect)
        done = findViewById(R.id.setup_done)
        findViewById<Button>(R.id.setup_back).setOnClickListener { finish() }
        done.setOnClickListener { finish() }
        connect.setOnClickListener { provision() }
        reveal.setOnCheckedChangeListener { _, checked ->
            password.transformationMethod = if (checked) null else PasswordTransformationMethod.getInstance()
            password.setSelection(password.length())
        }
        beginSearch()
    }

    private fun searchAction(label: Int, action: () -> Unit) {
        search.setText(label)
        search.setOnClickListener { action() }
    }

    private fun permissions(): Array<String> = if (Build.VERSION.SDK_INT >= 31) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    }

    private fun missingPermission(): Boolean {
        val required = if (Build.VERSION.SDK_INT >= 31) permissions().asList()
            else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        return required.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    private fun showPermissionSettings() {
        status.setText(R.string.glasses_nearby_permission)
        searchAction(R.string.glasses_open_settings) {
            searchAction(R.string.glasses_search, ::beginSearch)
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private fun beginSearch() {
        if (completed || active != null) return
        endSearch()
        selected = null
        form.visibility = View.GONE
        devices.removeAllViews()
        found.clear()
        searchAction(R.string.glasses_search, ::beginSearch)

        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            status.setText(R.string.glasses_unavailable)
            return
        }
        if (missingPermission()) {
            val prefs = getPreferences(MODE_PRIVATE)
            val key = "requested_ble_${Build.VERSION.SDK_INT}"
            if (prefs.getBoolean(key, false) && permissions().none(::shouldShowRequestPermissionRationale)) {
                showPermissionSettings()
            } else {
                prefs.edit().putBoolean(key, true).apply()
                requestPermissions(permissions(), REQUEST_PERMISSIONS)
            }
            return
        }
        if (!adapter.isEnabled) {
            status.setText(R.string.glasses_enable)
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQUEST_ENABLE)
            return
        }
        if (Build.VERSION.SDK_INT < 31 && getSystemService(LocationManager::class.java)?.isLocationEnabled != true) {
            status.setText(R.string.glasses_location_required)
            searchAction(R.string.glasses_location_settings) {
                searchAction(R.string.glasses_search, ::beginSearch)
                startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            }
            return
        }
        savedDevices = settings.devices().associateBy { it.address }
        savedDevices.values.forEach {
            addDevice(Glasses(adapter.getRemoteDevice(it.address), it.name), saved = true)
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            status.setText(R.string.glasses_search_failed)
            return
        }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val current = this
                main.post {
                    if (scanning?.second === current) addResult(result)
                }
            }
            override fun onScanFailed(errorCode: Int) {
                val current = this
                main.post {
                    if (scanning?.second === current) {
                        endSearch()
                        status.setText(R.string.glasses_search_failed)
                    }
                }
            }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(BleGlassesConnection.SERVICE)).build()
        val config = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanning = scanner to callback
            scanner.startScan(listOf(filter), config, callback)
            status.setText(R.string.glasses_searching)
            progress.visibility = View.VISIBLE
            main.postDelayed(stopSearch, 12_000)
        } catch (_: RuntimeException) {
            endSearch()
            status.setText(R.string.glasses_search_failed)
        }
    }

    private fun addResult(result: ScanResult) {
        val name = result.scanRecord?.deviceName ?: result.device.name ?: return
        if (!name.startsWith(BleGlassesConnection.NAME_PREFIX) || !found.add(result.device.address)) return
        val glasses = Glasses(result.device, name)
        if (savedDevices[result.device.address]?.name != name) addDevice(glasses, saved = false)
        status.setText(R.string.glasses_choose)
    }

    private fun addDevice(glasses: Glasses, saved: Boolean) {
        devices.addView(Button(this).apply {
            text = if (saved) getString(R.string.glasses_saved_device, glasses.name) else glasses.name
            isAllCaps = false
            setOnClickListener {
                if (saved) {
                    select(glasses)
                    form.visibility = View.GONE
                    connect(glasses, entered = null)
                } else {
                    choose(glasses)
                }
            }
        })
        if (saved) {
            devices.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                setText(R.string.glasses_edit_saved)
                isAllCaps = false
                setOnClickListener { choose(glasses) }
            })
        }
    }

    private fun select(glasses: Glasses) {
        endSearch()
        selected = glasses
        password.text.clear()
        setupCode.text.clear()
        reveal.isChecked = false
        devices.removeAllViews()
    }

    private fun choose(glasses: Glasses) {
        select(glasses)
        status.text = getString(R.string.glasses_selected, glasses.name)
        form.visibility = View.VISIBLE
    }

    private fun endSearch() {
        main.removeCallbacks(stopSearch)
        val previous = scanning
        scanning = null
        try { previous?.first?.stopScan(previous.second) } catch (_: RuntimeException) { }
        progress.visibility = View.GONE
    }

    private fun provision() {
        val glasses = selected ?: return
        if (active != null) return
        val network = ssid.text.toString()
        val passphrase = password.text.toString()
        val code = setupCode.text.toString().trim().lowercase(Locale.ROOT)
        if (network.toByteArray().size !in 1..32 || '\u0000' in network) {
            ssid.error = getString(R.string.glasses_bad_ssid)
            return
        }
        if (passphrase.isNotEmpty() && (passphrase.toByteArray().size !in 8..63 || '\u0000' in passphrase)) {
            password.error = getString(R.string.glasses_bad_password)
            return
        }
        if (!SETUP_CODE.matches(code)) {
            setupCode.error = getString(R.string.glasses_bad_code)
            return
        }

        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(form.windowToken, 0)
        connect(glasses, GlassesCredentials(network, passphrase, code))
    }

    private fun connect(glasses: Glasses, entered: GlassesCredentials?) {
        if (active != null) return
        if (missingPermission()) {
            form.visibility = View.VISIBLE
            showPermissionSettings()
            return
        }

        val savedDevice = glasses.savedDevice()
        val connection = BleGlassesConnection(this, glasses.device)
        active = connection
        busy(true)
        status.setText(R.string.glasses_connecting)
        setupJob = worker.submit {
            val result = runCatching {
                val address = connection.use {
                    val credentials = entered ?: runCatching { settings.credentials(savedDevice) }
                        .getOrElse { throw SavedSettingsUnreadable() }
                    it.open()
                    EspWifiProvisioning(it).connect(credentials.ssid, credentials.password, credentials.setupCode) { stage ->
                        main.post {
                            if (active === connection) status.setText(when (stage) {
                                SetupStage.AUTHENTICATING -> R.string.glasses_authenticating
                                SetupStage.SENDING -> R.string.glasses_sending
                                SetupStage.WAITING_FOR_WIFI -> R.string.glasses_waiting
                            })
                        }
                    }
                }
                val saved = entered == null || runCatching { settings.save(savedDevice, entered) }.isSuccess
                address to saved
            }
            main.post {
                if (active !== connection) return@post
                active = null
                setupJob = null
                busy(false)
                result.fold(
                    onSuccess = { (address, saved) ->
                        completed = true
                        password.text.clear()
                        setupCode.text.clear()
                        form.visibility = View.GONE
                        search.visibility = View.GONE
                        done.visibility = View.VISIBLE
                        val message = if (saved) R.string.glasses_connected else R.string.glasses_connected_save_failed
                        status.text = getString(message, address)
                        setResult(RESULT_OK, Intent().putExtra(EXTRA_NAME, glasses.name))
                        if (intent.getBooleanExtra(EXTRA_RETURN_ON_CONNECTION, false)) {
                            if (!saved) Toast.makeText(this, status.text, Toast.LENGTH_LONG).show()
                            finish()
                        }
                    },
                    onFailure = { failure ->
                        if (entered == null) form.visibility = View.VISIBLE
                        status.setText(when {
                            failure is SavedSettingsUnreadable -> R.string.glasses_saved_read_failed
                            entered == null && failure !is SetupFailure -> R.string.glasses_saved_unreachable
                            else -> errorMessage(failure)
                        })
                    }
                )
            }
        }
    }

    private fun errorMessage(error: Throwable): Int = when ((error as? SetupFailure)?.issue) {
        SetupIssue.UNSUPPORTED -> R.string.glasses_unsupported
        SetupIssue.AUTHENTICATION -> R.string.glasses_auth_failed
        SetupIssue.REJECTED -> R.string.glasses_rejected
        SetupIssue.PASSWORD -> R.string.glasses_password_failed
        SetupIssue.NETWORK -> R.string.glasses_network_failed
        SetupIssue.TIMEOUT -> R.string.glasses_timeout
        null -> R.string.glasses_ble_failed
    }

    private fun busy(enabled: Boolean) {
        progress.visibility = if (enabled) View.VISIBLE else View.GONE
        for (view in arrayOf(search, ssid, password, setupCode, reveal, connect)) view.isEnabled = !enabled
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PERMISSIONS) {
            if (missingPermission()) showPermissionSettings() else beginSearch()
        }
    }

    @Deprecated("Platform Bluetooth enable callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_ENABLE && resultCode == RESULT_OK) beginSearch()
    }

    override fun onStop() {
        endSearch()
        if (active != null) {
            val connection = active
            active = null
            setupJob?.cancel(true)
            setupJob = null
            connection?.close()
            busy(false)
            status.setText(R.string.glasses_ble_failed)
        }
        super.onStop()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_NAME = "com.wasd.detection.glasses.NAME"
        const val EXTRA_RETURN_ON_CONNECTION = "com.wasd.detection.glasses.RETURN_ON_CONNECTION"
        private const val REQUEST_PERMISSIONS = 1
        private const val REQUEST_ENABLE = 2
        private val SETUP_CODE = Regex("[0-9a-f]{32}")
    }
}
