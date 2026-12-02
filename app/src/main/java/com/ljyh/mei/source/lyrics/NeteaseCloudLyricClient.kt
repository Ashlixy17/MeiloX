package com.ljyh.mei.source.lyrics

import com.ljyh.mei.AppContext
import com.ljyh.mei.data.model.Lyric
import com.ljyh.mei.source.script.PluginSecretStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 云盘私有歌词取词：使用脚本源会话（PluginSecretStore storage 的 cookie）与
 * 登录 userId 请求 /api/cloud/lyric/get。只在 song/lyric/v1 返回云盘占位时调用。
 */
object NeteaseCloudLyricClient {
    private const val NETEASE_SOURCE_ID = "org.meilox.source.netease"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /**
     * @param userId 登录用户 ID；为 null 时尝试脚本源 storage 里的 userId，仍无则放弃
     */
    suspend fun fetch(songId: String, userId: Long? = null): Lyric? = withContext(Dispatchers.IO) {
        val storage = runCatching {
            PluginSecretStore(AppContext.instance).read(NETEASE_SOURCE_ID, "storage")
        }.getOrNull().orEmpty()
        var cookie = storage["cookie"].orEmpty().trim()
        if (cookie.isBlank()) return@withContext null
        if (!cookie.contains("MUSIC_U=")) cookie = "MUSIC_U=$cookie"
        val uid = userId ?: storage["userId"]?.trim()?.toLongOrNull()?.takeIf { it > 0 } ?: return@withContext null
        val url = "https://interface.music.163.com/api/cloud/lyric/get" +
                "?songId=$songId&userId=$uid&kv=0&lv=0"
        val request = Request.Builder()
            .url(url)
            .header("Cookie", cookie)
            .header("Referer", "https://music.163.com")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                        "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            )
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val text = response.body?.string() ?: return@use null
                val json = JSONObject(text)
                if (json.optInt("code", 0) != 200) return@use null
                val lrc = json.optString("lrc", "")
                val krc = json.optString("krc", "")
                if (lrc.isBlank() && krc.isBlank()) return@use null
                val main = lrc.ifBlank { krc }
                Lyric(
                    code = 200,
                    klyric = Lyric.Klyric(krc.ifBlank { null }, 0),
                    lrc = Lyric.Lrc(main, 0),
                    qfy = false,
                    romalrc = null,
                    sfy = false,
                    sgc = false,
                    tlyric = null,
                    ytlrc = null,
                    yrc = null,
                    pureMusic = false,
                    uncollected = false,
                )
            }
        }.getOrNull()
    }
}
