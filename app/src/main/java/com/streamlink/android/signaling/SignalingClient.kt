package com.streamlink.android.signaling

import android.util.Log
import com.streamlink.android.Config
import io.socket.client.Ack
import io.socket.client.IO
import io.socket.client.Socket
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.SessionDescription
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Signaling wrapper — compatible with StreamLink server (server/server.js),
 * web viewer (client/app.js), and Electron Windows Host (host-app/).
 */
class SignalingClient(private val listener: Listener) {

    interface Listener {
        fun onConnected()
        fun onDisconnected()
        fun onViewerConnected(viewerId: String, deviceType: String, quality: String = "720p")
        fun onRemoteOffer(senderId: String, sdp: SessionDescription)
        fun onRemoteAnswer(senderId: String, sdp: SessionDescription)
        fun onRemoteIce(senderId: String, candidate: IceCandidate)
        fun onHostDisconnected(reason: String = "REMOTE_HOST_DISCONNECT")
        fun onConnectionError(error: String) {}
        fun onHostReconnecting(timeoutSec: Int) {}
        fun onHostResumed() {}
        fun onViewerDisconnected(viewerId: String, reason: String = "LOCAL_USER_DISCONNECT")
        fun onQualityPreference(quality: String) {}
        fun onRelayInput(senderId: String, eventData: JSONObject)
        fun onFleetDevices(devices: JSONArray) {}
        fun onFleetRoomReady(deviceId: String, roomId: String) {}
    }

    private var socket: Socket? = null
    var roomId: String? = null
        private set
    private var keepAlive: Thread? = null

    fun connect() {
        thread {
            // Wake sleeping cloud servers (e.g. Render free tier) cleanly before Socket.IO connect
            try {
                val c = (URL("${Config.SERVER_URL}/health").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000; readTimeout = 8000; requestMethod = "GET"
                }
                c.responseCode
                c.disconnect()
            } catch (_: Exception) {}

            val opts = IO.Options().apply {
                transports = arrayOf("polling", "websocket")
                timeout = 45000
                reconnection = true
                reconnectionAttempts = Int.MAX_VALUE
                reconnectionDelay = 1500
            }
            val s = IO.socket(Config.SERVER_URL, opts)
            socket = s

            s.on(Socket.EVENT_CONNECT) { listener.onConnected(); startKeepAlive() }
            s.on(Socket.EVENT_CONNECT_ERROR) { a ->
                val err = a.getOrNull(0)?.toString() ?: "Retrying server..."
                Log.w("SignalingClient", "Connect error to ${Config.SERVER_URL}: $err")
                listener.onConnectionError(err)
            }
            s.on(Socket.EVENT_DISCONNECT) { listener.onDisconnected(); stopKeepAlive() }

        s.on("signal-offer") { a ->
            val o = a.getOrNull(0) as? JSONObject ?: return@on
            val sender = o.optString("senderId")
            val offer = o.optJSONObject("offer") ?: return@on
            listener.onRemoteOffer(
                sender,
                SessionDescription(SessionDescription.Type.OFFER, offer.optString("sdp"))
            )
        }
        s.on("signal-answer") { a ->
            val o = a.getOrNull(0) as? JSONObject ?: return@on
            val sender = o.optString("senderId")
            val ans = o.optJSONObject("answer") ?: return@on
            listener.onRemoteAnswer(
                sender,
                SessionDescription(SessionDescription.Type.ANSWER, ans.optString("sdp"))
            )
        }
        s.on("signal-ice") { a ->
            val o = a.getOrNull(0) as? JSONObject ?: return@on
            val sender = o.optString("senderId")
            val c = o.optJSONObject("candidate") ?: return@on
            if (c.has("candidate") && !c.isNull("candidate")) {
                listener.onRemoteIce(
                    sender,
                    IceCandidate(
                        if (c.isNull("sdpMid")) "" else c.optString("sdpMid", ""),
                        c.optInt("sdpMLineIndex", 0),
                        c.getString("candidate")
                    )
                )
            }
        }
        s.on("viewer-connected") { a ->
            val o = a.getOrNull(0) as? JSONObject ?: return@on
            listener.onViewerConnected(
                o.optString("viewerId"),
                o.optString("deviceType", "Remote"),
                o.optString("quality", "720p")
            )
        }
        s.on("host-reconnecting") { a ->
            val o = a.getOrNull(0) as? JSONObject
            listener.onHostReconnecting(o?.optInt("timeoutSec", 30) ?: 30)
        }
        s.on("host-resumed") { listener.onHostResumed() }
        s.on("host-disconnected") { a ->
            val o = a.getOrNull(0) as? JSONObject
            listener.onHostDisconnected(o?.optString("reason", "REMOTE_HOST_DISCONNECT") ?: "REMOTE_HOST_DISCONNECT")
        }
        s.on("viewer-disconnected") { a ->
            val o = a.getOrNull(0) as? JSONObject
            listener.onViewerDisconnected(
                o?.optString("viewerId") ?: "",
                o?.optString("reason", "LOCAL_USER_DISCONNECT") ?: "LOCAL_USER_DISCONNECT"
            )
        }
        s.on("quality-preference") { a ->
            val o = a.getOrNull(0) as? JSONObject ?: return@on
            listener.onQualityPreference(o.optString("quality", "720p"))
        }
        s.on("remote-input-event") { a ->
            val o = a.getOrNull(0) as? JSONObject ?: return@on
            val ed = o.optJSONObject("eventData") ?: return@on
            listener.onRelayInput(o.optString("senderId"), ed)
        }
        s.on("fleet-devices") { a ->
            val o = a.getOrNull(0) as? JSONObject ?: return@on
            val arr = o.optJSONArray("devices") ?: JSONArray()
            listener.onFleetDevices(arr)
        }
        s.on("fleet-room-ready") { a ->
            val o = a.getOrNull(0) as? JSONObject ?: return@on
            listener.onFleetRoomReady(o.optString("deviceId"), o.optString("roomId"))
        }
        s.connect()
        }
    }

    fun registerFleet(
        fleetKey: String,
        deviceId: String,
        deviceName: String,
        platform: String = "android",
        role: String = "main",
        sharing: Boolean = false,
        osVersion: String = "",
        capabilities: List<String> = emptyList(),
        cb: ((JSONArray?) -> Unit)? = null
    ) {
        val caps = JSONArray()
        capabilities.forEach { caps.put(it) }
        val payload = JSONObject()
            .put("fleetKey", fleetKey)
            .put("deviceId", deviceId)
            .put("deviceName", deviceName)
            .put("platform", platform)
            .put("role", role)
            .put("sharing", sharing)
            .put("roomId", deviceId)
            .put("osVersion", osVersion)
            .put("capabilities", caps)
        socket?.emit("fleet-register", payload, Ack { res ->
            val r = res.getOrNull(0) as? JSONObject
            cb?.invoke(r?.optJSONArray("devices"))
        })
    }

    fun requestFleetShare(fleetKey: String, targetDeviceId: String, requesterName: String, quality: String = "720p", cb: ((Boolean, String?, Boolean) -> Unit)? = null) {
        val payload = JSONObject()
            .put("fleetKey", fleetKey)
            .put("targetDeviceId", targetDeviceId)
            .put("requesterName", requesterName)
            .put("quality", quality)
        socket?.emit("fleet-request-share", payload, Ack { res ->
            val r = res.getOrNull(0) as? JSONObject
            cb?.invoke(r?.optBoolean("success") == true, r?.optString("roomId"), r?.optBoolean("alreadySharing") == true)
        })
    }

    /** HOST: create or resume room with optional permanent 6-digit code. */
    fun createRoom(
        deviceType: String,
        deviceName: String,
        requestedId: String?,
        cb: (Boolean, String?) -> Unit
    ) {
        val payload = JSONObject()
            .put("deviceType", deviceType)
            .put("deviceName", deviceName)
        if (requestedId != null) payload.put("roomId", requestedId)
        socket?.emit("create-room", payload, Ack { res ->
            val r = res.getOrNull(0) as? JSONObject
            if (r?.optBoolean("success") == true) {
                roomId = r.getString("roomId")
                cb(true, roomId)
            } else {
                cb(false, null)
            }
        })
    }

    /** VIEWER: join room with optional quality preset and options. */
    fun joinRoom(
        code: String,
        deviceType: String,
        quality: String = "1080p",
        options: JSONObject? = null,
        cb: (Boolean, String?) -> Unit
    ) {
        val payload = JSONObject()
            .put("roomId", code)
            .put("deviceType", deviceType)
            .put("quality", quality)
        if (options != null) payload.put("options", options)
        socket?.emit("join-room", payload, Ack { res ->
            val r = res.getOrNull(0) as? JSONObject
            if (r?.optBoolean("success") == true) {
                roomId = r.getString("roomId")
                cb(true, r.optString("hostDeviceName", "Device"))
            } else {
                cb(false, r?.optString("error"))
            }
        })
    }

    fun leaveRoom(reason: String = "LOCAL_USER_DISCONNECT") {
        val rid = roomId ?: return
        socket?.emit("leave-room", JSONObject().put("roomId", rid).put("reason", reason))
        roomId = null
    }

    fun stopHosting(reason: String = "HOST_STOPPED_SHARING") {
        val rid = roomId ?: return
        socket?.emit("stop-hosting", JSONObject().put("roomId", rid).put("reason", reason))
        roomId = null
    }

    fun sendOffer(targetId: String, sdp: SessionDescription) =
        socket?.emit("signal-offer", JSONObject().put("targetId", targetId).put("offer", sdpJson(sdp)))

    fun sendAnswer(targetId: String, sdp: SessionDescription) =
        socket?.emit("signal-answer", JSONObject().put("targetId", targetId).put("answer", sdpJson(sdp)))

    fun sendIce(targetId: String, c: IceCandidate) =
        socket?.emit(
            "signal-ice",
            JSONObject().put("targetId", targetId).put(
                "candidate",
                JSONObject()
                    .put("candidate", c.sdp)
                    .put("sdpMid", c.sdpMid)
                    .put("sdpMLineIndex", c.sdpMLineIndex)
            )
        )

    fun sendRelayInput(targetId: String?, eventData: JSONObject) =
        socket?.emit("input-event", JSONObject().put("targetId", targetId).put("eventData", eventData))

    private fun sdpJson(sdp: SessionDescription) = JSONObject()
        .put("type", sdp.type.canonicalForm())
        .put("sdp", sdp.description)

    private fun startKeepAlive() {
        stopKeepAlive()
        keepAlive = Thread {
            try {
                while (!Thread.currentThread().isInterrupted) {
                    Thread.sleep(15000)
                    socket?.emit("keep-alive-ping")
                }
            } catch (_: InterruptedException) {}
        }.also { it.isDaemon = true; it.start() }
    }

    private fun stopKeepAlive() { keepAlive?.interrupt(); keepAlive = null }

    fun disconnect() {
        stopKeepAlive()
        try { socket?.disconnect(); socket?.off() } catch (e: Exception) { Log.w(TAG, "$e") }
        socket = null
    }

    companion object { private const val TAG = "SignalingClient" }
}
