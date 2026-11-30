package com.wasd.viewer

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.wasd.viewer.databinding.ActivityMainBinding
import java.net.Inet4Address

class MainActivity : AppCompatActivity(), StreamController.Listener {
    private lateinit var binding: ActivityMainBinding
    private lateinit var controller: StreamController
    private var active = false
    private var stopped = false
    private var savedUri: Uri? = null

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && !stopped) controller.start()
        else if (!granted) binding.status.text = "영상 수신을 위해 로컬 네트워크 권한을 허용해 주세요."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        controller = StreamController(applicationContext, this)
        savedUri = savedInstanceState?.getString("savedUri")?.let(Uri::parse)
        binding.openVideo.isEnabled = savedUri != null
        binding.receiveButton.setOnClickListener {
            if (active) {
                binding.receiveButton.isEnabled = false
                binding.recordButton.isEnabled = false
                binding.status.text = "수신을 중지하고 녹화를 저장하고 있습니다."
                controller.stop()
            } else startReceiving()
        }
        binding.recordButton.setOnClickListener {
            controller.setRecording(!controller.recordingRequested)
            updateRecordButton()
        }
        binding.openVideo.setOnClickListener {
            savedUri?.let { uri ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (_: android.content.ActivityNotFoundException) {
                    Toast.makeText(this, "동영상을 재생할 앱이 없습니다. 갤러리에서 확인해 주세요.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        stopped = false
        showWifiAddress()
    }

    private fun startReceiving() {
        showWifiAddress()
        if (Build.VERSION.SDK_INT >= 37 &&
            checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        } else controller.start()
    }

    private fun showWifiAddress() {
        val manager = getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val addresses = manager.allNetworks.filter { network ->
            manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }.flatMap { network ->
            manager.getLinkProperties(network)?.linkAddresses.orEmpty()
                .map { it.address }.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
        }.distinct()
        binding.ipAddress.text = if (addresses.isEmpty()) "Wi-Fi 연결 후 휴대폰 IPv4 주소를 확인해 주세요."
        else "휴대폰 IP: " + addresses.joinToString() + "  ·  UDP 5000"
    }

    override fun onStop() {
        stopped = true
        if (active) {
            binding.receiveButton.isEnabled = false
            binding.recordButton.isEnabled = false
        }
        controller.stop()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        savedUri?.let { outState.putString("savedUri", it.toString()) }
        super.onSaveInstanceState(outState)
    }

    override fun onState(active: Boolean, recording: Boolean) {
        if (isDestroyed) return
        this.active = active
        binding.receiveButton.isEnabled = true
        binding.receiveButton.text = if (active) "수신 중지" else "수신 시작"
        updateRecordButton()
        if (active && !stopped) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun updateRecordButton() {
        val requested = controller.recordingRequested
        binding.recordButton.isEnabled = active && !stopped && !controller.savingRecording
        binding.recordButton.text = if (requested) "녹화 중지" else "녹화 시작"
        binding.recordingIndicator.visibility = if (requested) View.VISIBLE else View.INVISIBLE
    }

    override fun onStatus(message: String) {
        if (!isDestroyed) binding.status.text = message
    }

    override fun onPreview(bitmap: Bitmap) {
        if (!isDestroyed && !stopped) binding.preview.setImageBitmap(bitmap)
    }

    override fun onStats(message: String) {
        if (!isDestroyed) binding.stats.text = message
    }

    override fun onSaved(uri: Uri) {
        if (isDestroyed) return
        savedUri = uri
        binding.openVideo.isEnabled = true
        binding.status.text = "MP4 영상을 저장했습니다."
        binding.saveLocation.text = "저장 완료 · Movies/WasdViewer"
        Toast.makeText(this, "MP4 영상을 저장했습니다.", Toast.LENGTH_SHORT).show()
    }
}
