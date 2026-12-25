package com.streamlink.android.webrtc

import android.content.Context
import com.streamlink.android.Config
import org.json.JSONArray
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Process-wide WebRTC singletons: EglBase + PeerConnectionFactory + cached ICE servers.
 * Preloading ICE servers avoids blocking signaling handshake when /api/turn is cold.
 */
object WebRtcCore {

    lateinit var eglBase: EglBase
        private set
    lateinit var factory: PeerConnectionFactory
        private set
    private var initialised = false

    @Volatile
    private var cachedIceServers: List<PeerConnection.IceServer>? = null
    @Volatile
    private var cacheTimestampMs: Long = 0L
    @Volatile
    private var cachedForUrl: String? = null

    fun init(context: Context) {
        Config.init(context)
        if (initialised) return
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions
                .builder(context.applicationContext)
                .createInitializationOptions()
        )
        eglBase = EglBase.create()
        val encoder = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        val decoder = DefaultVideoDecoderFactory(eglBase.eglBaseContext)
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoder)
            .setVideoDecoderFactory(decoder)
            .createPeerConnectionFactory()
        initialised = true
        preloadIceServers()
    }

    private val fallbackIce = listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("turn:openrelay.metered.ca:80")
            .setUsername("openrelayproject").setPassword("openrelayproject").createIceServer(),
        PeerConnection.IceServer.builder("turn:openrelay.metered.ca:443")
            .setUsername("openrelayproject").setPassword("openrelayproject").createIceServer()
    )

    fun invalidateCache() {
        cachedIceServers = null
        cacheTimestampMs = 0L
    }

    fun preloadIceServers() {
        thread { loadIceServers(forceRefresh = true) }
    }

    /** Background thread call — uses warm 10-minute cache to eliminate connection startup delay. */
    fun loadIceServers(forceRefresh: Boolean = false): List<PeerConnection.IceServer> {
        val now = System.currentTimeMillis()
        val url = Config.SERVER_URL
        val cached = cachedIceServers
        if (!forceRefresh && cached != null && cachedForUrl == url && (now - cacheTimestampMs) < 600_000L) {
            return cached
        }
        return try {
            val conn = (URL("$url/api/turn").openConnection() as HttpURLConnection).apply {
                connectTimeout = 3500
                readTimeout = 3500
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val arr = JSONArray(text)
            val list = ArrayList<PeerConnection.IceServer>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val urls = o.get("urls")
                val b = if (urls is String) {
                    PeerConnection.IceServer.builder(urls)
                } else {
                    PeerConnection.IceServer.builder(o.getJSONArray("urls").let { u ->
                        (0 until u.length()).map { u.getString(it) }
                    })
                }
                if (o.has("username")) b.setUsername(o.getString("username"))
                if (o.has("credential")) b.setPassword(o.getString("credential"))
                list.add(b.createIceServer())
            }
            val resolved = if (list.isEmpty()) fallbackIce else list
            cachedIceServers = resolved
            cachedForUrl = url
            cacheTimestampMs = System.currentTimeMillis()
            resolved
        } catch (_: Exception) {
            cachedIceServers ?: fallbackIce
        }
    }
}
