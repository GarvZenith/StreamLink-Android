package com.streamlink.android

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.streamlink.android.databinding.ActivityHostBinding
import com.streamlink.android.host.ScreenCaptureService
import com.streamlink.android.input.InputController
import com.streamlink.android.input.RemoteInputAccessibilityService
import com.streamlink.android.input.ShizukuInjector
import com.streamlink.android.signaling.SignalingClient
import com.streamlink.android.util.DeviceIdentity
import com.streamlink.android.webrtc.FileTransfer
import com.streamlink.android.webrtc.WebRtcClient
import com.streamlink.android.webrtc.WebRtcCore
import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack

class HostActivity : AppCompatActivity(), SignalingClient.Listener {

    private lateinit var binding: ActivityHostBinding
    private var signaling: SignalingClient? = null
    private var webRtcClient: WebRtcClient? = null
    private var inputController: InputController? = null
    private var localTrack: VideoTrack? = null
    private var activeViewerId: String? = null

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            ScreenCaptureService.onTrackReady = { track ->
                runOnUiThread {
                    localTrack = track
                    startSignaling()
                }
            }
            ScreenCaptureService.start(this, result.data!!)
        } else {
            Toast.makeText(this, "Screen capture permission required", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.init(this)
        WebRtcCore.init(applicationContext)
        binding = ActivityHostBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val displayMetrics = android.util.DisplayMetrics()
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(displayMetrics)
        inputController = InputController(displayMetrics.widthPixels, displayMetrics.heightPixels)
        ScreenCaptureService.onDisplayDimensionsChanged = { w, h ->
            inputController?.screenW = w
            inputController?.screenH = h
        }

        checkControlPermissions()

        binding.btnStopSharing.setOnClickListener {
            stopSharing()
            finish()
        }

        if (ScreenCaptureService.currentVideoTrack != null) {
            localTrack = ScreenCaptureService.currentVideoTrack
            startSignaling()
        } else {
            requestScreenCapturePermission()
        }
    }

    private fun checkControlPermissions() {
        val accActive = RemoteInputAccessibilityService.isRunning()
        val shizukuActive = ShizukuInjector.isAvailable()

        if (!accActive && !shizukuActive) {
            Toast.makeText(
                this,
                "Notice: Enable Accessibility Service in Settings so remote mouse clicks can control this phone!",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun requestScreenCapturePermission() {
        val projMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            projMgr.createScreenCaptureIntent(
                MediaProjectionConfig.createConfigForDefaultDisplay()
            )
        } else {
            projMgr.createScreenCaptureIntent()
        }
        captureLauncher.launch(intent)
    }

    private fun startSignaling() {
        binding.tvStatus.text = "Connecting to signaling server..."
        signaling = SignalingClient(this).apply { connect() }
    }

    private fun renderQr(roomId: String) {
        try {
            val payload = JSONObject()
                .put("app", "streamlink")
                .put("code", roomId)
                .put("name", Build.MODEL)
                .put("server", Config.SERVER_URL)
                .toString()
            val bmp: Bitmap = BarcodeEncoder().encodeBitmap(payload, BarcodeFormat.QR_CODE, 420, 420)
            binding.ivHostQr.setImageBitmap(bmp)
            binding.ivHostQr.visibility = View.VISIBLE
        } catch (_: Exception) {}
    }

    override fun onConnected() {
        val permanentCode = DeviceIdentity.getPermanentCode(this)
        runOnUiThread {
            binding.tvStatus.text = "Registering device room..."
            signaling?.registerFleet(
                fleetKey = Config.FLEET_KEY,
                deviceId = permanentCode,
                deviceName = Build.MODEL,
                platform = "android",
                role = "main",
                sharing = true,
                osVersion = "Android ${Build.VERSION.RELEASE}",
                capabilities = listOf("host", "viewer")
            )
            signaling?.createRoom("Android Host", Build.MODEL, permanentCode) { success, roomId ->
                runOnUiThread {
                    if (success && roomId != null) {
                        binding.tvCode.text = roomId
                        renderQr(roomId)
                        binding.tvStatus.text = "Waiting for remote viewer..."
                        binding.progressBar.visibility = View.GONE
                    } else {
                        binding.tvStatus.text = "Failed to register room"
                    }
                }
            }
        }
    }

    override fun onDisconnected() {
        runOnUiThread {
            binding.tvStatus.text = "Disconnected from server"
        }
    }

    override fun onConnectionError(error: String) {
        runOnUiThread {
            binding.tvStatus.text = "Waking/connecting to server... retrying"
        }
    }

    override fun onViewerConnected(viewerId: String, deviceType: String, quality: String) {
        activeViewerId = viewerId
        runOnUiThread {
            binding.tvStatus.text = "Viewer connected ($deviceType). Negotiating WebRTC..."
        }
        ScreenCaptureService.activeInstance?.applyQualityPreset(quality)
        Thread {
            val iceServers = WebRtcCore.loadIceServers()
            runOnUiThread {
                webRtcClient?.close()
                val client = WebRtcClient(
                    isHost = true,
                    remoteId = viewerId,
                    iceServers = iceServers,
                    signaling = signaling!!,
                    localVideoTrack = localTrack,
                    onRemoteVideoTrack = {},
                    onInputEvent = { json -> handleHostControlMessage(json) },
                    onFileChannel = { dc ->
                        FileTransfer(this, dc) { msg ->
                            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
                        }
                    },
                    onConnectionState = { state ->
                        runOnUiThread {
                            binding.tvStatus.text = "WebRTC Status: $state"
                        }
                    }
                )
                webRtcClient = client
                client.startAsHost(quality)
            }
        }.start()
    }

    private fun handleHostControlMessage(json: JSONObject) {
        when (json.optString("type")) {
            "clipboard" -> {
                val txt = json.optString("text")
                if (txt.isNotEmpty()) {
                    runOnUiThread {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("StreamLink", txt))
                    }
                }
            }
            "stream-options" -> {
                val maxFps = json.optInt("maxFps", 30)
                val q = if (maxFps <= 20) "low-latency" else "720p"
                ScreenCaptureService.activeInstance?.applyQualityPreset(q)
                webRtcClient?.setTargetQuality(q)
            }
            else -> inputController?.handle(json)
        }
    }

    override fun onQualityPreference(quality: String) {
        ScreenCaptureService.activeInstance?.applyQualityPreset(quality)
        webRtcClient?.setTargetQuality(quality)
    }

    override fun onRemoteOffer(senderId: String, sdp: SessionDescription) {}

    override fun onRemoteAnswer(senderId: String, sdp: SessionDescription) {
        webRtcClient?.onRemoteAnswer(sdp)
    }

    override fun onRemoteIce(senderId: String, candidate: IceCandidate) {
        webRtcClient?.onRemoteIce(candidate)
    }

    override fun onHostDisconnected(reason: String) {}

    override fun onViewerDisconnected(viewerId: String, reason: String) {
        if (viewerId == activeViewerId || activeViewerId == null) {
            runOnUiThread {
                binding.tvStatus.text = "Session ended by remote viewer. Waiting for connection..."
                webRtcClient?.close()
                webRtcClient = null
                activeViewerId = null
            }
        }
    }

    override fun onRelayInput(senderId: String, eventData: JSONObject) {
        handleHostControlMessage(eventData)
    }

    /** Pressing Back minimizes the app to background so screen sharing STAYS ALIVE. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        moveTaskToBack(true)
    }

    /** Explicitly stop screen capture and close connection when 'Stop Sharing' is clicked. */
    private fun stopSharing() {
        webRtcClient?.close()
        webRtcClient = null
        signaling?.stopHosting("HOST_STOPPED_SHARING")
        signaling?.disconnect()
        signaling = null
        ScreenCaptureService.stop(this)
        binding.tvStatus.text = "Sharing Stopped"
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val metrics = android.util.DisplayMetrics()
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        inputController?.screenW = metrics.widthPixels
        inputController?.screenH = metrics.heightPixels
    }

    override fun onDestroy() {
        super.onDestroy()
    }
}
