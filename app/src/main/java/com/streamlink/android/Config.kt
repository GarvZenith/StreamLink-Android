package com.streamlink.android

import android.content.Context

/**
 * App-wide configuration. Supports switching between the cloud signaling server
 * and a custom local/Wi-Fi server URL without rebuilding the APK.
 */
object Config {
    const val DEFAULT_SERVER_URL = "https://streamlink-server.onrender.com"
    const val DEFAULT_FLEET_KEY = "STREAMLINK-HOME"
    private const val PREFS_NAME = "streamlink_prefs"
    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_FLEET_KEY = "fleet_key"

    @Volatile
    var SERVER_URL: String = DEFAULT_SERVER_URL
        private set

    @Volatile
    var FLEET_KEY: String = DEFAULT_FLEET_KEY
        private set

    fun init(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL)?.trim()?.trimEnd('/')
        SERVER_URL = if (!saved.isNullOrEmpty()) saved else DEFAULT_SERVER_URL
        val savedFleet = prefs.getString(KEY_FLEET_KEY, DEFAULT_FLEET_KEY)?.trim()?.uppercase()
        FLEET_KEY = if (!savedFleet.isNullOrEmpty()) savedFleet else DEFAULT_FLEET_KEY
    }

    fun getServerUrl(context: Context): String {
        init(context)
        return SERVER_URL
    }

    fun setServerUrl(context: Context, url: String): String {
        val cleaned = url.trim().trimEnd('/')
        val valid = if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) cleaned else DEFAULT_SERVER_URL
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_SERVER_URL, valid).apply()
        SERVER_URL = valid
        return valid
    }

    fun setFleetKey(context: Context, fleetKey: String): String {
        val cleaned = fleetKey.trim().uppercase().replace(Regex("[^A-Z0-9_-]"), "").take(48)
        val valid = if (cleaned.isNotEmpty()) cleaned else DEFAULT_FLEET_KEY
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_FLEET_KEY, valid).apply()
        FLEET_KEY = valid
        return valid
    }

    // Screen capture target (host side). 544x1200@30fps avoids hardware encoder queueing lag on mobile.
    const val CAPTURE_MAX_WIDTH = 544
    const val CAPTURE_MAX_HEIGHT = 1200
    const val CAPTURE_FPS = 30
    const val VIDEO_MAX_BITRATE = 1_500_000 // 1.5 Mbps low-latency stream
}
