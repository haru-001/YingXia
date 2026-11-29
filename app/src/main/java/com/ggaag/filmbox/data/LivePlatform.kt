package com.ggaag.filmbox.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 网络平台直播：B 站、虎牙。房间列表和播放地址都是现取的（地址带时效签名，不能缓存），
 * 所以平台改版也只影响这一个文件。2026-11 实测：
 *  - B 站：api.live.bilibili.com/room/v1/area/getRoomList 列表；room/v1/Room/playUrl?platform=h5 给 m3u8，需要 Referer
 *  - 虎牙：www.huya.com/cache.php?m=LiveList 列表；mp.huya.com profileRoom 给 FLV 地址 + 防盗链参数，直接能播
 */
object LivePlatform {
    data class Cat(val name: String, val id: String)
    data class Room(val platform: String, val id: String, val title: String, val anchor: String, val cover: String, val online: Long, val area: String)
    data class Play(val url: String, val headers: Map<String, String>)

    const val BILI = "bili"
    const val HUYA = "huya"
    val PLATFORMS = listOf(BILI to "B站", HUYA to "虎牙")

    val cats = mapOf(
        BILI to listOf(Cat("娱乐", "1"), Cat("网游", "2"), Cat("手游", "3"), Cat("单机", "6"), Cat("虚拟主播", "9"), Cat("生活", "10"), Cat("知识", "11"), Cat("赛事", "13")),
        HUYA to listOf(Cat("全部", ""), Cat("星秀", "1663"), Cat("户外", "2165"), Cat("一起看", "2135"), Cat("英雄联盟", "1"), Cat("王者荣耀", "2336"), Cat("和平精英", "3203"), Cat("交友", "4079")),
    )

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    private const val UA_M = "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148"
    private val client by lazy { Net.client.newBuilder().callTimeout(15, TimeUnit.SECONDS).build() }

    private fun json(url: String, ua: String = UA, referer: String? = null): JSONObject =
        client.newCall(Request.Builder().url(url).header("User-Agent", ua).apply { referer?.let { header("Referer", it) } }.build()).execute().use { r ->
            check(r.isSuccessful) { "HTTP ${r.code}" }; JSONObject(r.body!!.string())
        }

    private fun https(u: String) = if (u.startsWith("//")) "https:$u" else u.replace("http://", "https://")

    suspend fun rooms(platform: String, cat: String, page: Int): List<Room> = withContext(Dispatchers.IO) {
        when (platform) {
            BILI -> {
                val a = json("https://api.live.bilibili.com/room/v1/area/getRoomList?platform=web&parent_area_id=$cat&page=$page&page_size=30&sort_type=online").optJSONArray("data")
                (0 until (a?.length() ?: 0)).map { a!!.getJSONObject(it) }.map { o ->
                    Room(BILI, o.optString("roomid"), o.optString("title"), o.optString("uname"),
                        https(o.optString("user_cover").takeIf { it.isNotBlank() && !it.contains("no-cover") } ?: o.optString("system_cover")), o.optLong("online"), o.optString("area_name"))
                }
            }
            HUYA -> {
                val g = if (cat.isBlank()) "" else "&gameId=$cat"
                val a = json("https://www.huya.com/cache.php?m=LiveList&do=getLiveListByPage$g&tagAll=0&page=$page").optJSONObject("data")?.optJSONArray("datas")
                (0 until (a?.length() ?: 0)).map { a!!.getJSONObject(it) }.map { o ->
                    Room(HUYA, o.optString("profileRoom"), o.optString("introduction").ifBlank { o.optString("roomName") }, o.optString("nick"),
                        https(o.optString("screenshot")), o.optString("totalCount").toLongOrNull() ?: 0, o.optString("gameFullName"))
                }
            }
            else -> emptyList()
        }
    }

    /** 取房间当前的播放地址（每次播放都现取） */
    suspend fun resolve(platform: String, id: String): Play = withContext(Dispatchers.IO) {
        when (platform) {
            BILI -> {
                val d = json("https://api.live.bilibili.com/room/v1/Room/playUrl?cid=$id&platform=h5&qn=10000", referer = "https://live.bilibili.com/").optJSONObject("data")
                val u = d?.optJSONArray("durl")?.optJSONObject(0)?.optString("url").orEmpty()
                check(u.startsWith("http")) { "主播没在播，或这个房间需要登录才能看" }
                Play(u, mapOf("Referer" to "https://live.bilibili.com/", "User-Agent" to UA))
            }
            HUYA -> {
                val d = json("https://mp.huya.com/cache.php?m=Live&do=profileRoom&roomid=$id", UA_M).optJSONObject("data") ?: error("房间不存在")
                check(d.optString("liveStatus") == "ON") { "主播没在播" }
                val list = d.optJSONObject("stream")?.optJSONArray("baseSteamInfoList") ?: error("没拿到播放地址")
                val s = (0 until list.length()).map { list.getJSONObject(it) }.firstOrNull { it.optString("sFlvUrl").isNotBlank() && it.optString("sFlvAntiCode").isNotBlank() }
                    ?: error("没拿到播放地址")
                val url = https(s.optString("sFlvUrl")) + "/" + s.optString("sStreamName") + "." + s.optString("sFlvUrlSuffix", "flv").ifBlank { "flv" } + "?" + s.optString("sFlvAntiCode")
                Play(url, mapOf("Referer" to "https://www.huya.com/", "User-Agent" to UA))
            }
            else -> error("不支持的平台")
        }
    }
}
