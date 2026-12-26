package com.streamlink.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.streamlink.android.databinding.ActivityMainBinding
import com.streamlink.android.input.RemoteInputAccessibilityService
import com.streamlink.android.input.ShizukuInjector
import com.streamlink.android.signaling.SignalingClient
import com.streamlink.android.updater.AutoUpdater
import com.streamlink.android.util.DeviceIdentity
import com.streamlink.android.util.PairedDevice
import com.streamlink.android.util.PairedDevicesStore
import com.streamlink.android.webrtc.WebRtcCore
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.SessionDescription

class MainActivity : AppCompatActivity(), SignalingClient.Listener {

    private lateinit var binding: ActivityMainBinding
    private var fleetSignaling: SignalingClient? = null
    private var myCode: String = ""
    private var pendingFleetDeviceId: String? = null
    private var pendingFleetDeviceName: String? = null

    private val qrLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@registerForActivityResult
        val info = PairedDevicesStore.parseQrPayload(raw)
        if (info == null) {
            Toast.makeText(this, "Invalid StreamLink QR code", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        val qrSrv = info.serverUrl
        val isLocalhost = qrSrv != null && (qrSrv.contains("://localhost") || qrSrv.contains("://127.0.0.1"))
        if (!qrSrv.isNullOrEmpty() && !isLocalhost) {
            Config.setServerUrl(this, qrSrv)
            WebRtcCore.invalidateCache()
            WebRtcCore.preloadIceServers()
            binding.tvActiveServer.text = "Server: ${Config.SERVER_URL} • v${BuildConfig.VERSION_NAME} (#${BuildConfig.VERSION_CODE})"
        }
        PairedDevicesStore.saveDevice(
            this,
            PairedDevice(info.code, info.name, "Paired", Config.SERVER_URL)
        )
        renderPairedDevices()
        openViewer(info.code, info.name)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.init(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WebRtcCore.init(applicationContext)
        AutoUpdater.checkForUpdate(this)

        val code = DeviceIdentity.getPermanentCode(this)
        myCode = code
        binding.tvPermanentCode.text = code
        binding.tvActiveServer.text = "Server: ${Config.SERVER_URL} • v${BuildConfig.VERSION_NAME} (#${BuildConfig.VERSION_CODE})"
        binding.tvFleetStatus.text = "Fleet: ${Config.FLEET_KEY} • Connecting..."

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        binding.btnStartHost.setOnClickListener {
            startActivity(Intent(this, HostActivity::class.java))
        }

        binding.btnConnectViewer.setOnClickListener {
            val roomCodeInput = binding.etRoomCode.text.toString().trim()
            if (roomCodeInput.length != 6 || !roomCodeInput.all { it.isDigit() }) {
                Toast.makeText(this, "Enter valid 6-digit code", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            openViewer(roomCodeInput, "Remote Device")
        }

        binding.btnScanQr.setOnClickListener {
            val opts = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Point camera at StreamLink Host QR Code")
                setBeepEnabled(false)
                setOrientationLocked(false)
            }
            qrLauncher.launch(opts)
        }

        binding.btnShowMyQr.setOnClickListener {
            showMyQrDialog(code)
        }

        binding.btnServerSettings.setOnClickListener {
            showServerDialog()
        }

        binding.btnFleetKey.setOnClickListener {
            showFleetKeyDialog()
        }

        binding.btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnAccHelp.setOnClickListener {
            showAccessibilityUnlockDialog()
        }

        binding.btnShizuku.setOnClickListener {
            if (ShizukuInjector.canRequest()) {
                ShizukuInjector.requestPermission()
            } else {
                Toast.makeText(this, "Shizuku app is not running or not supported", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openViewer(code: String, name: String) {
        val intent = Intent(this, ViewerActivity::class.java).apply {
            putExtra(ViewerActivity.EXTRA_ROOM_CODE, code)
            putExtra(ViewerActivity.EXTRA_DEVICE_NAME, name)
        }
        startActivity(intent)
    }

    private fun showMyQrDialog(code: String) {
        val payload = JSONObject()
            .put("app", "streamlink")
            .put("code", code)
            .put("name", Build.MODEL)
            .put("server", Config.SERVER_URL)
            .toString()
        val iv = ImageView(this).apply {
            setPadding(36, 36, 36, 20)
            setBackgroundColor(Color.WHITE)
            try {
                setImageBitmap(BarcodeEncoder().encodeBitmap(payload, BarcodeFormat.QR_CODE, 540, 540))
            } catch (_: Exception) {}
        }
        AlertDialog.Builder(this)
            .setTitle("Device Pairing QR ($code)")
            .setView(iv)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showServerDialog() {
        val input = EditText(this).apply {
            setText(Config.SERVER_URL)
            setSelectAllOnFocus(true)
            hint = "https://streamlink-server.onrender.com or http://localhost:3000"
        }
        AlertDialog.Builder(this)
            .setTitle("Signaling Server URL")
            .setMessage("Use Cloud Render URL or local Wi-Fi URL (http://LAN_IP:3000) for ultra-low latency:")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val saved = Config.setServerUrl(this, input.text.toString())
                WebRtcCore.invalidateCache()
                WebRtcCore.preloadIceServers()
                binding.tvActiveServer.text = "Server: $saved • v${BuildConfig.VERSION_NAME} (#${BuildConfig.VERSION_CODE})"
                reconnectFleetPresence()
                Toast.makeText(this, "Server set to $saved", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Reset Cloud") { _, _ ->
                val saved = Config.setServerUrl(this, Config.DEFAULT_SERVER_URL)
                WebRtcCore.invalidateCache()
                WebRtcCore.preloadIceServers()
                binding.tvActiveServer.text = "Server: $saved • v${BuildConfig.VERSION_NAME} (#${BuildConfig.VERSION_CODE})"
                reconnectFleetPresence()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showFleetKeyDialog() {
        val input = EditText(this).apply {
            setText(Config.FLEET_KEY)
            setSelectAllOnFocus(true)
            hint = "STREAMLINK-HOME"
        }
        AlertDialog.Builder(this)
            .setTitle("Shared Fleet Key")
            .setMessage("Use the exact same Fleet Key across your Windows PC, 2nd Laptop, and Android phones to auto-detect all devices:")
            .setView(input)
            .setPositiveButton("Save & Sync") { _, _ ->
                val fk = Config.setFleetKey(this, input.text.toString())
                binding.tvFleetStatus.text = "Fleet: $fk • Syncing..."
                reconnectFleetPresence()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAccessibilityUnlockDialog() {
        AlertDialog.Builder(this)
            .setTitle("Unlock Grayed Accessibility Setting")
            .setMessage(
                "On Android 13/14/15 (ColorOS/Realme/Oppo):\n\n" +
                    "1. Open Accessibility -> Downloaded apps -> tap grayed-out StreamLink once and tap OK on the 'Restricted setting' popup.\n" +
                    "2. Tap 'Open App Info' below -> tap 3 dots (top-right) OR scroll to bottom -> 'Allow restricted settings'.\n" +
                    "3. Return to Accessibility and switch StreamLink ON."
            )
            .setPositiveButton("Open App Info") { _, _ ->
                val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
                startActivity(i)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun renderPairedDevices() {
        val list = PairedDevicesStore.getDevices(this)
        val container = binding.llPairedDevices
        container.removeAllViews()
        if (list.isEmpty()) {
            binding.layoutPairedSection.visibility = View.GONE
            return
        }
        binding.layoutPairedSection.visibility = View.VISIBLE
        for (d in list) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(24, 16, 16, 16)
                setBackgroundColor(Color.parseColor("#0F172A"))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 10 }
                layoutParams = lp
            }
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvName = TextView(this).apply {
                text = "${d.name} (${d.code})"
                setTextColor(Color.WHITE)
                textSize = 14f
            }
            val tvSub = TextView(this).apply {
                text = d.deviceType
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 11f
            }
            infoCol.addView(tvName)
            infoCol.addView(tvSub)

            val btnConnect = MaterialButton(this).apply {
                text = "Connect"
                isAllCaps = false
                textSize = 12f
                setOnClickListener {
                    // Always connect using the active Config.SERVER_URL (never silently revert to an old saved URL)
                    PairedDevicesStore.saveDevice(
                        this@MainActivity,
                        PairedDevice(d.code, d.name, d.deviceType, Config.SERVER_URL)
                    )
                    openViewer(d.code, d.name)
                }
            }
            val btnRemove = MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = "X"
                textSize = 12f
                setTextColor(Color.parseColor("#EF4444"))
                val lp = LinearLayout.LayoutParams(110, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = 8
                }
                layoutParams = lp
                setOnClickListener {
                    PairedDevicesStore.removeDevice(this@MainActivity, d.code)
                    renderPairedDevices()
                }
            }

            row.addView(infoCol)
            row.addView(btnConnect)
            row.addView(btnRemove)
            container.addView(row)
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatuses()
        renderPairedDevices()
        reconnectFleetPresence()
    }

    override fun onPause() {
        fleetSignaling?.disconnect()
        fleetSignaling = null
        super.onPause()
    }

    private fun reconnectFleetPresence() {
        fleetSignaling?.disconnect()
        binding.tvFleetStatus.text = "Fleet: ${Config.FLEET_KEY} • Connecting..."
        fleetSignaling = SignalingClient(this).apply { connect() }
    }

    override fun onConnected() {
        runOnUiThread {
            binding.tvFleetStatus.text = "Fleet: ${Config.FLEET_KEY} • Online"
            fleetSignaling?.registerFleet(
                fleetKey = Config.FLEET_KEY,
                deviceId = myCode,
                deviceName = Build.MODEL,
                platform = "android",
                role = "main",
                sharing = false,
                osVersion = "Android ${Build.VERSION.RELEASE}",
                capabilities = listOf("host", "viewer")
            ) { arr ->
                if (arr != null) runOnUiThread { renderFleetDevices(arr) }
            }
        }
    }

    override fun onDisconnected() {
        runOnUiThread { binding.tvFleetStatus.text = "Fleet: ${Config.FLEET_KEY} • Reconnecting..." }
    }

    override fun onConnectionError(error: String) {
        runOnUiThread { binding.tvFleetStatus.text = "Fleet: ${Config.FLEET_KEY} • Waking server..." }
    }

    override fun onFleetDevices(devices: JSONArray) {
        runOnUiThread { renderFleetDevices(devices) }
    }

    override fun onFleetRoomReady(deviceId: String, roomId: String) {
        if (deviceId == pendingFleetDeviceId || roomId == pendingFleetDeviceId) {
            val name = pendingFleetDeviceName ?: "Remote Device"
            pendingFleetDeviceId = null
            pendingFleetDeviceName = null
            runOnUiThread { openViewer(roomId, name) }
        }
    }

    override fun onViewerConnected(viewerId: String, deviceType: String, quality: String) {}
    override fun onRemoteOffer(senderId: String, sdp: SessionDescription) {}
    override fun onRemoteAnswer(senderId: String, sdp: SessionDescription) {}
    override fun onRemoteIce(senderId: String, candidate: IceCandidate) {}
    override fun onHostDisconnected(reason: String) {}
    override fun onViewerDisconnected(viewerId: String, reason: String) {}
    override fun onRelayInput(senderId: String, eventData: JSONObject) {}

    private fun renderFleetDevices(arr: JSONArray) {
        val container = binding.llFleetDevices
        container.removeAllViews()
        var shown = 0
        for (i in 0 until arr.length()) {
            val d = arr.optJSONObject(i) ?: continue
            val devId = d.optString("deviceId")
            if (devId.isEmpty() || devId == myCode) continue
            shown++
            val name = d.optString("deviceName", "Device")
            val platform = d.optString("platform", "unknown")
            val role = d.optString("role", "main")
            val online = d.optBoolean("online", false)
            val sharing = d.optBoolean("sharing", false)
            val targetRoom = d.optString("roomId", devId)

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(24, 16, 16, 16)
                setBackgroundColor(Color.parseColor("#0F172A"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 10 }
            }
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val badgeRole = when (role) {
                "service" -> "Windows Service"
                "agent" -> "Android Bg Agent"
                else -> if (platform == "windows") "Windows PC" else "Android Phone"
            }
            val statusWord = if (!online) "Offline" else if (sharing) "Online • Live" else "Online • Standby"
            infoCol.addView(TextView(this).apply {
                text = name
                setTextColor(Color.WHITE)
                textSize = 14f
            })
            infoCol.addView(TextView(this).apply {
                text = "$badgeRole • $statusWord ($devId)"
                setTextColor(Color.parseColor(if (online) "#22C55E" else "#94A3B8"))
                textSize = 11f
            })
            val btn = MaterialButton(this).apply {
                text = if (online) "Access" else "Offline"
                isAllCaps = false
                isEnabled = online
                textSize = 12f
                setOnClickListener {
                    if (sharing && targetRoom.length == 6) {
                        openViewer(targetRoom, name)
                    } else {
                        pendingFleetDeviceId = devId
                        pendingFleetDeviceName = name
                        Toast.makeText(this@MainActivity, "Waking $name...", Toast.LENGTH_SHORT).show()
                        fleetSignaling?.requestFleetShare(Config.FLEET_KEY, devId, Build.MODEL) { ok, rId, already ->
                            if (!ok) {
                                pendingFleetDeviceId = null
                                runOnUiThread { Toast.makeText(this@MainActivity, "$name is offline", Toast.LENGTH_SHORT).show() }
                            } else if (already && !rId.isNullOrEmpty()) {
                                pendingFleetDeviceId = null
                                runOnUiThread { openViewer(rId, name) }
                            }
                        }
                    }
                }
            }
            row.addView(infoCol)
            row.addView(btn)
            container.addView(row)
        }
        if (shown == 0) {
            container.addView(TextView(this).apply {
                text = "No other devices on Fleet ${Config.FLEET_KEY} yet. Run StreamLink on your PC, 2nd laptop, or dead-screen phone with the same Fleet Key."
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12f
            })
        }
    }

    private fun updatePermissionStatuses() {
        val accRunning = RemoteInputAccessibilityService.isRunning()
        binding.tvAccessibilityStatus.text = if (accRunning) {
            "Accessibility Service: Enabled (Active)"
        } else {
            "Accessibility Service: Disabled"
        }

        val shizukuAvailable = ShizukuInjector.isAvailable()
        binding.tvShizukuStatus.text = if (shizukuAvailable) {
            "Shizuku (Full Control): Granted & Active"
        } else {
            "Shizuku (Full Control): Not Granted"
        }
    }
}
