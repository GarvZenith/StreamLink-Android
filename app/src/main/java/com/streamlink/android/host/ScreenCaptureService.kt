package com.streamlink.android.host

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.OrientationEventListener
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.streamlink.android.Config
import com.streamlink.android.R
import com.streamlink.android.webrtc.WebRtcCore
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.ThreadUtils
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/**
 * Pure dimension helper for MediaProjection capture (unit-testable).
 */
object CaptureDimensionHelper {
    fun computeMacroblockAlignedSize(
        screenW: Int,
        screenH: Int,
        maxW: Int,
        maxH: Int
    ): Pair<Int, Int> {
        val safeW = maxOf(16, screenW)
        val safeH = maxOf(16, screenH)
        // Swap caps if landscape vs portrait so capture never unnecessarily downscales landscape
        val capW = if (safeW > safeH && maxW < maxH) maxH else maxW
        val capH = if (safeW > safeH && maxW < maxH) maxW else maxH
        val scale = minOf(capW.toFloat() / safeW, capH.toFloat() / safeH, 1f)
        val w = maxOf(16, ((safeW * scale).toInt() / 16) * 16)
        val h = maxOf(16, ((safeH * scale).toInt() / 16) * 16)
        return Pair(w, h)
    }
}

class ScreenCaptureService : Service() {

    private var capturer: SafeScreenCapturer? = null
    private var videoSource: VideoSource? = null
    private var helper: SurfaceTextureHelper? = null
    private var orientationListener: OrientationEventListener? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var lastRotation = -1
    private var activeMaxW = Config.CAPTURE_MAX_WIDTH
    private var activeMaxH = Config.CAPTURE_MAX_HEIGHT
    private var activeFps = Config.CAPTURE_FPS
    private var currentCaptureW = 0
    private var currentCaptureH = 0
    private var currentCaptureFps = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        startForegroundInternal()

        val resultData: Intent = intent.getParcelableExtra(EXTRA_RESULT_DATA)
            ?: run { stopSelf(); return START_NOT_STICKY }

        activeInstance = this
        startCapture(resultData)
        return START_STICKY
    }

    private fun startCapture(resultData: Intent) {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(metrics)

        val (w, h) = CaptureDimensionHelper.computeMacroblockAlignedSize(
            metrics.widthPixels, metrics.heightPixels, activeMaxW, activeMaxH
        )
        currentCaptureW = w
        currentCaptureH = h
        currentCaptureFps = activeFps

        val cap = SafeScreenCapturer(resultData, metrics.densityDpi.coerceAtLeast(160)) {
            stopSelf()
        }
        capturer = cap

        val src = WebRtcCore.factory.createVideoSource(true)
        videoSource = src
        val sth = SurfaceTextureHelper.create("ScreenCapture", WebRtcCore.eglBase.eglBaseContext)
        helper = sth
        cap.initialize(sth, applicationContext, src.capturerObserver)
        cap.startCapture(w, h, activeFps)
        // Enforce target FPS & size on startup so 90Hz/120Hz displays do not flood the encoder queue
        src.adaptOutputFormat(w, h, activeFps)

        lastRotation = wm.defaultDisplay.rotation
        orientationListener = object : OrientationEventListener(this, android.hardware.SensorManager.SENSOR_DELAY_NORMAL) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val quadrant = ((orientation + 45) / 90) % 4
                val expectedRotation = when (quadrant) {
                    1 -> android.view.Surface.ROTATION_270
                    2 -> android.view.Surface.ROTATION_180
                    3 -> android.view.Surface.ROTATION_90
                    else -> android.view.Surface.ROTATION_0
                }
                if (expectedRotation != lastRotation) {
                    val currentRotation = wm.defaultDisplay.rotation
                    if (currentRotation != lastRotation) {
                        lastRotation = currentRotation
                        updateCaptureDimensions()
                    }
                }
            }
        }
        if (orientationListener?.canDetectOrientation() == true) {
            orientationListener?.enable()
        }

        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val mainHandler = Handler(Looper.getMainLooper())
        displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                val rot = wm.defaultDisplay.rotation
                if (rot != lastRotation) {
                    lastRotation = rot
                    updateCaptureDimensions()
                }
            }
        }
        dm?.registerDisplayListener(displayListener, mainHandler)

        val track = WebRtcCore.factory.createVideoTrack("video0", src)
        track.setEnabled(true)
        currentVideoTrack = track
        onTrackReady?.invoke(track)
    }

    fun applyQualityPreset(quality: String) {
        when (quality) {
            "1080p" -> { activeMaxW = 720; activeMaxH = 1560; activeFps = 30 }
            "low-latency" -> { activeMaxW = 480; activeMaxH = 1040; activeFps = 30 }
            else -> { activeMaxW = Config.CAPTURE_MAX_WIDTH; activeMaxH = Config.CAPTURE_MAX_HEIGHT; activeFps = Config.CAPTURE_FPS }
        }
        updateCaptureDimensions()
    }

    private fun updateCaptureDimensions() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val metrics = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(metrics)
        onDisplayDimensionsChanged?.invoke(metrics.widthPixels, metrics.heightPixels)
        val (w, h) = CaptureDimensionHelper.computeMacroblockAlignedSize(
            metrics.widthPixels, metrics.heightPixels, activeMaxW, activeMaxH
        )
        if (w == currentCaptureW && h == currentCaptureH && activeFps == currentCaptureFps) {
            return
        }
        currentCaptureW = w
        currentCaptureH = h
        currentCaptureFps = activeFps
        try {
            // Android 14/15 forbids calling createVirtualDisplay multiple times on one MediaProjection token.
            // SafeScreenCapturer resizes the single existing VirtualDisplay in place, and adaptOutputFormat adjusts output bounds/FPS.
            capturer?.changeCaptureFormat(w, h, activeFps)
            videoSource?.adaptOutputFormat(w, h, activeFps)
            android.util.Log.i("ScreenCaptureService", "Updated capture format: ${w}x${h}@${activeFps}")
        } catch (e: Exception) {
            android.util.Log.w("ScreenCaptureService", "Failed to change capture format: $e")
        }
    }

    private fun startForegroundInternal() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try { mgr.deleteNotificationChannel("screen_capture") } catch (_: Exception) {}
            val ch = NotificationChannel(CHANNEL, "Screen sharing (Silent)", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            mgr.createNotificationChannel(ch)
        }
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("StreamLink — Screen sharing live")
            .setContentText("Your screen is being shared. Open StreamLink to stop.")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    override fun onDestroy() {
        activeInstance = null
        try { orientationListener?.disable() } catch (_: Exception) {}
        orientationListener = null
        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            displayListener?.let { dm?.unregisterDisplayListener(it) }
        } catch (_: Exception) {}
        displayListener = null
        try { capturer?.stopCapture() } catch (_: Exception) {}
        capturer?.dispose()
        videoSource?.dispose()
        helper?.dispose()
        currentVideoTrack = null
        capturer = null; videoSource = null; helper = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL = "screen_capture_silent"
        private const val NOTIF_ID = 1001

        @JvmStatic var activeInstance: ScreenCaptureService? = null
        @JvmStatic var currentVideoTrack: VideoTrack? = null
        @JvmStatic var onTrackReady: ((VideoTrack) -> Unit)? = null
        @JvmStatic var onDisplayDimensionsChanged: ((Int, Int) -> Unit)? = null

        fun start(context: Context, resultData: Intent) {
            val i = Intent(context, ScreenCaptureService::class.java)
                .putExtra(EXTRA_RESULT_DATA, resultData)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                context.startForegroundService(i) else context.startService(i)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenCaptureService::class.java))
        }
    }
}

/**
 * Android 14/15-safe MediaProjection capturer that creates a single VirtualDisplay
 * and resizes it in-place on rotation or quality changes without calling createVirtualDisplay twice.
 */
private class SafeScreenCapturer(
    private val mediaProjectionPermissionResultData: Intent,
    private val densityDpi: Int,
    private val onProjectionStopped: () -> Unit
) : VideoCapturer {

    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var capturerObserver: CapturerObserver? = null
    private var applicationContext: Context? = null
    private var mediaProjectionManager: MediaProjectionManager? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var captureSurface: Surface? = null
    @Volatile private var isDisposed = false
    private var width = 0
    private var height = 0
    @Volatile private var minFrameIntervalNs = 30_000_000L
    private var lastFrameNs = 0L

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            onProjectionStopped()
        }
    }

    override fun initialize(
        helper: SurfaceTextureHelper,
        context: Context,
        observer: CapturerObserver
    ) {
        this.surfaceTextureHelper = helper
        this.applicationContext = context
        this.capturerObserver = observer
        this.mediaProjectionManager =
            context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        if (isDisposed) return
        this.width = width
        this.height = height
        this.minFrameIntervalNs = if (framerate > 0) (850_000_000L / framerate) else 28_000_000L
        val helper = surfaceTextureHelper ?: return
        val projMgr = mediaProjectionManager ?: return

        mediaProjection = projMgr.getMediaProjection(Activity.RESULT_OK, mediaProjectionPermissionResultData)
        val mp = mediaProjection
        if (mp == null) {
            capturerObserver?.onCapturerStarted(false)
            onProjectionStopped()
            return
        }
        mp.registerCallback(projectionCallback, helper.handler)
        helper.setTextureSize(width, height)
        val surf = Surface(helper.surfaceTexture)
        captureSurface = surf
        virtualDisplay = mp.createVirtualDisplay(
            "WebRTC_ScreenCapture",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surf,
            null,
            null
        )
        helper.startListening { frame ->
            val now = System.nanoTime()
            if (now - lastFrameNs < minFrameIntervalNs) {
                return@startListening
            }
            lastFrameNs = now
            capturerObserver?.onFrameCaptured(frame)
        }
        capturerObserver?.onCapturerStarted(true)
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        if (isDisposed) return
        this.width = width
        this.height = height
        this.minFrameIntervalNs = if (framerate > 0) (850_000_000L / framerate) else 28_000_000L
        val helper = surfaceTextureHelper ?: return
        helper.handler.post {
            if (isDisposed) return@post
            try {
                helper.setTextureSize(width, height)
                virtualDisplay?.resize(width, height, densityDpi)
            } catch (e: Exception) {
                android.util.Log.w("SafeScreenCapturer", "Resize error: $e")
            }
        }
    }

    override fun stopCapture() {
        val helper = surfaceTextureHelper ?: return
        ThreadUtils.invokeAtFrontUninterruptibly(helper.handler) {
            helper.stopListening()
            capturerObserver?.onCapturerStopped()
            try { virtualDisplay?.release() } catch (_: Exception) {}
            virtualDisplay = null
            try { captureSurface?.release() } catch (_: Exception) {}
            captureSurface = null
            try { mediaProjection?.unregisterCallback(projectionCallback) } catch (_: Exception) {}
            try { mediaProjection?.stop() } catch (_: Exception) {}
            mediaProjection = null
        }
    }

    override fun dispose() {
        isDisposed = true
    }

    override fun isScreencast(): Boolean = true
}
