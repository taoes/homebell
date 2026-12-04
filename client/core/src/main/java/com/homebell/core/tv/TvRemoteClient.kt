package com.homebell.core.tv

import android.content.Context
import android.util.Log
import com.homebell.core.config.AppSettings
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * TvRemoteClient — 手机端调用后端 /api/tv/state 与 /api/tv/open，检查 / 唤起电视端界面。
 *
 * REST 地址由信令地址推导：ws://host:8080/ws → http://host:8080
 */
object TvRemoteClient {

    private const val TAG = "TvRemoteClient"
    private val JSON = "application/json".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    data class State(
        val online: Boolean,      // TV 的 WebSocket 是否在线
        val reachable: Boolean,   // ADB 是否可达（不可达 ≈ 关机/断网）
        val poweredOff: Boolean,  // ADB 不可达且 WebSocket 离线 ≈ 已关机
        val screenOn: Boolean,    // TV 屏幕是否亮着（息屏时不允许唤起）
        val screenState: String,  // on | off | dozing | unknown
        val locked: Boolean,      // 是否锁屏
        val foreground: Boolean,  // TV 的 HomeBell Activity 是否在前台
        val adbOk: Boolean,       // 后端 adb 是否可用
        val resumed: String       // 当前前台组件
    )

    /** /api/tv/open 结果。error == "screen_off" 表示电视息屏、后端拒绝打开。 */
    data class OpenResult(
        val ok: Boolean,
        val screenOn: Boolean,
        val error: String
    )

    /** 查询 TV 状态；后端不可达返回 null。 */
    fun state(context: Context): State? = try {
        val url = baseUrl(context)?.plus("/api/tv/state")
        if (url == null) null else {
            val req = Request.Builder()
                .url(url)
                .header("X-Auth-Token", AppSettings.getApiToken(context))
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Log.w(TAG, "state HTTP ${resp.code}")
                    null
                } else {
                    val j = JSONObject(body)
                    State(
                        online = j.optBoolean("online", false),
                        reachable = j.optBoolean("reachable", j.optBoolean("adbOk", false)),
                        poweredOff = j.optBoolean("poweredOff", false),
                        screenOn = j.optBoolean("screenOn", false),
                        screenState = j.optString("screenState", "unknown"),
                        locked = j.optBoolean("locked", false),
                        foreground = j.optBoolean("foreground", false),
                        adbOk = j.optBoolean("adbOk", false),
                        resumed = j.optString("resumed", "")
                    )
                }
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "state 失败: ${e.message}")
        null
    }

    /** 通过后端 ADB 唤起 TV Activity；后端不可达返回 null。 */
    fun open(context: Context): OpenResult? = try {
        val url = baseUrl(context)?.plus("/api/tv/open")
        if (url == null) null else {
            val req = Request.Builder()
                .url(url)
                .header("X-Auth-Token", AppSettings.getApiToken(context))
                .post("{}".toRequestBody(JSON))
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                Log.i(TAG, "open HTTP ${resp.code} body=${body.take(200)}")
                val j = JSONObject(body)
                OpenResult(
                    ok = j.optBoolean("ok", false),
                    screenOn = j.optBoolean("screenOn", true),
                    error = j.optString("error", "")
                )
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "open 失败: ${e.message}")
        null
    }

    private fun baseUrl(context: Context): String? {
        val ws = AppSettings.getSignalingUrl(context)
        return try {
            val uri = URI(ws)
            val scheme = if (uri.scheme == "wss") "https" else "http"
            // 未显式指定端口时不补 8080（例如反向代理直接走 80/443）
            val portPart = if (uri.port > 0) ":${uri.port}" else ""
            "$scheme://${uri.host}$portPart"
        } catch (e: Exception) {
            Log.w(TAG, "无法从信令地址推导 REST 地址: $ws")
            null
        }
    }
}
