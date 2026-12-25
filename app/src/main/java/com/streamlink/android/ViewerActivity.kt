package com.streamlink.android

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.streamlink.android.databinding.ActivityViewerBinding
import com.streamlink.android.input.CoordinateMapper
import com.streamlink.android.signaling.SignalingClient
import com.streamlink.android.util.PairedDevice
import com.streamlink.android.util.PairedDevicesStore
import com.streamlink.android.webrtc.FileTransfer
import com.streamlink.android.webrtc.VideoStatsSnapshot
import com.streamlink.android.webrtc.WebRtcClient
import com.streamlink.android.webrtc.WebRtcCore
import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.RendererCommon
import org.webrtc.SessionDescription
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.hypot

class ViewerActivity : AppCompatActivity(), SignalingClient.Listener {

    private lateinit var binding: ActivityViewerBinding
    private var signaling: SignalingClient? = null
    private var webRtcClient: WebRtcClient? = null
    private var fileTransfer: FileTransfer? = null

    private var roomCode: String = ""
    private var remoteDeviceName: String = "Remote Device"
    private var hostId: String? = null

    private val mapper = CoordinateMapper()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isTouchpadMode = true
    private var isFirstFrameRendered = false
    private var isRelativeMouseMode = false
    private var isToolbarPinned = false
    private var isFullscreen = false
    private var isDarkTheme = true
    private var sendSystemKeys = true
    private var syncClipboard = true
    private var volUpMapCopy = false
    private var volDownMapPaste = false
    private var touchpadSensitivity = 1.35f
    private var tapToClickEnabled = true
    private var twoFingerRightClickEnabled = true

    private var selectedCodec = "Auto"
    private var selectedMaxFps = 30
    private var highQualityColor = false

    private var displayList = mutableListOf("Display 1 (1920x1080)")
    private var isUpdatingDisplaysSpinner = false
    private var lastSyncedRemoteClip = ""
    private var lastStatsSnapshot = VideoStatsSnapshot()
    private var isStatsPolling = false

    private val statsRunnable = object : Runnable {
        override fun run() {
            if (!isStatsPolling) return
            webRtcClient?.getConnectionStats { snap ->
                runOnUiThread {
                    lastStatsSnapshot = snap
                    if (snap.width > 0 && snap.height > 0) {
                        mapper.updateVideoSize(snap.width.toFloat(), snap.height.toFloat())
                    }
                    binding.statsOverlay.pushStats(snap)
                }
            }
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val ft = fileTransfer
        if (ft == null) {
            Toast.makeText(this, "File channel not ready yet", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        thread {
            try {
                val name = resolveFileName(uri) ?: "upload.bin"
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@thread
                ft.sendFile(name, bytes)
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Upload failed: ${e.message}", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (!syncClipboard) return@OnPrimaryClipChangedListener
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val txt = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: return@OnPrimaryClipChangedListener
        if (txt.isNotEmpty() && txt != lastSyncedRemoteClip) {
            lastSyncedRemoteClip = txt
            webRtcClient?.sendClipboard(txt)
        }
    }

    companion object {
        const val EXTRA_ROOM_CODE = "extra_room_code"
        const val EXTRA_DEVICE_NAME = "extra_device_name"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.init(this)
        WebRtcCore.init(applicationContext)
        binding = ActivityViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        roomCode = intent.getStringExtra(EXTRA_ROOM_CODE) ?: ""
        remoteDeviceName = intent.getStringExtra(EXTRA_DEVICE_NAME) ?: "Remote Device"
        if (roomCode.isEmpty()) {
            Toast.makeText(this, "Room code missing", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        initRenderer()
        initTouchController()
        initToolbar()
        initSendTextBar()
        initOptionsDrawer()

        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.addPrimaryClipChangedListener(clipListener)

        binding.tvViewerStatus.text = "Connecting to server..."
        signaling = SignalingClient(this).apply { connect() }
    }

    private fun initRenderer() {
        binding.surfaceView.init(
            WebRtcCore.eglBase.eglBaseContext,
            object : RendererCommon.RendererEvents {
                override fun onFirstFrameRendered() {
                    runOnUiThread {
                        isFirstFrameRendered = true
                        binding.tvViewerStatus.visibility = View.GONE
                        binding.viewerProgressBar.visibility = View.GONE
                        updateVirtualCursorView()
                    }
                }

                override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) {
                    val effW = if (rotation == 90 || rotation == 270) videoHeight else videoWidth
                    val effH = if (rotation == 90 || rotation == 270) videoWidth else videoHeight
                    runOnUiThread {
                        mapper.updateVideoSize(effW.toFloat(), effH.toFloat())
                        binding.surfaceView.requestLayout()
                        updateVirtualCursorView()
                    }
                }
            }
        )
        applyScaleToFitMode(true)
        binding.surfaceView.setEnableHardwareScaler(true)

        binding.touchOverlay.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            mapper.updateViewSize((right - left).toFloat(), (bottom - top).toFloat())
            updateVirtualCursorView()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun initTouchController() {
        var activeModeTouchpad = isTouchpadMode
        var lastX = 0f
        var lastY = 0f
        var downX = 0f
        var downY = 0f
        var downTime = 0L
        var moved = false
        var maxPointers = 1
        var isDragging = false
        var lastTapUpTime = 0L
        var lastMoveEmitTime = 0L
        var twoFingerLastX = 0f
        var twoFingerLastY = 0f
        var twoFingerPrevSpan = 0f
        var isMultiTouch = false
        var directDownSent = false

        fun spanOf(e: MotionEvent): Float {
            if (e.pointerCount < 2) return 0f
            return hypot((e.getX(1) - e.getX(0)).toDouble(), (e.getY(1) - e.getY(0)).toDouble()).toFloat()
        }

        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val prev = mapper.zoomScale
                    mapper.zoomScale = (prev * detector.scaleFactor).coerceIn(1f, 4f)
                    if (mapper.zoomScale <= 1.02f) {
                        mapper.zoomScale = 1f
                        mapper.panX = 0f
                        mapper.panY = 0f
                    } else {
                        clampPanOffsets()
                    }
                    applySurfaceTransform()
                    return true
                }
            }
        )

        binding.touchOverlay.setOnTouchListener { v, event ->
            mapper.updateViewSize(v.width.toFloat(), v.height.toFloat())
            scaleDetector.onTouchEvent(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activeModeTouchpad = isTouchpadMode
                    downX = event.x
                    downY = event.y
                    lastX = event.x
                    lastY = event.y
                    downTime = System.currentTimeMillis()
                    moved = false
                    maxPointers = 1
                    isMultiTouch = false
                    directDownSent = false

                    if (activeModeTouchpad) {
                        if (System.currentTimeMillis() - lastTapUpTime < 260L) {
                            isDragging = true
                            webRtcClient?.sendInput(
                                JSONObject()
                                    .put("type", "mousedown")
                                    .put("xPercent", mapper.cursorXPercent.toDouble())
                                    .put("yPercent", mapper.cursorYPercent.toDouble())
                                    .put("button", "left")
                            )
                        }
                    } else {
                        val (xp, yp) = mapper.mapDirectTouch(event.x, event.y)
                        directDownSent = true
                        webRtcClient?.sendInput(
                            JSONObject()
                                .put("type", "mousedown")
                                .put("xPercent", xp.toDouble())
                                .put("yPercent", yp.toDouble())
                                .put("button", "left")
                        )
                    }
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    maxPointers = maxOf(maxPointers, event.pointerCount)
                    if (event.pointerCount >= 2) {
                        isMultiTouch = true
                        // Cancel any direct-touch single-finger press so 2-finger zoom/scroll doesn't drag remote UI
                        if (!activeModeTouchpad && directDownSent) {
                            directDownSent = false
                            val (xp, yp) = mapper.mapDirectTouch(event.getX(0), event.getY(0))
                            webRtcClient?.sendInput(
                                JSONObject()
                                    .put("type", "mouseup")
                                    .put("xPercent", xp.toDouble())
                                    .put("yPercent", yp.toDouble())
                                    .put("button", "left")
                            )
                        }
                        twoFingerLastX = (event.getX(0) + event.getX(1)) / 2f
                        twoFingerLastY = (event.getY(0) + event.getY(1)) / 2f
                        twoFingerPrevSpan = spanOf(event)
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    maxPointers = maxOf(maxPointers, event.pointerCount)
                    if (event.pointerCount >= 2) {
                        val midX = (event.getX(0) + event.getX(1)) / 2f
                        val midY = (event.getY(0) + event.getY(1)) / 2f
                        val curSpan = spanOf(event)
                        val dx = midX - twoFingerLastX
                        val dy = midY - twoFingerLastY
                        val spanDelta = abs(curSpan - twoFingerPrevSpan)
                        twoFingerLastX = midX
                        twoFingerLastY = midY
                        twoFingerPrevSpan = curSpan
                        moved = true

                        if (mapper.zoomScale > 1.02f && spanDelta < 14f) {
                            // Pan zoomed viewport when 2 fingers drag while zoomed in, AND still scroll if user wants unzoomed scroll
                            mapper.panX += dx
                            mapper.panY += dy
                            clampPanOffsets()
                            applySurfaceTransform()
                        }
                        if (spanDelta < 14f && (abs(dy) > 4f || abs(dx) > 4f)) {
                            webRtcClient?.sendInput(
                                JSONObject()
                                    .put("type", "scroll")
                                    .put("deltaY", (-dy * 3.0).toDouble())
                                    .put("deltaX", (-dx * 2.0).toDouble())
                            )
                        }
                        return@setOnTouchListener true
                    }

                    if (isMultiTouch || scaleDetector.isInProgress) return@setOnTouchListener true

                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    lastX = event.x
                    lastY = event.y
                    if (hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()) > 12.0) {
                        moved = true
                    }

                    val now = System.currentTimeMillis()
                    if (activeModeTouchpad) {
                        if (isRelativeMouseMode) {
                            if (now - lastMoveEmitTime >= 16L) {
                                lastMoveEmitTime = now
                                webRtcClient?.sendInput(
                                    JSONObject()
                                        .put("type", "mousemove_rel")
                                        .put("dx", (dx * touchpadSensitivity).toDouble())
                                        .put("dy", (dy * touchpadSensitivity).toDouble())
                                        .put("raw", true)
                                )
                            }
                        } else {
                            val (cx, cy) = mapper.applyTouchpadDelta(dx, dy, touchpadSensitivity)
                            updateVirtualCursorView()
                            if (now - lastMoveEmitTime >= 16L) {
                                lastMoveEmitTime = now
                                webRtcClient?.sendInput(
                                    JSONObject()
                                        .put("type", "mousemove")
                                        .put("xPercent", cx.toDouble())
                                        .put("yPercent", cy.toDouble())
                                )
                            }
                        }
                    } else if (now - lastMoveEmitTime >= 20L) {
                        lastMoveEmitTime = now
                        val (xp, yp) = mapper.mapDirectTouch(event.x, event.y)
                        webRtcClient?.sendInput(
                            JSONObject()
                                .put("type", "mousemove")
                                .put("xPercent", xp.toDouble())
                                .put("yPercent", yp.toDouble())
                        )
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val elapsed = System.currentTimeMillis() - downTime
                    if (activeModeTouchpad) {
                        if (isDragging) {
                            isDragging = false
                            webRtcClient?.sendInput(
                                JSONObject()
                                    .put("type", "mouseup")
                                    .put("xPercent", mapper.cursorXPercent.toDouble())
                                    .put("yPercent", mapper.cursorYPercent.toDouble())
                                    .put("button", "left")
                            )
                        } else if (!moved && elapsed < 300L) {
                            if (maxPointers >= 2 && twoFingerRightClickEnabled) {
                                webRtcClient?.sendInput(
                                    JSONObject()
                                        .put("type", "click")
                                        .put("xPercent", mapper.cursorXPercent.toDouble())
                                        .put("yPercent", mapper.cursorYPercent.toDouble())
                                        .put("button", "right")
                                )
                            } else if (tapToClickEnabled) {
                                lastTapUpTime = System.currentTimeMillis()
                                webRtcClient?.sendInput(
                                    JSONObject()
                                        .put("type", "click")
                                        .put("xPercent", mapper.cursorXPercent.toDouble())
                                        .put("yPercent", mapper.cursorYPercent.toDouble())
                                        .put("button", "left")
                                )
                            }
                        }
                    } else if (directDownSent) {
                        directDownSent = false
                        val (xp, yp) = mapper.mapDirectTouch(event.x, event.y)
                        webRtcClient?.sendInput(
                            JSONObject()
                                .put("type", "mouseup")
                                .put("xPercent", xp.toDouble())
                                .put("yPercent", yp.toDouble())
                                .put("button", "left")
                        )
                    }
                }
            }
            true
        }
        updateVirtualCursorView()
    }

    private fun applyScaleToFitMode(scaleToFit: Boolean) {
        mapper.scaleToFit = scaleToFit
        val lp = FrameLayout.LayoutParams(
            if (scaleToFit) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT,
            if (scaleToFit) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        )
        binding.surfaceView.layoutParams = lp
        binding.surfaceView.setScalingType(
            if (scaleToFit) RendererCommon.ScalingType.SCALE_ASPECT_FIT
            else RendererCommon.ScalingType.SCALE_ASPECT_FILL
        )
        binding.surfaceView.requestLayout()
        updateVirtualCursorView()
    }

    private fun updateVirtualCursorView() {
        if (!isFirstFrameRendered || !isTouchpadMode || isRelativeMouseMode) {
            binding.virtualCursor.visibility = View.GONE
            return
        }
        binding.virtualCursor.visibility = View.VISIBLE
        val (vx, vy) = mapper.getCursorViewPosition()
        binding.virtualCursor.translationX = vx
        binding.virtualCursor.translationY = vy
    }

    private fun clampPanOffsets() {
        val maxPanX = maxOf(0f, binding.surfaceView.width * (mapper.zoomScale - 1f) / 2f)
        val maxPanY = maxOf(0f, binding.surfaceView.height * (mapper.zoomScale - 1f) / 2f)
        mapper.panX = mapper.panX.coerceIn(-maxPanX, maxPanX)
        mapper.panY = mapper.panY.coerceIn(-maxPanY, maxPanY)
    }

    private fun applySurfaceTransform() {
        if (binding.surfaceView.width > 0 && binding.surfaceView.height > 0) {
            binding.surfaceView.pivotX = binding.surfaceView.width / 2f
            binding.surfaceView.pivotY = binding.surfaceView.height / 2f
        }
        binding.surfaceView.scaleX = mapper.zoomScale
        binding.surfaceView.scaleY = mapper.zoomScale
        binding.surfaceView.translationX = mapper.panX
        binding.surfaceView.translationY = mapper.panY
        updateVirtualCursorView()
    }

    private fun initToolbar() {
        binding.btnToolbarToggleHandle.setOnClickListener {
            val showing = binding.topToolbar.visibility == View.VISIBLE
            binding.topToolbar.visibility = if (showing) View.GONE else View.VISIBLE
            binding.btnToolbarToggleHandle.text = if (showing) "v" else "^"
        }

        binding.btnToolFullscreen.setOnClickListener { toggleFullscreen() }

        binding.btnToolKeyboard.setOnClickListener {
            val currentlyVisible = binding.sendTextBar.visibility == View.VISIBLE
            if (!currentlyVisible) {
                binding.sendTextBar.visibility = View.VISIBLE
                binding.drawerInclude.chkOnScreenInput.isChecked = true
            }
            focusSendTextKeyboard()
        }

        binding.btnToolTouchMode.setOnClickListener {
            isTouchpadMode = !isTouchpadMode
            updateVirtualCursorView()
            binding.btnToolTouchMode.setColorFilter(
                if (isTouchpadMode) Color.parseColor("#8AB4F8") else Color.WHITE
            )
            Toast.makeText(
                this,
                if (isTouchpadMode) "Touchpad Mode (Move cursor, 2-finger scroll/right-click)" else "Direct Touch Mode",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnToolPin.setOnClickListener {
            isToolbarPinned = !isToolbarPinned
            binding.btnToolPin.setColorFilter(
                if (isToolbarPinned) Color.parseColor("#8AB4F8") else Color.WHITE
            )
            Toast.makeText(this, if (isToolbarPinned) "Toolbar pinned" else "Toolbar unpinned", Toast.LENGTH_SHORT).show()
        }

        binding.btnToolMore.setOnClickListener {
            binding.viewerDrawerLayout.openDrawer(GravityCompat.END)
        }
    }

    private fun focusSendTextKeyboard() {
        binding.etSendText.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(binding.etSendText, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun initSendTextBar() {
        binding.btnBarKeyboard.setOnClickListener { focusSendTextKeyboard() }
        binding.btnBarBackspace.setOnClickListener {
            webRtcClient?.sendInput(JSONObject().put("type", "keydown").put("code", "Backspace").put("key", "Backspace").put("autoRelease", true))
        }
        binding.btnBarEnter.setOnClickListener {
            val remaining = binding.etSendText.text?.toString() ?: ""
            if (remaining.isNotEmpty()) {
                webRtcClient?.sendText(remaining)
                binding.etSendText.setText("")
            }
            webRtcClient?.sendInput(JSONObject().put("type", "keydown").put("code", "Enter").put("key", "Enter").put("autoRelease", true))
        }

        binding.etSendText.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD

        var suppressWatch = false
        binding.etSendText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressWatch || s.isNullOrEmpty()) return
                val textToSend = s.toString()
                suppressWatch = true
                s.clear()
                suppressWatch = false
                webRtcClient?.sendText(textToSend)
            }
        })

        binding.etSendText.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                webRtcClient?.sendInput(JSONObject().put("type", "keydown").put("code", "Enter").put("key", "Enter").put("autoRelease", true))
                true
            } else false
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (binding.viewerDrawerLayout.isDrawerOpen(GravityCompat.END)) {
                binding.viewerDrawerLayout.closeDrawer(GravityCompat.END)
                return true
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DEL && binding.etSendText.text.isNullOrEmpty()) {
            webRtcClient?.sendInput(JSONObject().put("type", "keydown").put("code", "Backspace").put("key", "Backspace").put("autoRelease", true))
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && volUpMapCopy && event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            webRtcClient?.sendKeyCombo(listOf("ControlLeft", "KeyC"))
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && volDownMapPaste && event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            webRtcClient?.sendKeyCombo(listOf("ControlLeft", "KeyV"))
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun initOptionsDrawer() {
        val d = binding.drawerInclude

        d.btnDrawerClose.setOnClickListener { binding.viewerDrawerLayout.closeDrawer(GravityCompat.END) }
        d.btnDrawerDisconnect.setOnClickListener { disconnectIntentionally() }
        d.btnDrawerFullscreen.setOnClickListener {
            binding.viewerDrawerLayout.closeDrawer(GravityCompat.END)
            toggleFullscreen()
        }

        // Collapsible Section Headers
        wireCollapsible(d.hdrSessionOptions, d.secSessionOptions, d.arrowSessionOptions)
        wireCollapsible(d.hdrVideo, d.secVideo, d.arrowVideo)
        wireCollapsible(d.hdrInputControls, d.secInputControls, d.arrowInputControls)
        wireCollapsible(d.hdrDisplays, d.secDisplays, d.arrowDisplays)
        wireCollapsible(d.hdrDataTransfer, d.secDataTransfer, d.arrowDataTransfer)

        // Session options
        d.chkScaleToFit.setOnCheckedChangeListener { _, isChecked ->
            applyScaleToFitMode(isChecked)
        }
        d.chkHighDpi.setOnCheckedChangeListener { _, isChecked ->
            webRtcClient?.sendInput(JSONObject().put("type", "stream-options").put("highDpi", isChecked).put("maxFps", selectedMaxFps).put("codec", selectedCodec))
        }
        d.chkResizeToFit.setOnCheckedChangeListener { _, isChecked ->
            webRtcClient?.sendInput(
                JSONObject()
                    .put("type", "stream-options")
                    .put("resizeToFit", isChecked)
                    .put("viewportW", binding.touchOverlay.width)
                    .put("viewportH", binding.touchOverlay.height)
            )
        }

        // Video dropdowns & checkboxes
        val codecs = listOf("Auto", "VP8", "VP9", "H264", "AV1")
        d.spVideoCodec.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, codecs)
        d.spVideoCodec.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                selectedCodec = codecs[pos]
                webRtcClient?.sendStreamOptions(selectedCodec, selectedMaxFps, highQualityColor)
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        val fpsOptions = listOf("15 FPS", "25 FPS", "30 FPS", "60 FPS")
        d.spMaxFramerate.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, fpsOptions)
        d.spMaxFramerate.setSelection(2)
        d.spMaxFramerate.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                selectedMaxFps = fpsOptions[pos].substringBefore(" ").toIntOrNull() ?: 30
                webRtcClient?.sendStreamOptions(selectedCodec, selectedMaxFps, highQualityColor)
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        d.chkHighQualityColor.setOnCheckedChangeListener { _, isChecked ->
            highQualityColor = isChecked
            webRtcClient?.sendStreamOptions(selectedCodec, selectedMaxFps, highQualityColor)
        }
        d.chkSmoothScaling.setOnCheckedChangeListener { _, isChecked ->
            binding.surfaceView.setEnableHardwareScaler(isChecked)
        }

        // Input controls
        d.chkSendSystemKeys.setOnCheckedChangeListener { _, isChecked -> sendSystemKeys = isChecked }
        d.btnCtrlAltDel.setOnClickListener {
            webRtcClient?.sendKeyCombo(listOf("ControlLeft", "AltLeft", "Delete"))
            Toast.makeText(this, "Sent Ctrl+Alt+Del", Toast.LENGTH_SHORT).show()
        }
        d.btnPrtScr.setOnClickListener {
            webRtcClient?.sendKeyCombo(listOf("PrintScreen"))
            Toast.makeText(this, "Sent PrintScreen", Toast.LENGTH_SHORT).show()
        }
        d.btnConfigKeyMappings.setOnClickListener { showKeyMappingsDialog() }
        d.btnConfigShortcuts.setOnClickListener { showShortcutsDialog() }
        d.btnConfigTouchInput.setOnClickListener { showTouchInputDialog() }

        d.chkRelativeMouse.setOnCheckedChangeListener { _, isChecked ->
            isRelativeMouseMode = isChecked
            updateVirtualCursorView()
        }
        d.chkOnScreenInput.setOnCheckedChangeListener { _, isChecked ->
            binding.sendTextBar.visibility = if (isChecked) View.VISIBLE else View.GONE
        }

        // Displays spinner
        refreshDisplaysSpinner()

        // Data transfer
        d.btnUploadFile.setOnClickListener { filePickerLauncher.launch(arrayOf("*/*")) }
        d.btnDownloadFile.setOnClickListener {
            try {
                startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
            } catch (_: Exception) {
                Toast.makeText(this, "Received files are saved in your Downloads folder", Toast.LENGTH_LONG).show()
            }
        }
        d.chkSyncClipboard.setOnCheckedChangeListener { _, isChecked -> syncClipboard = isChecked }

        // Footer
        d.btnSendFeedback.setOnClickListener {
            val summary = "Room: $roomCode\nStats: ${lastStatsSnapshot.width}x${lastStatsSnapshot.height} ${lastStatsSnapshot.fps}fps ${lastStatsSnapshot.bitrateKbps}kbps RTT ${lastStatsSnapshot.rttMs}ms"
            AlertDialog.Builder(this)
                .setTitle("Session Diagnostics / Feedback")
                .setMessage(summary)
                .setPositiveButton("Copy Info") { _, _ ->
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("StreamLink Feedback", summary))
                    Toast.makeText(this, "Copied diagnostics", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Close", null)
                .show()
        }

        d.btnToggleTheme.setOnClickListener {
            isDarkTheme = !isDarkTheme
            applyTheme()
        }

        d.chkStatsForNerds.setOnCheckedChangeListener { _, isChecked ->
            binding.statsOverlay.visibility = if (isChecked) View.VISIBLE else View.GONE
            if (isChecked) startStatsPolling() else stopStatsPolling()
        }

        d.btnHelp.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Remote Viewer Help")
                .setMessage(
                    "Touchpad Mode:\n" +
                        "• Slide 1 finger: Move cursor\n" +
                        "• Tap: Left click | 2-finger tap: Right click\n" +
                        "• Double-tap & hold: Drag windows/text\n" +
                        "• 2-finger drag: Scroll\n" +
                        "• Pinch: Zoom in/out"
                )
                .setPositiveButton("OK", null)
                .show()
        }

        d.btnPrivacyTerms.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Privacy & Terms")
                .setMessage(
                    "StreamLink transmits screen video, input events, clipboard text (when enabled), and files directly over encrypted WebRTC P2P channels. " +
                        "Only pair with devices you trust."
                )
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun wireCollapsible(header: View, section: View, arrow: TextView) {
        header.setOnClickListener {
            val open = section.visibility == View.VISIBLE
            section.visibility = if (open) View.GONE else View.VISIBLE
            arrow.text = if (open) "v" else "^"
        }
    }

    private fun refreshDisplaysSpinner() {
        val sp = binding.drawerInclude.spDisplays
        isUpdatingDisplaysSpinner = true
        sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, displayList)
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (isUpdatingDisplaysSpinner) {
                    isUpdatingDisplaysSpinner = false
                    return
                }
                webRtcClient?.switchDisplay(pos)
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    private fun showKeyMappingsDialog() {
        val items = arrayOf(
            "Map Volume Up -> Ctrl+C [${if (volUpMapCopy) "ON" else "OFF"}]",
            "Map Volume Down -> Ctrl+V [${if (volDownMapPaste) "ON" else "OFF"}]",
            "Rotate Screen (Portrait / Landscape)",
            "Android Nav: Back / Home / Recents"
        )
        AlertDialog.Builder(this)
            .setTitle("Configure Key Mappings")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        volUpMapCopy = !volUpMapCopy
                        Toast.makeText(this, "Volume Up -> Ctrl+C: ${if (volUpMapCopy) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
                    }
                    1 -> {
                        volDownMapPaste = !volDownMapPaste
                        Toast.makeText(this, "Volume Down -> Ctrl+V: ${if (volDownMapPaste) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
                    }
                    2 -> {
                        requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                        } else {
                            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        }
                    }
                    3 -> showShortcutsDialog()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showShortcutsDialog() {
        val names = arrayOf(
            "Start Menu (Win)",
            "Switch Window (Alt + Tab)",
            "Task Manager (Ctrl + Shift + Esc)",
            "Close Window (Alt + F4)",
            "Copy (Ctrl + C)",
            "Paste (Ctrl + V)",
            "Undo (Ctrl + Z)",
            "Select All (Ctrl + A)"
        )
        val combos = arrayOf(
            listOf("MetaLeft"),
            listOf("AltLeft", "Tab"),
            listOf("ControlLeft", "ShiftLeft", "Escape"),
            listOf("AltLeft", "F4"),
            listOf("ControlLeft", "KeyC"),
            listOf("ControlLeft", "KeyV"),
            listOf("ControlLeft", "KeyZ"),
            listOf("ControlLeft", "KeyA")
        )
        AlertDialog.Builder(this)
            .setTitle("Keyboard Shortcuts")
            .setItems(names) { _, which ->
                webRtcClient?.sendKeyCombo(combos[which])
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showTouchInputDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }
        val tvSens = TextView(this).apply { text = "Touchpad Sensitivity: ${String.format("%.2fx", touchpadSensitivity)}" }
        val seek = SeekBar(this).apply {
            max = 250
            progress = ((touchpadSensitivity - 0.5f) * 100).toInt().coerceIn(0, 250)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    touchpadSensitivity = 0.5f + p / 100f
                    tvSens.text = "Touchpad Sensitivity: ${String.format("%.2fx", touchpadSensitivity)}"
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        val chkTap = CheckBox(this).apply {
            text = "Tap to click"
            isChecked = tapToClickEnabled
            setOnCheckedChangeListener { _, c -> tapToClickEnabled = c }
        }
        val chkTwoRight = CheckBox(this).apply {
            text = "Two-finger tap for Right Click"
            isChecked = twoFingerRightClickEnabled
            setOnCheckedChangeListener { _, c -> twoFingerRightClickEnabled = c }
        }
        container.addView(tvSens)
        container.addView(seek)
        container.addView(chkTap)
        container.addView(chkTwoRight)

        AlertDialog.Builder(this)
            .setTitle("Configure Touch Input")
            .setView(container)
            .setPositiveButton("Done", null)
            .show()
    }

    private fun applyTheme() {
        val bgColor = if (isDarkTheme) Color.parseColor("#1F1F1F") else Color.parseColor("#F8FAFC")
        val stageColor = if (isDarkTheme) Color.parseColor("#616161") else Color.parseColor("#CBD5E1")
        binding.drawerInclude.drawerScrollRoot.setBackgroundColor(bgColor)
        binding.viewerStage.setBackgroundColor(stageColor)
        Toast.makeText(this, if (isDarkTheme) "Dark theme enabled" else "Light theme enabled", Toast.LENGTH_SHORT).show()
    }

    private fun toggleFullscreen() {
        isFullscreen = !isFullscreen
        val ctrl = WindowCompat.getInsetsController(window, window.decorView)
        if (isFullscreen) {
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
            if (mapper.videoWidth > mapper.videoHeight && resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE) {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        } else {
            ctrl.show(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    private fun startStatsPolling() {
        if (isStatsPolling) return
        isStatsPolling = true
        mainHandler.post(statsRunnable)
    }

    private fun stopStatsPolling() {
        isStatsPolling = false
        mainHandler.removeCallbacks(statsRunnable)
    }

    private fun resolveFileName(uri: Uri): String? {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) return c.getString(idx)
        }
        return uri.lastPathSegment
    }

    private fun disconnectIntentionally() {
        stopStatsPolling()
        signaling?.leaveRoom("LOCAL_USER_DISCONNECT")
        webRtcClient?.close()
        signaling?.disconnect()
        finish()
    }

    override fun onConnected() {
        runOnUiThread {
            binding.tvViewerStatus.text = "Joining room $roomCode..."
            signaling?.joinRoom(roomCode, "Android Viewer", "720p") { success, hostDevice ->
                runOnUiThread {
                    if (success) {
                        val name = hostDevice ?: remoteDeviceName
                        PairedDevicesStore.saveDevice(
                            this,
                            PairedDevice(roomCode, name, "Remote Device", Config.SERVER_URL)
                        )
                        binding.tvViewerStatus.text = "Joined! Connecting to $name..."
                    } else {
                        binding.tvViewerStatus.text = "Room not found or expired"
                        binding.viewerProgressBar.visibility = View.GONE
                        Toast.makeText(this, "Room not found or expired", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    override fun onDisconnected() {
        runOnUiThread { binding.tvViewerStatus.text = "Reconnecting to server..." }
    }

    override fun onConnectionError(error: String) {
        runOnUiThread {
            binding.tvViewerStatus.visibility = View.VISIBLE
            binding.viewerProgressBar.visibility = View.VISIBLE
            binding.tvViewerStatus.text = "Waking / connecting to server...\n(${Config.SERVER_URL})"
        }
    }

    override fun onViewerConnected(viewerId: String, deviceType: String, quality: String) {}

    override fun onRemoteOffer(senderId: String, sdp: SessionDescription) {
        hostId = senderId
        Thread {
            val iceServers = WebRtcCore.loadIceServers()
            runOnUiThread {
                webRtcClient?.close()
                val client = WebRtcClient(
                    isHost = false,
                    remoteId = senderId,
                    iceServers = iceServers,
                    signaling = signaling!!,
                    localVideoTrack = null,
                    onRemoteVideoTrack = { track ->
                        runOnUiThread {
                            track.addSink(binding.surfaceView)
                            binding.tvViewerStatus.visibility = View.GONE
                            binding.viewerProgressBar.visibility = View.GONE
                        }
                    },
                    onInputEvent = { json -> handleHostControlReply(json) },
                    onFileChannel = { dc ->
                        fileTransfer = FileTransfer(this, dc) { msg ->
                            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
                        }
                    },
                    onConnectionState = { state ->
                        runOnUiThread {
                            if (state == "CONNECTED") {
                                binding.tvViewerStatus.visibility = View.GONE
                                binding.viewerProgressBar.visibility = View.GONE
                            } else if (state != "NEW" && state != "CONNECTING") {
                                binding.tvViewerStatus.visibility = View.VISIBLE
                                binding.tvViewerStatus.text = "Status: $state"
                            }
                        }
                    }
                )
                webRtcClient = client
                client.onRemoteOffer(sdp)
            }
        }.start()
    }

    private fun handleHostControlReply(json: JSONObject) {
        when (json.optString("type")) {
            "host-info" -> {
                val w = json.optInt("width", 1920)
                val h = json.optInt("height", 1080)
                val arr = json.optJSONArray("displays")
                runOnUiThread {
                    mapper.updateVideoSize(w.toFloat(), h.toFloat())
                    if (arr != null && arr.length() > 0) {
                        displayList.clear()
                        for (i in 0 until arr.length()) {
                            val d = arr.getJSONObject(i)
                            displayList.add(d.optString("label", "Display ${i + 1}"))
                        }
                        refreshDisplaysSpinner()
                    }
                }
            }
            "clipboard" -> {
                if (!syncClipboard) return
                val txt = json.optString("text")
                if (txt.isNotEmpty() && txt != lastSyncedRemoteClip) {
                    lastSyncedRemoteClip = txt
                    runOnUiThread {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("StreamLink", txt))
                    }
                }
            }
        }
    }

    override fun onRemoteAnswer(senderId: String, sdp: SessionDescription) {}

    override fun onRemoteIce(senderId: String, candidate: IceCandidate) {
        webRtcClient?.onRemoteIce(candidate)
    }

    override fun onHostReconnecting(timeoutSec: Int) {
        runOnUiThread {
            binding.tvViewerStatus.visibility = View.VISIBLE
            binding.tvViewerStatus.text = "Host reconnecting (${timeoutSec}s)..."
        }
    }

    override fun onHostResumed() {
        runOnUiThread {
            signaling?.joinRoom(roomCode, "Android Viewer", "720p") { _, _ -> }
        }
    }

    override fun onHostDisconnected(reason: String) {
        runOnUiThread {
            binding.tvViewerStatus.visibility = View.VISIBLE
            binding.tvViewerStatus.text = "Host ended session"
            Toast.makeText(this, "Host ended sharing session", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onViewerDisconnected(viewerId: String, reason: String) {}
    override fun onRelayInput(senderId: String, eventData: JSONObject) {
        handleHostControlReply(eventData)
    }

    override fun onDestroy() {
        stopStatsPolling()
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.removePrimaryClipChangedListener(clipListener)
        } catch (_: Exception) {}
        signaling?.leaveRoom("ACTIVITY_DESTROYED")
        webRtcClient?.close()
        signaling?.disconnect()
        try { binding.surfaceView.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
