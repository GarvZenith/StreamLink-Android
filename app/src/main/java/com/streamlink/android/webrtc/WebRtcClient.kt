package com.streamlink.android.webrtc

import android.util.Log
import com.streamlink.android.Config
import com.streamlink.android.signaling.SignalingClient
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

data class VideoStatsSnapshot(
    val fps: Int = 0,
    val bitrateKbps: Int = 0,
    val rttMs: Int = 0,
    val packetsLost: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    val codec: String = "--"
)

/**
 * Pure JVM helper for pre-SDP ICE candidate buffering (unit-tested).
 */
class IceCandidateQueue<T> {
    private val queue = mutableListOf<T>()
    private var remoteDescriptionReady = false

    @Synchronized
    fun onRemoteDescriptionSet(drainAction: (T) -> Unit) {
        remoteDescriptionReady = true
        if (queue.isNotEmpty()) {
            for (c in queue) {
                drainAction(c)
            }
            queue.clear()
        }
    }

    @Synchronized
    fun enqueueOrApply(candidate: T, applyAction: (T) -> Unit): Boolean {
        return if (remoteDescriptionReady) {
            applyAction(candidate)
            true
        } else {
            queue.add(candidate)
            false
        }
    }

    @Synchronized
    fun reset() {
        remoteDescriptionReady = false
        queue.clear()
    }

    @Synchronized
    fun size(): Int = queue.size
}

/**
 * PeerConnection wrapper supporting both Host (screen + input/file/clipboard)
 * and Viewer (video rendering + remote control + stats + options).
 */
class WebRtcClient(
    private val isHost: Boolean,
    private val remoteId: String,
    private val iceServers: List<PeerConnection.IceServer>,
    private val signaling: SignalingClient,
    private val localVideoTrack: VideoTrack?,
    private val onRemoteVideoTrack: (VideoTrack) -> Unit,
    private val onInputEvent: (JSONObject) -> Unit,
    private val onFileChannel: (DataChannel) -> Unit,
    private val onConnectionState: (String) -> Unit
) {
    private var pc: PeerConnection? = null
    private var inputChannel: DataChannel? = null
    private val iceQueue = IceCandidateQueue<IceCandidate>()

    private var lastBytesTotal: Long = 0L
    private var lastStatsTimeMs: Long = 0L
    private var targetBitrateBps: Int = Config.VIDEO_MAX_BITRATE
    private var targetFps: Int = Config.CAPTURE_FPS

    private val pcObserver = object : PeerConnection.Observer {
        override fun onIceCandidate(c: IceCandidate) { signaling.sendIce(remoteId, c) }
        override fun onIceCandidatesRemoved(cs: Array<out IceCandidate>?) {}
        override fun onAddStream(s: MediaStream?) {}
        override fun onRemoveStream(s: MediaStream?) {}
        override fun onRenegotiationNeeded() {}
        override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
        override fun onConnectionChange(s: PeerConnection.PeerConnectionState) {
            onConnectionState(s.name)
        }
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>?) {
            (receiver.track() as? VideoTrack)?.let { onRemoteVideoTrack(it) }
        }
        override fun onDataChannel(dc: DataChannel) {
            when (dc.label()) {
                "file" -> onFileChannel(dc)
                else -> {
                    inputChannel = dc
                    wireInputChannel(dc)
                }
            }
        }
    }

    private fun buildPc() {
        iceQueue.reset()
        val cfg = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        }
        pc = WebRtcCore.factory.createPeerConnection(cfg, pcObserver)
    }

    fun startAsHost(quality: String = "720p") {
        setTargetQuality(quality)
        buildPc()
        val p = pc ?: return
        localVideoTrack?.let { p.addTrack(it, listOf("stream0")) }

        inputChannel = p.createDataChannel("remote-input", DataChannel.Init().apply { ordered = true })
        wireInputChannel(inputChannel!!)
        onFileChannel(p.createDataChannel("file", DataChannel.Init().apply { ordered = true }))

        preferHardwareH264(p)
        applyVideoBitrate(p)

        p.createOffer(SimpleSdpObserver(onCreate = { sdp ->
            p.setLocalDescription(SimpleSdpObserver(onSet = {
                applyVideoBitrate(p)
            }), sdp)
            signaling.sendOffer(remoteId, sdp)
        }), MediaConstraints())
    }

    fun onRemoteOffer(sdp: SessionDescription) {
        buildPc()
        val p = pc ?: return
        p.setRemoteDescription(
            SimpleSdpObserver(
                onSet = {
                    iceQueue.onRemoteDescriptionSet { cand ->
                        try { p.addIceCandidate(cand) } catch (e: Exception) {
                            Log.w(TAG, "Failed to add queued ICE candidate: $e")
                        }
                    }
                    p.createAnswer(SimpleSdpObserver(onCreate = { ans ->
                        p.setLocalDescription(SimpleSdpObserver(), ans)
                        signaling.sendAnswer(remoteId, ans)
                    }), MediaConstraints())
                },
                onError = { err -> Log.e(TAG, "setRemoteDescription (offer) failed: $err") }
            ),
            sdp
        )
    }

    fun onRemoteAnswer(sdp: SessionDescription) {
        val p = pc ?: return
        p.setRemoteDescription(
            SimpleSdpObserver(
                onSet = {
                    iceQueue.onRemoteDescriptionSet { cand ->
                        try { p.addIceCandidate(cand) } catch (e: Exception) {
                            Log.w(TAG, "Failed to add queued ICE candidate: $e")
                        }
                    }
                    pc?.let { applyVideoBitrate(it) }
                },
                onError = { err -> Log.e(TAG, "setRemoteDescription (answer) failed: $err") }
            ),
            sdp
        )
    }

    fun onRemoteIce(c: IceCandidate) {
        val p = pc
        if (p == null) {
            iceQueue.enqueueOrApply(c) {}
            return
        }
        val applied = iceQueue.enqueueOrApply(c) { cand ->
            try { p.addIceCandidate(cand) } catch (e: Exception) {
                Log.w(TAG, "Failed to add ICE candidate: $e")
            }
        }
        if (!applied) {
            Log.d(TAG, "Queued ICE candidate (remote SDP not ready yet): ${c.sdpMid}:${c.sdpMLineIndex}")
        }
    }

    fun setTargetQuality(quality: String) {
        when (quality) {
            "1080p" -> { targetBitrateBps = 2_500_000; targetFps = 30 }
            "low-latency" -> { targetBitrateBps = 1_000_000; targetFps = 30 }
            else -> { targetBitrateBps = Config.VIDEO_MAX_BITRATE; targetFps = Config.CAPTURE_FPS }
        }
        pc?.let { applyVideoBitrate(it) }
    }

    fun sendInput(event: JSONObject) {
        val ch = inputChannel
        if (ch != null && ch.state() == DataChannel.State.OPEN) {
            val bytes = event.toString().toByteArray(StandardCharsets.UTF_8)
            ch.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
        } else {
            signaling.sendRelayInput(remoteId, event)
        }
    }

    fun sendText(text: String) {
        sendInput(JSONObject().put("type", "text").put("text", text))
    }

    fun sendKeyCombo(codes: List<String>) {
        val arr = JSONArray()
        codes.forEach { arr.put(it) }
        sendInput(JSONObject().put("type", "key_combo").put("codes", arr))
    }

    fun sendClipboard(text: String) {
        sendInput(JSONObject().put("type", "clipboard").put("text", text))
    }

    fun switchDisplay(displayIndex: Int) {
        sendInput(JSONObject().put("type", "switch-display").put("displayIndex", displayIndex))
    }

    fun sendStreamOptions(codec: String, maxFps: Int, highQualityColor: Boolean, quality: String = "1080p") {
        sendInput(
            JSONObject()
                .put("type", "stream-options")
                .put("quality", quality)
                .put("codec", codec)
                .put("maxFps", maxFps)
                .put("highQualityColor", highQualityColor)
        )
    }

    fun getConnectionStats(callback: (VideoStatsSnapshot) -> Unit) {
        val p = pc ?: return
        p.getStats { report ->
            var fps = 0
            var width = 0
            var height = 0
            var packetsLost = 0L
            var rttMs = 0
            var bitrateKbps = 0
            var codecName = "--"

            val codecsById = HashMap<String, String>()
            var selectedPairId: String? = null
            var videoCodecId: String? = null

            for ((id, stats) in report.statsMap) {
                if (stats.type == "codec") {
                    val mime = stats.members["mimeType"]?.toString()
                    if (mime != null && mime.startsWith("video/", ignoreCase = true)) {
                        codecsById[id] = mime.substringAfter("/")
                    }
                } else if (stats.type == "transport") {
                    selectedPairId = stats.members["selectedCandidatePairId"]?.toString()
                }
            }

            for ((id, stats) in report.statsMap) {
                val kind = stats.members["kind"]?.toString() ?: stats.members["mediaType"]?.toString()
                val isVideoInbound = !isHost && stats.type == "inbound-rtp" && kind == "video"
                val isVideoOutbound = isHost && stats.type == "outbound-rtp" && kind == "video"

                if (isVideoInbound || isVideoOutbound) {
                    fps = (stats.members["framesPerSecond"] as? Number)?.toInt() ?: fps
                    width = (stats.members["frameWidth"] as? Number)?.toInt() ?: width
                    height = (stats.members["frameHeight"] as? Number)?.toInt() ?: height
                    packetsLost = (stats.members["packetsLost"] as? Number)?.toLong() ?: packetsLost
                    videoCodecId = stats.members["codecId"]?.toString() ?: videoCodecId

                    val bytesKey = if (isHost) "bytesSent" else "bytesReceived"
                    val bytes = (stats.members[bytesKey] as? Number)?.toLong() ?: 0L
                    val tsMs = (stats.timestampUs / 1000.0).toLong()
                    if (lastStatsTimeMs > 0 && bytes >= lastBytesTotal && tsMs > lastStatsTimeMs) {
                        val dtSec = (tsMs - lastStatsTimeMs) / 1000.0
                        if (dtSec > 0.05) {
                            bitrateKbps = (((bytes - lastBytesTotal) * 8.0) / (dtSec * 1000.0)).toInt()
                        }
                    }
                    lastBytesTotal = bytes
                    lastStatsTimeMs = tsMs
                }

                if (stats.type == "candidate-pair") {
                    val state = stats.members["state"]?.toString()
                    val nominated = stats.members["nominated"] == true
                    if (id == selectedPairId || (selectedPairId == null && state == "succeeded" && nominated)) {
                        val rttSec = (stats.members["currentRoundTripTime"] as? Number)?.toDouble()
                        if (rttSec != null) {
                            rttMs = (rttSec * 1000.0).toInt()
                        }
                    }
                }
            }

            if (videoCodecId != null && codecsById.containsKey(videoCodecId)) {
                codecName = codecsById[videoCodecId] ?: "--"
            }

            callback(VideoStatsSnapshot(fps, bitrateKbps, rttMs, packetsLost, width, height, codecName))
        }
    }

    private fun wireInputChannel(dc: DataChannel) {
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(prev: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (buffer.binary) return
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                try {
                    onInputEvent(JSONObject(String(bytes, StandardCharsets.UTF_8)))
                } catch (e: Exception) {
                    Log.w(TAG, "bad input json: $e")
                }
            }
        })
    }

    private fun preferHardwareH264(p: PeerConnection) {
        try {
            val caps = WebRtcCore.factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
            val codecs = caps.codecs ?: return
            val h264 = codecs.filter { it.mimeType.equals("video/H264", ignoreCase = true) }
            if (h264.isEmpty()) return
            val ordered = h264 + codecs.filterNot { it.mimeType.equals("video/H264", ignoreCase = true) }
            p.transceivers.firstOrNull {
                it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO || it.sender.track()?.kind() == "video"
            }?.setCodecPreferences(ordered)
        } catch (e: Exception) {
            Log.w(TAG, "preferHardwareH264 skipped: $e")
        }
    }

    private fun applyVideoBitrate(p: PeerConnection) {
        try {
            val sender = p.senders.firstOrNull { it.track()?.kind() == "video" } ?: return
            val params = sender.parameters
            if (params.encodings.isEmpty()) {
                params.encodings.add(RtpParameters.Encoding(null, true, null))
            }
            params.encodings[0].maxBitrateBps = targetBitrateBps
            params.encodings[0].minBitrateBps = 250_000
            params.encodings[0].maxFramerate = targetFps
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            sender.parameters = params
            Log.i(TAG, "Applied low-latency video parameters: maxBitrate=$targetBitrateBps, fps=$targetFps")
        } catch (e: Exception) {
            Log.w(TAG, "bitrate: $e")
        }
    }

    fun close() {
        iceQueue.reset()
        try { inputChannel?.close() } catch (_: Exception) {}
        try { pc?.close(); pc?.dispose() } catch (_: Exception) {}
        inputChannel = null
        pc = null
    }

    companion object { private const val TAG = "WebRtcClient" }
}
