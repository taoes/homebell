package com.homebell.core.tv

import android.content.Context
import android.util.Log
import com.homebell.core.config.AppSettings
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * PhoneRemoteClient — TV 端调用后端 /api/phone/state，查询手机端是否在线。
 *
 * REST 地址由信令地址推导：ws://host:8080/ws → http://host:8080
 */
object PhoneRemoteClient {

    private const val TAG = "PhoneRemoteClient"

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    /** 查询手机端在线状态；后端不可达返回 null。 */
    fun online(context: Context): Boolean? = try {
        val ws = AppSettings.getSignalingUrl(context)
        val uri = URI(ws)
        val scheme = if (uri.scheme == "wss") "https" else "http"
        val portPart = if (uri.port > 0) ":${uri.port}" else ""
        val url = "$scheme://${uri.host}$portPart/api/phone/state"

        val req = Request.Builder()
            .url(url)
            .header("X-Auth-Token", AppSettings.getApiToken(context))
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "phone state HTTP ${resp.code}")
                null
            } else {
                JSONObject(resp.body?.string().orEmpty()).optBoolean("online", false)
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "phone state 失败: ${e.message}")
        null
    }
}
