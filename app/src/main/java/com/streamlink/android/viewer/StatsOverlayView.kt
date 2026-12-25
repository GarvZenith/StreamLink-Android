package com.streamlink.android.viewer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.streamlink.android.webrtc.VideoStatsSnapshot

/**
 * "Stats for nerds" live overlay displaying actual WebRTC telemetry
 * (resolution, FPS, RTT, bitrate, packet loss, codec) and a rolling bitrate sparkline graph.
 */
class StatsOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(205, 18, 22, 30)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 56, 189, 248)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 30f
        isSubpixelText = true
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#93C5FD")
        textSize = 26f
    }
    private val gridPaint = Paint().apply {
        color = Color.argb(45, 255, 255, 255)
        strokeWidth = 1f
    }
    private val bitrateLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }
    private val fpsLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#34D399")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    private val bitrateHistory = ArrayDeque<Int>()
    private val fpsHistory = ArrayDeque<Int>()
    private var latest = VideoStatsSnapshot()
    private val pathBitrate = Path()
    private val pathFps = Path()

    fun pushStats(snapshot: VideoStatsSnapshot) {
        latest = snapshot
        if (bitrateHistory.size >= 40) bitrateHistory.removeFirst()
        bitrateHistory.addLast(snapshot.bitrateKbps)
        if (fpsHistory.size >= 40) fpsHistory.removeFirst()
        fpsHistory.addLast(snapshot.fps)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRoundRect(0f, 0f, w, h, 16f, 16f, bgPaint)
        canvas.drawRoundRect(1f, 1f, w - 1f, h - 1f, 16f, 16f, borderPaint)

        val pad = 18f
        val line1 = "Stats for nerds (${latest.codec})   ${latest.width}x${latest.height}"
        val bitLabel = if (latest.bitrateKbps >= 1000) {
            String.format("%.1f Mbps", latest.bitrateKbps / 1000f)
        } else {
            "${latest.bitrateKbps} kbps"
        }
        val line2 = "FPS: ${latest.fps}  |  Bitrate: $bitLabel  |  RTT: ${latest.rttMs} ms  |  Loss: ${latest.packetsLost}"

        canvas.drawText(line1, pad, pad + 26f, subTextPaint)
        canvas.drawText(line2, pad, pad + 62f, textPaint)

        val graphTop = pad + 82f
        val graphBottom = h - pad
        val graphLeft = pad
        val graphRight = w - pad
        val gw = graphRight - graphLeft
        val gh = graphBottom - graphTop
        if (gh <= 12f || gw <= 20f) return

        canvas.drawLine(graphLeft, graphTop, graphRight, graphTop, gridPaint)
        canvas.drawLine(graphLeft, (graphTop + graphBottom) / 2f, graphRight, (graphTop + graphBottom) / 2f, gridPaint)
        canvas.drawLine(graphLeft, graphBottom, graphRight, graphBottom, gridPaint)

        if (bitrateHistory.size >= 2) {
            val maxBit = maxOf(500, bitrateHistory.maxOrNull() ?: 2000).toFloat()
            pathBitrate.reset()
            bitrateHistory.forEachIndexed { idx, v ->
                val x = graphLeft + (idx.toFloat() / (bitrateHistory.size - 1)) * gw
                val y = graphBottom - (v.coerceAtLeast(0) / maxBit) * gh
                if (idx == 0) pathBitrate.moveTo(x, y) else pathBitrate.lineTo(x, y)
            }
            canvas.drawPath(pathBitrate, bitrateLinePaint)
        }

        if (fpsHistory.size >= 2) {
            val maxFps = 60f
            pathFps.reset()
            fpsHistory.forEachIndexed { idx, v ->
                val x = graphLeft + (idx.toFloat() / (fpsHistory.size - 1)) * gw
                val y = graphBottom - (v.coerceIn(0, 60) / maxFps) * gh
                if (idx == 0) pathFps.moveTo(x, y) else pathFps.lineTo(x, y)
            }
            canvas.drawPath(pathFps, fpsLinePaint)
        }
    }
}
