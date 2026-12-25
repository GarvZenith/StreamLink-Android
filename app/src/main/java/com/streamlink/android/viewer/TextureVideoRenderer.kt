package com.streamlink.android.viewer

import android.content.Context
import android.graphics.SurfaceTexture
import android.util.AttributeSet
import android.view.TextureView
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.RendererCommon
import org.webrtc.ThreadUtils
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.util.concurrent.CountDownLatch

/**
 * Hardware-accelerated TextureView WebRTC VideoSink using EglRenderer.
 * Unlike SurfaceViewRenderer, TextureView participates cleanly in View transforms
 * (scaleX/scaleY, translationX/translationY) without SurfaceFlinger half-black clipping.
 */
class TextureVideoRenderer @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : TextureView(context, attrs), TextureView.SurfaceTextureListener, VideoSink {

    private val eglRenderer = EglRenderer("StreamLinkTexture")
    private val videoLayoutMeasure = RendererCommon.VideoLayoutMeasure()
    private var rendererEvents: RendererCommon.RendererEvents? = null
    private var isFirstFrameRendered = false
    private var rotatedFrameWidth = 0
    private var rotatedFrameHeight = 0
    private var frameRotation = 0
    private var surfaceAvailable = false

    init {
        surfaceTextureListener = this
    }

    fun init(sharedContext: EglBase.Context, events: RendererCommon.RendererEvents?) {
        ThreadUtils.checkIsOnMainThread()
        this.rendererEvents = events
        synchronized(this) {
            isFirstFrameRendered = false
            rotatedFrameWidth = 0
            rotatedFrameHeight = 0
            frameRotation = 0
        }
        eglRenderer.init(sharedContext, EglBase.CONFIG_PLAIN, GlRectDrawer())
        if (surfaceAvailable && surfaceTexture != null) {
            eglRenderer.createEglSurface(surfaceTexture)
        }
    }

    fun setScalingType(scalingType: RendererCommon.ScalingType) {
        ThreadUtils.checkIsOnMainThread()
        videoLayoutMeasure.setScalingType(scalingType)
        requestLayout()
    }

    fun setEnableHardwareScaler(@Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // TextureView uses GPU texture scaling cleanly without changing underlying buffer bounds
    }

    fun release() {
        eglRenderer.release()
    }

    override fun onFrame(frame: VideoFrame) {
        updateFrameDimensionsAndReportEvents(frame)
        eglRenderer.onFrame(frame)
    }

    private fun updateFrameDimensionsAndReportEvents(frame: VideoFrame) {
        synchronized(this) {
            if (!isFirstFrameRendered) {
                isFirstFrameRendered = true
                rendererEvents?.onFirstFrameRendered()
            }
            if (rotatedFrameWidth != frame.rotatedWidth ||
                rotatedFrameHeight != frame.rotatedHeight ||
                frameRotation != frame.rotation
            ) {
                rotatedFrameWidth = frame.rotatedWidth
                rotatedFrameHeight = frame.rotatedHeight
                frameRotation = frame.rotation
                rendererEvents?.onFrameResolutionChanged(
                    frame.buffer.width,
                    frame.buffer.height,
                    frame.rotation
                )
                post { requestLayout() }
            }
        }
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        ThreadUtils.checkIsOnMainThread()
        val size = videoLayoutMeasure.measure(widthSpec, heightSpec, rotatedFrameWidth, rotatedFrameHeight)
        setMeasuredDimension(size.x, size.y)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val w = right - left
        val h = bottom - top
        if (h > 0) {
            eglRenderer.setLayoutAspectRatio(w / h.toFloat())
        }
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        ThreadUtils.checkIsOnMainThread()
        surfaceAvailable = true
        eglRenderer.createEglSurface(surface)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        ThreadUtils.checkIsOnMainThread()
        surfaceAvailable = false
        val latch = CountDownLatch(1)
        eglRenderer.releaseEglSurface { latch.countDown() }
        ThreadUtils.awaitUninterruptibly(latch)
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
}
