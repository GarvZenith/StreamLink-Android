package com.streamlink.android.util

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

data class PairedDevice(
    val code: String,
    val name: String,
    val deviceType: String,
    val serverUrl: String = "",
    val lastConnectedMs: Long = System.currentTimeMillis()
)

data class QrPairingInfo(
    val code: String,
    val name: String = "Paired Device",
    val serverUrl: String? = null
)

/**
 * Manages persisted paired devices (1-click reconnect without re-pairing)
 * and parses QR pairing payloads.
 */
object PairedDevicesStore {

    private const val PREFS = "streamlink_paired_devices"
    private const val KEY_LIST = "devices_json"
    private const val MAX_DEVICES = 10

    fun saveDevice(context: Context, device: PairedDevice) {
        val current = getDevices(context).filterNot { it.code == device.code }.toMutableList()
        current.add(0, device)
        val trimmed = current.take(MAX_DEVICES)
        val arr = JSONArray()
        for (d in trimmed) {
            arr.put(JSONObject().apply {
                put("code", d.code)
                put("name", d.name)
                put("deviceType", d.deviceType)
                put("serverUrl", d.serverUrl)
                put("lastConnectedMs", d.lastConnectedMs)
            })
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LIST, arr.toString()).apply()
    }

    fun getDevices(context: Context): List<PairedDevice> {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LIST, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<PairedDevice>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val code = o.optString("code")
                if (code.length == 6 && code.all { it.isDigit() }) {
                    list.add(
                        PairedDevice(
                            code = code,
                            name = o.optString("name", "Device"),
                            deviceType = o.optString("deviceType", "Remote"),
                            serverUrl = o.optString("serverUrl", ""),
                            lastConnectedMs = o.optLong("lastConnectedMs", 0L)
                        )
                    )
                }
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun removeDevice(context: Context, code: String) {
        val filtered = getDevices(context).filterNot { it.code == code }
        val arr = JSONArray()
        for (d in filtered) {
            arr.put(JSONObject().apply {
                put("code", d.code)
                put("name", d.name)
                put("deviceType", d.deviceType)
                put("serverUrl", d.serverUrl)
                put("lastConnectedMs", d.lastConnectedMs)
            })
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LIST, arr.toString()).apply()
    }

    /**
     * Parses QR payloads:
     * 1) JSON: {"app":"streamlink","code":"123456","name":"My PC","server":"http://..."}
     * 2) URI:  streamlink://pair?code=123456&name=MyPC&server=http://...
     * 3) Plain 6-digit string: "123456"
     */
    fun parseQrPayload(raw: String?): QrPairingInfo? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()

        if (trimmed.length == 6 && trimmed.all { it.isDigit() }) {
            return QrPairingInfo(code = trimmed)
        }

        if (trimmed.startsWith("{")) {
            return try {
                val o = JSONObject(trimmed)
                val code = o.optString("code").trim()
                if (code.length == 6 && code.all { it.isDigit() }) {
                    val server = o.optString("server").trim().takeIf { it.startsWith("http") }
                    val name = o.optString("name", "Paired Device").ifBlank { "Paired Device" }
                    QrPairingInfo(code = code, name = name, serverUrl = server)
                } else null
            } catch (_: Exception) {
                null
            }
        }

        if (trimmed.startsWith("streamlink://", ignoreCase = true)) {
            return try {
                val uri = URI(trimmed)
                val params = (uri.rawQuery ?: "").split("&").mapNotNull { kv ->
                    val idx = kv.indexOf('=')
                    if (idx > 0) {
                        URLDecoder.decode(kv.substring(0, idx), "UTF-8") to
                            URLDecoder.decode(kv.substring(idx + 1), "UTF-8")
                    } else null
                }.toMap()
                val code = params["code"]?.trim() ?: ""
                if (code.length == 6 && code.all { it.isDigit() }) {
                    val name = params["name"]?.takeIf { it.isNotBlank() } ?: "Paired Device"
                    val server = params["server"]?.trim()?.takeIf { it.startsWith("http") }
                    QrPairingInfo(code = code, name = name, serverUrl = server)
                } else null
            } catch (_: Exception) {
                null
            }
        }

        return null
    }
}
