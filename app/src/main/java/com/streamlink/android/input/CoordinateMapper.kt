package com.streamlink.android.input

import kotlin.math.max
import kotlin.math.min

/**
 * Computes exact remote desktop coordinates from Android touch events while accounting
 * for video aspect ratio, letterboxing/pillarboxing, zoom scale, and pan offsets.
 */
class CoordinateMapper {

    data class VideoBounds(
        val offsetX: Float,
        val offsetY: Float,
        val renderedWidth: Float,
        val renderedHeight: Float
    )

    var viewWidth: Float = 0f
    var viewHeight: Float = 0f
    var videoWidth: Float = 1920f
    var videoHeight: Float = 1080f
    var scaleToFit: Boolean = true
    var zoomScale: Float = 1f
    var panX: Float = 0f
    var panY: Float = 0f

    // Virtual cursor position in normalized [0..1] remote desktop coordinates for Touchpad mode
    var cursorXPercent: Float = 0.5f
    var cursorYPercent: Float = 0.5f

    fun updateViewSize(w: Float, h: Float) {
        if (w > 0f && h > 0f) {
            viewWidth = w
            viewHeight = h
        }
    }

    fun updateVideoSize(w: Float, h: Float) {
        if (w > 0f && h > 0f) {
            videoWidth = w
            videoHeight = h
        }
    }

    fun getVideoBounds(): VideoBounds {
        if (viewWidth <= 0f || viewHeight <= 0f || videoWidth <= 0f || videoHeight <= 0f) {
            return VideoBounds(0f, 0f, max(1f, viewWidth), max(1f, viewHeight))
        }

        val viewRatio = viewWidth / viewHeight
        val videoRatio = videoWidth / videoHeight

        val baseW: Float
        val baseH: Float
        if (scaleToFit) {
            if (viewRatio > videoRatio) {
                baseH = viewHeight
                baseW = viewHeight * videoRatio
            } else {
                baseW = viewWidth
                baseH = viewWidth / videoRatio
            }
        } else {
            // Fill mode
            if (viewRatio > videoRatio) {
                baseW = viewWidth
                baseH = viewWidth / videoRatio
            } else {
                baseH = viewHeight
                baseW = viewHeight * videoRatio
            }
        }

        val scaledW = baseW * zoomScale
        val scaledH = baseH * zoomScale
        val offsetX = (viewWidth - scaledW) / 2f + panX
        val offsetY = (viewHeight - scaledH) / 2f + panY

        return VideoBounds(offsetX, offsetY, scaledW, scaledH)
    }

    /**
     * Maps a direct touch point (touchX, touchY) on the view into normalized [0f..1f]
     * coordinates inside the remote video content.
     */
    fun mapDirectTouch(touchX: Float, touchY: Float): Pair<Float, Float> {
        val b = getVideoBounds()
        val xPct = ((touchX - b.offsetX) / b.renderedWidth).coerceIn(0f, 1f)
        val yPct = ((touchY - b.offsetY) / b.renderedHeight).coerceIn(0f, 1f)
        return Pair(xPct, yPct)
    }

    /**
     * Applies relative finger delta (dxPx, dyPx) to the virtual touchpad cursor using
     * configured sensitivity and returns updated normalized [0f..1f] coordinates.
     */
    fun applyTouchpadDelta(dxPx: Float, dyPx: Float, sensitivity: Float = 1.35f): Pair<Float, Float> {
        val b = getVideoBounds()
        val refW = max(200f, b.renderedWidth)
        val refH = max(200f, b.renderedHeight)
        cursorXPercent = (cursorXPercent + (dxPx * sensitivity) / refW).coerceIn(0f, 1f)
        cursorYPercent = (cursorYPercent + (dyPx * sensitivity) / refH).coerceIn(0f, 1f)
        return Pair(cursorXPercent, cursorYPercent)
    }

    /**
     * Clamps pan offsets strictly to viewport overflow so the zoomed video never drifts
     * inside letterbox margins or slides vertically when the scaled height still fits on screen.
     */
    fun clampPan(viewW: Float, viewH: Float, surfaceW: Float, surfaceH: Float) {
        val scaledW = surfaceW * zoomScale
        val scaledH = surfaceH * zoomScale
        val maxPanX = max(0f, (scaledW - max(1f, viewW)) / 2f)
        val maxPanY = max(0f, (scaledH - max(1f, viewH)) / 2f)
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)
    }

    /**
     * Updates zoom scale while keeping (focusX, focusY) anchored in place, then clamps pan.
     */
    fun applyZoomAroundFocus(
        newScale: Float,
        focusX: Float,
        focusY: Float,
        viewW: Float,
        viewH: Float,
        surfaceW: Float,
        surfaceH: Float
    ) {
        val oldScale = zoomScale
        val clampedScale = newScale.coerceIn(1f, 4f)
        if (clampedScale <= 1.02f) {
            zoomScale = 1f
            panX = 0f
            panY = 0f
            return
        }
        val cx = viewW / 2f
        val cy = viewH / 2f
        val fx = focusX - cx
        val fy = focusY - cy
        val ratio = clampedScale / max(0.01f, oldScale)
        panX = fx - (fx - panX) * ratio
        panY = fy - (fy - panY) * ratio
        zoomScale = clampedScale
        clampPan(viewW, viewH, surfaceW, surfaceH)
    }

    /**
     * Returns the view pixel coordinate (x, y) corresponding to the current virtual cursor.
     */
    fun getCursorViewPosition(): Pair<Float, Float> {
        val b = getVideoBounds()
        val vx = b.offsetX + cursorXPercent * b.renderedWidth
        val vy = b.offsetY + cursorYPercent * b.renderedHeight
        return Pair(vx, vy)
    }
}
