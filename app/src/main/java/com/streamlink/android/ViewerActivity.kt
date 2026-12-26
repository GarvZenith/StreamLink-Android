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
import android.view.HapticFeedbackConstants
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
import com.streamlink.android.databinding.DialogConfigureTouchInputBinding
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

    enum class TouchInputMode(val prefValue: String, val label: String, val description: String) {
        TRACKPAD(
            "trackpad",
            "Trackpad mode",
            "Use your touchscreen like a trackpad: slide 1 finger to move cursor, double-tap & drag to select, 2 fingers to scroll/zoom, 3/4 fingers to pan zoomed screen."
        ),
        DIRECT_TOUCH(
            "direct_touch",
            "Direct touch mode",
            "Tap to click, slide 1 finger to scroll, tap & hold to select text with copy/cut/paste handles, 2-finger pinch to zoom, 4-finger drag to pan viewport."
        ),
        TWO_FINGER_PAN_ZOOM(
            "two_finger_pan_zoom",
            "Touch mode with two-finger pan & zoom",
            "Tap to click, slide 1 finger to scroll, tap & hold to select text, 2 fingers to pan & pinch zoom, 4 fingers to move zoomed viewport."
        ),
        THREE_FINGER_PAN_ZOOM(
            "three_finger_pan_zoom",
            "Touch mode with three-finger pan & zoom",
            "Tap to click, slide 1 finger to scroll, tap & hold to select text, 2 fingers to scroll, 3/4 fingers to pan & zoom."
        );

        companion object {
            fun fromPref(value: String?): TouchInputMode =
                values().firstOrNull { it.prefValue == value } ?: TRACKPAD
        }
    }

    private lateinit var binding: ActivityViewerBinding
    private var signaling: SignalingClient? = null
    private var webRtcClient: WebRtcClient? = null
    private var fileTransfer: FileTransfer? = null

    private var roomCode: String = ""
    private var remoteDeviceName: String = "Remote Device"
    private var hostId: String? = null

    private val mapper = CoordinateMapper()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var touchInputMode = TouchInputMode.TRACKPAD
    private var lastTouchSubMode = TouchInputMode.DIRECT_TOUCH
    private val isTouchpadMode: Boolean
        get() = touchInputMode == TouchInputMode.TRACKPAD
    private var isFirstFrameRendered = false
    private var isRelativeMouseMode = false
    private var isToolbarPinned = false
    private var isFullscreen = false
    private var isDarkTheme = true
    private var isSyncingOnScreenInput = false
    private var sendSystemKeys = true
    private var syncClipboard = true
    private var volUpMapCopy = false
    private var volDownMapPaste = false
    private var touchpadSensitivity = 1.35f
    private var tapToClickEnabled = true
    private var twoFingerRightClickEnabled = true
    private var selStartX = 0f
    private var selStartY = 0f
    private var selEndX = 0f
    private var selEndY = 0f
    private var selAnchorX = 0f
    private var selAnchorY = 0f
    private var handleStartMoved = false

    private var selectedCodec = "Auto"
    private var selectedMaxFps = 30
    private var highQualityColor = false

    private var displayList = mutableListOf("Display 1 (1920x1080)")
    private var isUpdatingDisplaysSpinner = false
    private var lastSyncedRemoteClip = ""
    private var lastStatsSnapshot = VideoStatsSnapshot()
    private var isStatsPolling = false
    private var isIntentionalDisconnect = false
    private var hostEndedSession = false
    private var lastPcState = "NEW"
    private var isJoiningRoom = false
    private var streamRecoveryRunnable: Runnable? = null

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
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Config.init(this)
        WebRtcCore.init(applicationContext)
        binding = ActivityViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val viewerPrefs = getSharedPreferences("streamlink_viewer", Context.MODE_PRIVATE)
        touchInputMode = TouchInputMode.fromPref(viewerPrefs.getString("touch_input_mode", TouchInputMode.TRACKPAD.prefValue))
        if (touchInputMode != TouchInputMode.TRACKPAD) lastTouchSubMode = touchInputMode
        touchpadSensitivity = viewerPrefs.getFloat("touchpad_sensitivity", 1.35f).coerceIn(0.5f, 3.0f)
        tapToClickEnabled = viewerPrefs.getBoolean("tap_to_click", true)
        twoFingerRightClickEnabled = viewerPrefs.getBoolean("two_finger_right_click", true)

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
        setOnScreenInputVisible(false, requestIme = false)
        updateTouchModeUi()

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
        var activeMode = touchInputMode
        var lastX = 0f
        var lastY = 0f
        var downX = 0f
        var downY = 0f
        var downTime = 0L
        var moved = false
        var maxPointers = 1
        var curPointerCount = 0
        var isDragging = false
        var doubleTapDragCandidate = false
        var lastStationaryTapUpTime = 0L
        var lastMoveEmitTime = 0L
        var remDx = 0f
        var remDy = 0f
        var multiLastX = 0f
        var multiLastY = 0f
        var multiPrevSpan = 0f
        var isMultiTouch = false
        var touchScrollStarted = false
        var longPressFired = false
        var pendingLongPress: Runnable? = null

        fun cancelPendingLongPress() {
            pendingLongPress?.let { mainHandler.removeCallbacks(it) }
            pendingLongPress = null
        }

        fun spanOf(e: MotionEvent, excludeIndex: Int = -1): Float {
            if (e.pointerCount - (if (excludeIndex >= 0) 1 else 0) < 2) return 0f
            var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
            var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            for (i in 0 until e.pointerCount) {
                if (i == excludeIndex) continue
                val px = e.getX(i); val py = e.getY(i)
                if (px < minX) minX = px; if (px > maxX) maxX = px
                if (py < minY) minY = py; if (py > maxY) maxY = py
            }
            return hypot((maxX - minX).toDouble(), (maxY - minY).toDouble()).toFloat()
        }

        fun centroidOf(e: MotionEvent, excludeIndex: Int = -1): Pair<Float, Float> {
            var sx = 0f; var sy = 0f; var count = 0
            for (i in 0 until e.pointerCount) {
                if (i == excludeIndex) continue
                sx += e.getX(i); sy += e.getY(i); count++
            }
            val n = count.coerceAtLeast(1)
            return Pair(sx / n, sy / n)
        }

        fun flushRelativeCursorDelta(viewW: Float) {
            val scaleFactor = maxOf(1f, mapper.videoWidth / maxOf(1f, viewW)) * touchpadSensitivity
            // Accumulate integer delta so tiny finger movements aren't lost across frames
            val dxInt = remDx.toInt()
            val dyInt = remDy.toInt()
            if (dxInt == 0 && dyInt == 0) return
            remDx -= dxInt
            remDy -= dyInt
            lastMoveEmitTime = System.currentTimeMillis()
            webRtcClient?.sendInput(
                JSONObject()
                    .put("type", "mousemove_rel")
                    .put("dx", dxInt)
                    .put("dy", dyInt)
                    .put("raw", isRelativeMouseMode)
            )
            // Keep scaleFactor variable used cleanly if needed in debug
            if (scaleFactor < 0f) remDx = 0f
        }

        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    // In THREE_FINGER_PAN_ZOOM, only 3 fingers trigger pinch zoom.
                    if (activeMode == TouchInputMode.THREE_FINGER_PAN_ZOOM && curPointerCount != 3) {
                        return false
                    }
                    // In TRACKPAD, DIRECT_TOUCH, TWO_FINGER_PAN_ZOOM, pinch zoom uses strictly 2 fingers (never fights 3/4-finger viewport pan).
                    if (activeMode != TouchInputMode.THREE_FINGER_PAN_ZOOM && curPointerCount != 2) {
                        return false
                    }
                    val viewW = binding.touchOverlay.width.toFloat().coerceAtLeast(1f)
                    val viewH = binding.touchOverlay.height.toFloat().coerceAtLeast(1f)
                    val surfW = binding.surfaceView.width.toFloat().coerceAtLeast(1f)
                    val surfH = binding.surfaceView.height.toFloat().coerceAtLeast(1f)
                    mapper.applyZoomAroundFocus(
                        newScale = mapper.zoomScale * detector.scaleFactor,
                        focusX = detector.focusX,
                        focusY = detector.focusY,
                        viewW = viewW,
                        viewH = viewH,
                        surfaceW = surfW,
                        surfaceH = surfH
                    )
                    applySurfaceTransform()
                    return true
                }
            }
        )

        initSelectionOverlayControls()

        binding.touchOverlay.setOnTouchListener { v, event ->
            mapper.updateViewSize(v.width.toFloat(), v.height.toFloat())
            curPointerCount = event.pointerCount
            scaleDetector.onTouchEvent(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activeMode = touchInputMode
                    downX = event.x
                    downY = event.y
                    lastX = event.x
                    lastY = event.y
                    downTime = System.currentTimeMillis()
                    moved = false
                    maxPointers = 1
                    isMultiTouch = false
                    touchScrollStarted = false
                    longPressFired = false
                    isDragging = false
                    remDx = 0f
                    remDy = 0f
                    cancelPendingLongPress()

                    if (binding.selectionOverlay.visibility == View.VISIBLE) {
                        dismissSelectionOverlay()
                    }

                    if (activeMode == TouchInputMode.TRACKPAD) {
                        // Do NOT fire mousedown on initial down; wait to see if user drags after a stationary tap
                        doubleTapDragCandidate = (System.currentTimeMillis() - lastStationaryTapUpTime) < 260L
                    } else {
                        doubleTapDragCandidate = false
                        // Touch modes NEVER send mousedown on initial down (prevents accidental single-touch text copy!).
                        // Hold stationary for 420ms -> triggers mobile-style word selection + blue start/end handles + Copy/Cut/Paste bar.
                        val task = Runnable {
                            if (!moved && !isMultiTouch && activeMode != TouchInputMode.TRACKPAD) {
                                longPressFired = true
                                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                startMobileTextSelectionAt(downX, downY)
                            }
                        }
                        pendingLongPress = task
                        mainHandler.postDelayed(task, 420L)
                    }
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    maxPointers = maxOf(maxPointers, event.pointerCount)
                    if (event.pointerCount >= 2) {
                        isMultiTouch = true
                        doubleTapDragCandidate = false
                        cancelPendingLongPress()
                        if (isDragging) {
                            isDragging = false
                            webRtcClient?.sendInput(JSONObject().put("type", "mouseup").put("button", "left"))
                        }
                        val (cx, cy) = centroidOf(event)
                        multiLastX = cx
                        multiLastY = cy
                        multiPrevSpan = spanOf(event)
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    maxPointers = maxOf(maxPointers, event.pointerCount)
                    if (event.pointerCount >= 2) {
                        val (midX, midY) = centroidOf(event)
                        val curSpan = spanOf(event)
                        val dx = midX - multiLastX
                        val dy = midY - multiLastY
                        val spanDelta = abs(curSpan - multiPrevSpan)
                        multiLastX = midX
                        multiLastY = midY
                        multiPrevSpan = curSpan
                        if (abs(dx) > 3f || abs(dy) > 3f || spanDelta > 5f) moved = true

                        when {
                            // 4+ fingers in ALL modes (incl. Direct Touch & Two-Finger Pan & Zoom) smoothly moves/pans the zoomed viewport (up/down/left/right)
                            event.pointerCount >= 4 -> {
                                if (mapper.zoomScale > 1.02f) {
                                    mapper.panX += dx
                                    mapper.panY += dy
                                    clampPanOffsets()
                                    applySurfaceTransform()
                                }
                            }
                            // 3 fingers pan/zoom in Three-Finger Pan & Zoom or Trackpad mode
                            event.pointerCount == 3 && (activeMode == TouchInputMode.THREE_FINGER_PAN_ZOOM || activeMode == TouchInputMode.TRACKPAD) -> {
                                if (mapper.zoomScale > 1.02f && (activeMode != TouchInputMode.THREE_FINGER_PAN_ZOOM || spanDelta < 24f)) {
                                    mapper.panX += dx
                                    mapper.panY += dy
                                    clampPanOffsets()
                                    applySurfaceTransform()
                                }
                            }
                            // In Two-Finger Pan & Zoom: 2-finger drag pans when zoomed
                            event.pointerCount == 2 && activeMode == TouchInputMode.TWO_FINGER_PAN_ZOOM -> {
                                if (spanDelta < 18f) {
                                    mapper.panX += dx
                                    mapper.panY += dy
                                    clampPanOffsets()
                                    applySurfaceTransform()
                                }
                            }
                            // In Trackpad / Three-Finger Pan & Zoom: 2-finger drag scrolls remote window while locking viewport
                            event.pointerCount == 2 && (activeMode == TouchInputMode.TRACKPAD || activeMode == TouchInputMode.THREE_FINGER_PAN_ZOOM) -> {
                                if (spanDelta < 14f && (abs(dy) > 4f || abs(dx) > 4f)) {
                                    webRtcClient?.sendInput(
                                        JSONObject()
                                            .put("type", "scroll")
                                            .put("deltaY", (-dy * 3.0).toDouble())
                                            .put("deltaX", (-dx * 2.0).toDouble())
                                    )
                                }
                            }
                        }
                        return@setOnTouchListener true
                    }

                    if (isMultiTouch || scaleDetector.isInProgress || longPressFired) return@setOnTouchListener true

                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    lastX = event.x
                    lastY = event.y
                    if (hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()) > 14.0) {
                        moved = true
                        cancelPendingLongPress()
                    }

                    val now = System.currentTimeMillis()
                    if (activeMode == TouchInputMode.TRACKPAD) {
                        // Only engage left mouse button hold after an explicit double-tap + move!
                        // Normal single-finger sliding NEVER selects text.
                        if (doubleTapDragCandidate && moved && !isDragging) {
                            isDragging = true
                            webRtcClient?.sendInput(JSONObject().put("type", "mousedown").put("button", "left"))
                        }
                        val zoomDamp = if (mapper.zoomScale > 1.02f) (1f / maxOf(1f, mapper.zoomScale * 0.7f)) else 1f
                        val scaleFactor = maxOf(1f, mapper.videoWidth / maxOf(1f, v.width.toFloat())) * touchpadSensitivity * zoomDamp
                        remDx += dx * scaleFactor
                        remDy += dy * scaleFactor
                        if (now - lastMoveEmitTime >= 12L) {
                            flushRelativeCursorDelta(v.width.toFloat())
                        }
                    } else if (moved) {
                        // Touch modes (Direct Touch / Two-Finger Pan & Zoom / Three-Finger Pan & Zoom):
                        // Single-finger slide scrolls cleanly up & down (never selects/copies text!)
                        if (!touchScrollStarted) {
                            touchScrollStarted = true
                            val (xp, yp) = mapper.mapDirectTouch(downX, downY)
                            webRtcClient?.sendInput(
                                JSONObject()
                                    .put("type", "mousemove")
                                    .put("xPercent", xp.toDouble())
                                    .put("yPercent", yp.toDouble())
                            )
                        }
                        if (abs(dy) > 1.5f || abs(dx) > 1.5f) {
                            webRtcClient?.sendInput(
                                JSONObject()
                                    .put("type", "scroll")
                                    .put("deltaY", (-dy * 2.8).toDouble())
                                    .put("deltaX", (-dx * 1.8).toDouble())
                            )
                        }
                    }
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    val upIdx = event.actionIndex
                    if (event.pointerCount - 1 >= 2) {
                        val (cx, cy) = centroidOf(event, excludeIndex = upIdx)
                        multiLastX = cx
                        multiLastY = cy
                        multiPrevSpan = spanOf(event, excludeIndex = upIdx)
                    } else {
                        val remIdx = if (upIdx == 0) 1 else 0
                        if (remIdx < event.pointerCount) {
                            lastX = event.getX(remIdx)
                            lastY = event.getY(remIdx)
                        }
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    cancelPendingLongPress()
                    val elapsed = System.currentTimeMillis() - downTime
                    if (activeMode == TouchInputMode.TRACKPAD) {
                        flushRelativeCursorDelta(v.width.toFloat())
                        if (isDragging) {
                            isDragging = false
                            doubleTapDragCandidate = false
                            lastStationaryTapUpTime = 0L
                            webRtcClient?.sendInput(JSONObject().put("type", "mouseup").put("button", "left"))
                        } else if (!moved && elapsed < 300L) {
                            if (maxPointers >= 2 && twoFingerRightClickEnabled) {
                                lastStationaryTapUpTime = 0L
                                webRtcClient?.sendInput(JSONObject().put("type", "click").put("button", "right"))
                            } else if (doubleTapDragCandidate) {
                                doubleTapDragCandidate = false
                                lastStationaryTapUpTime = 0L
                                webRtcClient?.sendInput(JSONObject().put("type", "click").put("button", "left"))
                            } else if (tapToClickEnabled) {
                                lastStationaryTapUpTime = System.currentTimeMillis()
                                webRtcClient?.sendInput(JSONObject().put("type", "click").put("button", "left"))
                            }
                        } else {
                            // Finger moved after touching (normal cursor glide) -> do not treat next touch as double-tap drag
                            doubleTapDragCandidate = false
                            lastStationaryTapUpTime = 0L
                        }
                    } else {
                        if (longPressFired) {
                            longPressFired = false
                        } else if (!moved && elapsed < 300L) {
                            if (maxPointers == 2 && twoFingerRightClickEnabled) {
                                val (xp, yp) = mapper.mapDirectTouch(downX, downY)
                                webRtcClient?.sendInput(
                                    JSONObject()
                                        .put("type", "click")
                                        .put("xPercent", xp.toDouble())
                                        .put("yPercent", yp.toDouble())
                                        .put("button", "right")
                                )
                            } else if (maxPointers == 1 && !isMultiTouch && tapToClickEnabled) {
                                val (xp, yp) = mapper.mapDirectTouch(downX, downY)
                                webRtcClient?.sendInput(
                                    JSONObject()
                                        .put("type", "click")
                                        .put("xPercent", xp.toDouble())
                                        .put("yPercent", yp.toDouble())
                                        .put("button", "left")
                                )
                            }
                        }
                    }
                }
            }
            true
        }
        updateVirtualCursorView()
    }

    private fun dpToPx(dp: Float): Float = dp * resources.displayMetrics.density

    private fun startMobileTextSelectionAt(x: Float, y: Float) {
        val (xp, yp) = mapper.mapDirectTouch(x, y)
        // Double-click at touched spot selects the word on the remote computer
        webRtcClient?.sendInput(
            JSONObject()
                .put("type", "dblclick")
                .put("xPercent", xp.toDouble())
                .put("yPercent", yp.toDouble())
                .put("button", "left")
        )
        selAnchorX = x
        selAnchorY = y
        handleStartMoved = false
        val spread = dpToPx(14f)
        val maxW = binding.touchOverlay.width.toFloat().coerceAtLeast(100f)
        selStartX = (x - spread).coerceIn(dpToPx(12f), maxW - dpToPx(24f))
        selStartY = y + dpToPx(2f)
        selEndX = (x + spread).coerceIn(dpToPx(24f), maxW - dpToPx(12f))
        selEndY = y + dpToPx(2f)
        binding.selectionOverlay.visibility = View.VISIBLE
        binding.selectionOverlay.post { layoutSelectionViews() }
    }

    private fun dismissSelectionOverlay() {
        binding.selectionOverlay.visibility = View.GONE
    }

    private fun layoutSelectionViews() {
        if (binding.selectionOverlay.visibility != View.VISIBLE) return
        val startView = binding.handleStart
        val endView = binding.handleEnd
        val bar = binding.selectionActionBar

        val hw = startView.width.takeIf { it > 0 }?.toFloat() ?: dpToPx(34f)
        val hh = startView.height.takeIf { it > 0 }?.toFloat() ?: dpToPx(34f)
        // Tip of start teardrop sits near top-right corner of drawable; tip of end sits near top-left
        startView.translationX = (selStartX - hw + dpToPx(6f)).coerceIn(0f, maxOf(0f, binding.selectionOverlay.width - hw))
        startView.translationY = selStartY.coerceIn(0f, maxOf(0f, binding.selectionOverlay.height - hh))

        endView.translationX = (selEndX - dpToPx(6f)).coerceIn(0f, maxOf(0f, binding.selectionOverlay.width - hw))
        endView.translationY = selEndY.coerceIn(0f, maxOf(0f, binding.selectionOverlay.height - hh))

        val barW = bar.width.takeIf { it > 0 }?.toFloat() ?: dpToPx(260f)
        val barH = bar.height.takeIf { it > 0 }?.toFloat() ?: dpToPx(36f)
        val midX = (selStartX + selEndX) / 2f
        val barX = (midX - barW / 2f).coerceIn(dpToPx(12f), maxOf(dpToPx(12f), binding.selectionOverlay.width - barW - dpToPx(12f)))
        val topAnchor = minOf(selStartY, selEndY)
        val preferredY = topAnchor - barH - dpToPx(22f)
        val minTopClearance = dpToPx(68f)
        val barY = if (preferredY >= minTopClearance) {
            preferredY
        } else {
            (maxOf(selStartY, selEndY) + hh + dpToPx(8f)).coerceAtMost(maxOf(minTopClearance, binding.selectionOverlay.height - barH - dpToPx(12f)))
        }
        bar.translationX = barX
        bar.translationY = barY
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun initSelectionOverlayControls() {
        fun wireHandleDrag(handle: View, isStartHandle: Boolean) {
            var lastRawX = 0f
            var lastRawY = 0f
            var lastEmit = 0L
            var dragStarted = false
            var useShiftExtend = false
            handle.setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        lastRawX = ev.rawX
                        lastRawY = ev.rawY
                        dragStarted = false
                        useShiftExtend = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - lastRawX
                        val dy = ev.rawY - lastRawY
                        lastRawX = ev.rawX
                        lastRawY = ev.rawY
                        val maxW = binding.selectionOverlay.width.toFloat().coerceAtLeast(100f)
                        val maxH = binding.selectionOverlay.height.toFloat().coerceAtLeast(100f)
                        if (isStartHandle) {
                            handleStartMoved = true
                            selStartX = (selStartX + dx).coerceIn(dpToPx(8f), maxW - dpToPx(8f))
                            selStartY = (selStartY + dy).coerceIn(dpToPx(8f), maxH - dpToPx(8f))
                        } else {
                            selEndX = (selEndX + dx).coerceIn(dpToPx(8f), maxW - dpToPx(8f))
                            selEndY = (selEndY + dy).coerceIn(dpToPx(8f), maxH - dpToPx(8f))
                        }
                        layoutSelectionViews()

                        if (!dragStarted) {
                            dragStarted = true
                            if (!isStartHandle && !handleStartMoved) {
                                // Extend right/down seamlessly from the original double-clicked word via Shift+Click
                                useShiftExtend = true
                                webRtcClient?.sendInput(JSONObject().put("type", "keydown").put("code", "ShiftLeft").put("key", "Shift"))
                            } else {
                                val anchorX = if (isStartHandle) selEndX else selAnchorX
                                val anchorY = if (isStartHandle) selEndY else selAnchorY
                                val (axp, ayp) = mapper.mapDirectTouch(anchorX, anchorY)
                                webRtcClient?.sendInput(
                                    JSONObject()
                                        .put("type", "mousedown")
                                        .put("xPercent", axp.toDouble())
                                        .put("yPercent", ayp.toDouble())
                                        .put("button", "left")
                                )
                            }
                        }

                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 35L) {
                            lastEmit = now
                            val tx = if (isStartHandle) selStartX else selEndX
                            val ty = if (isStartHandle) selStartY else selEndY
                            val (xp, yp) = mapper.mapDirectTouch(tx, ty)
                            webRtcClient?.sendInput(
                                JSONObject()
                                    .put("type", if (useShiftExtend) "click" else "mousemove")
                                    .put("xPercent", xp.toDouble())
                                    .put("yPercent", yp.toDouble())
                                    .put("button", "left")
                            )
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (dragStarted) {
                            val tx = if (isStartHandle) selStartX else selEndX
                            val ty = if (isStartHandle) selStartY else selEndY
                            val (xp, yp) = mapper.mapDirectTouch(tx, ty)
                            if (useShiftExtend) {
                                webRtcClient?.sendInput(
                                    JSONObject()
                                        .put("type", "click")
                                        .put("xPercent", xp.toDouble())
                                        .put("yPercent", yp.toDouble())
                                        .put("button", "left")
                                )
                                webRtcClient?.sendInput(JSONObject().put("type", "keyup").put("code", "ShiftLeft").put("key", "Shift"))
                            } else {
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
                }
                true
            }
        }

        wireHandleDrag(binding.handleStart, isStartHandle = true)
        wireHandleDrag(binding.handleEnd, isStartHandle = false)

        binding.btnSelCopy.setOnClickListener {
            webRtcClient?.sendKeyCombo(listOf("ControlLeft", "KeyC"))
            dismissSelectionOverlay()
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
        }
        binding.btnSelCut.setOnClickListener {
            webRtcClient?.sendKeyCombo(listOf("ControlLeft", "KeyX"))
            dismissSelectionOverlay()
            Toast.makeText(this, "Cut", Toast.LENGTH_SHORT).show()
        }
        binding.btnSelPaste.setOnClickListener {
            webRtcClient?.sendKeyCombo(listOf("ControlLeft", "KeyV"))
            dismissSelectionOverlay()
            Toast.makeText(this, "Pasted", Toast.LENGTH_SHORT).show()
        }
        binding.btnSelAll.setOnClickListener {
            webRtcClient?.sendKeyCombo(listOf("ControlLeft", "KeyA"))
            val b = mapper.getVideoBounds()
            selStartX = b.offsetX + dpToPx(24f)
            selStartY = b.offsetY + dpToPx(24f)
            selEndX = b.offsetX + b.renderedWidth - dpToPx(24f)
            selEndY = b.offsetY + b.renderedHeight - dpToPx(24f)
            layoutSelectionViews()
        }
        binding.btnSelClose.setOnClickListener {
            dismissSelectionOverlay()
        }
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
        // Show only the remote laptop/PC OS cursor captured inside the stream (never render a duplicate local arrow)
        binding.virtualCursor.visibility = View.GONE
    }

    private fun setTouchInputMode(mode: TouchInputMode, showToast: Boolean = false) {
        touchInputMode = mode
        if (mode != TouchInputMode.TRACKPAD) {
            lastTouchSubMode = mode
        }
        getSharedPreferences("streamlink_viewer", Context.MODE_PRIVATE)
            .edit()
            .putString("touch_input_mode", mode.prefValue)
            .apply()
        updateTouchModeUi()
        if (showToast) {
            Toast.makeText(this, mode.label, Toast.LENGTH_SHORT).show()
        }
    }

    private fun syncRemoteCursorVisibility(visible: Boolean = isTouchpadMode) {
        webRtcClient?.sendInput(
            JSONObject()
                .put("type", "cursor-visibility")
                .put("visible", visible)
        )
    }

    private fun updateTouchModeUi() {
        binding.btnToolTouchMode.setColorFilter(
            if (isTouchpadMode) Color.parseColor("#8AB4F8") else Color.WHITE
        )
        updateVirtualCursorView()
        syncRemoteCursorVisibility(isTouchpadMode)
    }

    private fun setOnScreenInputVisible(visible: Boolean, requestIme: Boolean = visible) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        binding.sendTextBar.visibility = if (visible) View.VISIBLE else View.GONE
        binding.btnToolKeyboard.setColorFilter(
            if (visible) Color.parseColor("#8AB4F8") else Color.WHITE
        )
        if (binding.drawerInclude.chkOnScreenInput.isChecked != visible) {
            isSyncingOnScreenInput = true
            binding.drawerInclude.chkOnScreenInput.isChecked = visible
            isSyncingOnScreenInput = false
        }
        if (visible && requestIme) {
            focusSendTextKeyboard()
        } else if (!visible) {
            binding.etSendText.clearFocus()
            imm.hideSoftInputFromWindow(binding.etSendText.windowToken, 0)
        }
    }

    private fun clampPanOffsets() {
        mapper.clampPan(
            viewW = binding.touchOverlay.width.toFloat().coerceAtLeast(1f),
            viewH = binding.touchOverlay.height.toFloat().coerceAtLeast(1f),
            surfaceW = binding.surfaceView.width.toFloat().coerceAtLeast(1f),
            surfaceH = binding.surfaceView.height.toFloat().coerceAtLeast(1f)
        )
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
            setOnScreenInputVisible(!currentlyVisible, requestIme = !currentlyVisible)
        }

        binding.btnToolTouchMode.setOnClickListener {
            showTouchInputDialog()
        }
        binding.btnToolTouchMode.setOnLongClickListener {
            val next = if (isTouchpadMode) lastTouchSubMode else TouchInputMode.TRACKPAD
            setTouchInputMode(next, showToast = true)
            true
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
            if (binding.selectionOverlay.visibility == View.VISIBLE) {
                dismissSelectionOverlay()
                return true
            }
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
        var spCodecReady = false
        d.spVideoCodec.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                selectedCodec = codecs[pos]
                if (!spCodecReady) { spCodecReady = true; return }
                webRtcClient?.sendStreamOptions(selectedCodec, selectedMaxFps, highQualityColor)
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        val fpsOptions = listOf("15 FPS", "25 FPS", "30 FPS", "60 FPS")
        d.spMaxFramerate.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, fpsOptions)
        d.spMaxFramerate.setSelection(2)
        var spFpsReady = false
        d.spMaxFramerate.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                selectedMaxFps = fpsOptions[pos].substringBefore(" ").toIntOrNull() ?: 30
                if (!spFpsReady) { spFpsReady = true; return }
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
            if (!isSyncingOnScreenInput) {
                setOnScreenInputVisible(isChecked, requestIme = isChecked)
            }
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
        val db = DialogConfigureTouchInputBinding.inflate(layoutInflater)
        val prefs = getSharedPreferences("streamlink_viewer", Context.MODE_PRIVATE)

        fun checkedIdFor(mode: TouchInputMode) = when (mode) {
            TouchInputMode.TRACKPAD -> db.rbTrackpadMode.id
            TouchInputMode.DIRECT_TOUCH -> db.rbDirectTouchMode.id
            TouchInputMode.TWO_FINGER_PAN_ZOOM -> db.rbTwoFingerPanZoom.id
            TouchInputMode.THREE_FINGER_PAN_ZOOM -> db.rbThreeFingerPanZoom.id
        }

        db.rgTouchInputModes.check(checkedIdFor(touchInputMode))
        db.tvTouchModeDescription.text = touchInputMode.description

        db.rgTouchInputModes.setOnCheckedChangeListener { _, checkedId ->
            val selected = when (checkedId) {
                db.rbDirectTouchMode.id -> TouchInputMode.DIRECT_TOUCH
                db.rbTwoFingerPanZoom.id -> TouchInputMode.TWO_FINGER_PAN_ZOOM
                db.rbThreeFingerPanZoom.id -> TouchInputMode.THREE_FINGER_PAN_ZOOM
                else -> TouchInputMode.TRACKPAD
            }
            db.tvTouchModeDescription.text = selected.description
            setTouchInputMode(selected)
        }

        db.tvTouchSensitivityLabel.text = "Trackpad speed: ${String.format("%.2fx", touchpadSensitivity)}"
        db.seekTouchSensitivity.progress = ((touchpadSensitivity - 0.5f) * 100).toInt().coerceIn(0, 250)
        db.seekTouchSensitivity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                touchpadSensitivity = 0.5f + p / 100f
                db.tvTouchSensitivityLabel.text = "Trackpad speed: ${String.format("%.2fx", touchpadSensitivity)}"
                prefs.edit().putFloat("touchpad_sensitivity", touchpadSensitivity).apply()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        db.chkDialogTapToClick.isChecked = tapToClickEnabled
        db.chkDialogTapToClick.setOnCheckedChangeListener { _, checked ->
            tapToClickEnabled = checked
            prefs.edit().putBoolean("tap_to_click", checked).apply()
        }

        db.chkDialogTwoFingerRightClick.isChecked = twoFingerRightClickEnabled
        db.chkDialogTwoFingerRightClick.setOnCheckedChangeListener { _, checked ->
            twoFingerRightClickEnabled = checked
            prefs.edit().putBoolean("two_finger_right_click", checked).apply()
        }

        val dialog = AlertDialog.Builder(this)
            .setView(db.root)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        db.btnTouchDialogClose.setOnClickListener { dialog.dismiss() }
        dialog.show()
        val dm = resources.displayMetrics
        val dialogWidth = minOf((dm.widthPixels * 0.92f).toInt(), (480 * dm.density).toInt())
        dialog.window?.setLayout(dialogWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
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

    private fun cancelStreamRecovery() {
        streamRecoveryRunnable?.let { mainHandler.removeCallbacks(it) }
        streamRecoveryRunnable = null
    }

    private fun joinActiveRoom() {
        if (isIntentionalDisconnect || hostEndedSession || isJoiningRoom) return
        val sig = signaling ?: return
        isJoiningRoom = true
        val joinOpts = JSONObject()
            .put("hideCursor", !isTouchpadMode)
            .put("maxFps", selectedMaxFps)
            .put("highQualityColor", highQualityColor)
        binding.tvViewerStatus.text = if (isFirstFrameRendered) "Reconnecting stream..." else "Joining room $roomCode..."
        sig.joinRoom(roomCode, "Android Viewer", "1080p", joinOpts) { success, hostDevice ->
            runOnUiThread {
                isJoiningRoom = false
                if (isIntentionalDisconnect || hostEndedSession) return@runOnUiThread
                if (success) {
                    val name = hostDevice ?: remoteDeviceName
                    PairedDevicesStore.saveDevice(
                        this,
                        PairedDevice(roomCode, name, "Remote Device", Config.SERVER_URL)
                    )
                    binding.tvViewerStatus.text = if (isFirstFrameRendered) "Reconnecting stream..." else "Joined! Connecting to $name..."
                } else {
                    if (!isFirstFrameRendered) {
                        binding.tvViewerStatus.text = "Waiting for host ($roomCode)..."
                    }
                    scheduleStreamRecovery(3000L)
                }
            }
        }
    }

    private fun scheduleStreamRecovery(delayMs: Long = 1500L) {
        if (isIntentionalDisconnect || hostEndedSession) return
        cancelStreamRecovery()
        val r = Runnable {
            if (!isIntentionalDisconnect && !hostEndedSession && lastPcState != "CONNECTED") {
                joinActiveRoom()
            }
        }
        streamRecoveryRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    override fun onResume() {
        super.onResume()
        if (!isIntentionalDisconnect && !hostEndedSession && isFirstFrameRendered && lastPcState != "CONNECTED") {
            scheduleStreamRecovery(400L)
        }
    }

    private fun disconnectIntentionally() {
        isIntentionalDisconnect = true
        cancelStreamRecovery()
        syncRemoteCursorVisibility(true)
        stopStatsPolling()
        signaling?.leaveRoom("LOCAL_USER_DISCONNECT")
        webRtcClient?.close()
        signaling?.disconnect()
        finish()
    }

    override fun onConnected() {
        runOnUiThread {
            if (!isIntentionalDisconnect && !hostEndedSession && lastPcState != "CONNECTED") {
                joinActiveRoom()
            }
        }
    }

    override fun onDisconnected() {
        runOnUiThread {
            if (!isIntentionalDisconnect && !hostEndedSession && lastPcState != "CONNECTED") {
                binding.tvViewerStatus.visibility = View.VISIBLE
                binding.tvViewerStatus.text = "Reconnecting to server..."
            }
        }
    }

    override fun onConnectionError(error: String) {
        runOnUiThread {
            if (!isFirstFrameRendered) {
                binding.tvViewerStatus.visibility = View.VISIBLE
                binding.viewerProgressBar.visibility = View.VISIBLE
                binding.tvViewerStatus.text = "Waking / connecting to server...\n(${Config.SERVER_URL})"
            }
        }
    }

    override fun onViewerConnected(viewerId: String, deviceType: String, quality: String) {}

    override fun onRemoteOffer(senderId: String, sdp: SessionDescription) {
        if (isIntentionalDisconnect) return
        hostEndedSession = false
        hostId = senderId
        Thread {
            val iceServers = WebRtcCore.loadIceServers()
            runOnUiThread {
                if (isIntentionalDisconnect) return@runOnUiThread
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
                            lastPcState = state
                            when (state) {
                                "CONNECTED" -> {
                                    cancelStreamRecovery()
                                    binding.tvViewerStatus.visibility = View.GONE
                                    binding.viewerProgressBar.visibility = View.GONE
                                    syncRemoteCursorVisibility(isTouchpadMode)
                                }
                                "DISCONNECTED" -> {
                                    // Allow brief transient ICE hiccup to self-heal before showing banner/rejoining
                                    scheduleStreamRecovery(4000L)
                                }
                                "FAILED", "CLOSED" -> {
                                    if (!isIntentionalDisconnect && !hostEndedSession) {
                                        binding.tvViewerStatus.visibility = View.VISIBLE
                                        binding.viewerProgressBar.visibility = View.VISIBLE
                                        binding.tvViewerStatus.text = "Reconnecting stream..."
                                        scheduleStreamRecovery(900L)
                                    }
                                }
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
            "keepalive" -> return
            "host-info" -> {
                val w = json.optInt("width", 1920)
                val h = json.optInt("height", 1080)
                val arr = json.optJSONArray("displays")
                runOnUiThread {
                    syncRemoteCursorVisibility(isTouchpadMode)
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
            hostEndedSession = false
            joinActiveRoom()
        }
    }

    override fun onHostDisconnected(reason: String) {
        runOnUiThread {
            hostEndedSession = true
            cancelStreamRecovery()
            binding.tvViewerStatus.visibility = View.VISIBLE
            binding.viewerProgressBar.visibility = View.GONE
            binding.tvViewerStatus.text = "Host ended session"
            Toast.makeText(this, "Host ended sharing session", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onViewerDisconnected(viewerId: String, reason: String) {}
    override fun onRelayInput(senderId: String, eventData: JSONObject) {
        handleHostControlReply(eventData)
    }

    override fun onDestroy() {
        isIntentionalDisconnect = true
        cancelStreamRecovery()
        syncRemoteCursorVisibility(true)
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
