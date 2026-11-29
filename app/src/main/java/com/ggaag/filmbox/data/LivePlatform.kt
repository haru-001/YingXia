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
 *  - 斗鱼：gapi/rkc/directory/mixList 列表；播放要先拿 homeH5Enc 里的混淆 JS，在隐藏 WebView 里算出签名，再请求 getH5Play（见 DouyuSign）
 *  - 网易 CC：api/category/live 列表；vapi.cc.163.com/video_play_url/{ccid} 给 FLV
 */
object LivePlatform {
    data class Cat(val name: String, val id: String)
    data class Room(val platform: String, val id: String, val title: String, val anchor: String, val cover: String, val online: Long, val area: String)
    data class Play(val url: String, val headers: Map<String, String>)

    const val BILI = "bili"
    const val HUYA = "huya"
    const val DOUYU = "douyu"
    const val CC = "cc"
    val PLATFORMS = listOf(HUYA to "虎牙", DOUYU to "斗鱼", BILI to "B站", CC to "网易CC")

    val cats = mapOf(
        BILI to listOf(Cat("娱乐", "1"), Cat("网游", "2"), Cat("手游", "3"), Cat("单机", "6"), Cat("虚拟主播", "9"), Cat("生活", "10"), Cat("知识", "11"), Cat("赛事", "13")),
        HUYA to listOf(Cat("全部", ""), Cat("星秀", "1663"), Cat("户外", "2165"), Cat("一起看", "2135"), Cat("英雄联盟", "1"), Cat("王者荣耀", "2336"), Cat("和平精英", "3203"), Cat("交友", "4079")),
        DOUYU to listOf(Cat("全部", "0_0"), Cat("一起看", "2_208"), Cat("颜值", "2_201"), Cat("户外", "2_124"), Cat("英雄联盟", "2_1"), Cat("王者荣耀", "2_181"), Cat("热门游戏", "2_270")),
        CC to listOf(Cat("热门", "")),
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
            DOUYU -> {
                val a = json("https://www.douyu.com/gapi/rkc/directory/mixList/${cat.ifBlank { "0_0" }}/$page").optJSONObject("data")?.optJSONArray("rl")
                (0 until (a?.length() ?: 0)).map { a!!.getJSONObject(it) }.filter { it.optInt("type") == 1 }.map { o ->
                    Room(DOUYU, o.optString("rid"), o.optString("rn"), o.optString("nn"), https(o.optString("rs16").ifBlank { o.optString("rs1") }), o.optLong("ol"), o.optString("c2name"))
                }
            }
            CC -> {
                val a = json("https://cc.163.com/api/category/live/?format=json&start=${(page - 1) * 30}&size=30").optJSONArray("lives")
                (0 until (a?.length() ?: 0)).map { a!!.getJSONObject(it) }.map { o ->
                    Room(CC, o.optString("cuteid").ifBlank { o.optString("ccid") }, o.optString("title"), o.optString("nickname"),
                        https(o.optString("cover").ifBlank { o.optString("poster") }), o.optLong("visitor"), o.optString("gamename"))
                }
            }
            else -> emptyList()
        }
    }

    private fun md5(t: String) = java.security.MessageDigest.getInstance("MD5").digest(t.toByteArray()).joinToString("") { "%02x".format(it) }

    /**
     * 虎牙防盗链：接口给的 sFlvAntiCode 直接用，CDN 只发开头几秒的缓存（约 3MB）就断开——这就是「播几秒就停」。
     * 要按网页播放器的算法重新签：fm 解出模板 "xxxx_$0_$1_$2_$3"，填入 uid / 流名 / md5(seqid|ctype|t) / wsTime 后再 md5 得 wsSecret。
     */
    private fun huyaAnti(s: JSONObject): String {
        val q = s.optString("sFlvAntiCode").split('&').mapNotNull { kv ->
            kv.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to java.net.URLDecoder.decode(it[1], "UTF-8") }
        }.toMap()
        val fmRaw = q["fm"] ?: return s.optString("sFlvAntiCode")
        val wsTime = q["wsTime"] ?: return s.optString("sFlvAntiCode")
        val uid = 1_400_000_000_000L + (Math.random() * 99_999_999_999L).toLong()
        val ctype = "huya_live"; val t = "100"
        val now = System.currentTimeMillis()
        val seqid = (uid + now).toString()
        val ss = md5("$seqid|$ctype|$t")
        val fm = String(android.util.Base64.decode(fmRaw, android.util.Base64.DEFAULT))
        val secret = md5(fm.replace("\$0", uid.toString()).replace("\$1", s.optString("sStreamName")).replace("\$2", ss).replace("\$3", wsTime))
        val p = linkedMapOf("wsSecret" to secret, "wsTime" to wsTime, "seqid" to seqid, "ctype" to ctype, "ver" to "1", "fs" to (q["fs"] ?: "bgct"),
            "u" to uid.toString(), "t" to t, "sv" to "2110211124", "uuid" to ((now % 10_000_000_000L * 1000 + (Math.random() * 1000).toLong()) % 4_294_967_295L).toString())
        return p.entries.joinToString("&") { (k, v) -> k + "=" + java.net.URLEncoder.encode(v, "UTF-8") }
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
                // CDN 优先 AL / HS（实测 TX 速度最低）
                val cdnOrder = listOf("AL", "HS", "HW", "TX")
                val s = (0 until list.length()).map { list.getJSONObject(it) }.filter { it.optString("sFlvUrl").isNotBlank() && it.optString("sFlvAntiCode").isNotBlank() }
                    .sortedBy { cdnOrder.indexOf(it.optString("sCdnType")).let { i -> if (i < 0) 99 else i } }.firstOrNull() ?: error("没拿到播放地址")
                val url = https(s.optString("sFlvUrl")) + "/" + s.optString("sStreamName") + "." + s.optString("sFlvUrlSuffix", "flv").ifBlank { "flv" } + "?" + huyaAnti(s)
                Play(url, mapOf("Referer" to "https://www.huya.com/", "User-Agent" to UA))
            }
            DOUYU -> {
                val enc = json("https://www.douyu.com/swf_api/homeH5Enc?rids=$id").optJSONObject("data")?.optString("room$id").orEmpty()
                check(enc.isNotBlank()) { "斗鱼签名脚本没拿到" }
                val did = "10000000000000000000000000001501"
                val params = DouyuSign.sign(enc, id, did, System.currentTimeMillis() / 1000)
                val body = okhttp3.FormBody.Builder().apply {
                    params.split('&').forEach { kv -> kv.split('=', limit = 2).takeIf { it.size == 2 }?.let { add(it[0], it[1]) } }
                    add("cdn", ""); add("rate", "0"); add("ver", "Douyu_223061205"); add("iar", "1"); add("ive", "1"); add("hevc", "0"); add("fa", "0")
                }.build()
                val d = client.newCall(Request.Builder().url("https://www.douyu.com/lapi/live/getH5Play/$id").post(body)
                    .header("User-Agent", UA).header("Referer", "https://www.douyu.com/").build()).execute().use { JSONObject(it.body!!.string()) }
                check(d.optInt("error") == 0) { d.optString("msg").ifBlank { "主播没在播" } }
                val o = d.getJSONObject("data")
                Play(o.optString("rtmp_url") + "/" + o.optString("rtmp_live"), mapOf("Referer" to "https://www.douyu.com/", "User-Agent" to UA))
            }
            CC -> {
                val u = json("https://vapi.cc.163.com/video_play_url/$id?vbrmode=1").optString("videourl")
                check(u.startsWith("http")) { "主播没在播" }
                Play(u, mapOf("User-Agent" to UA))
            }
            else -> error("不支持的平台")
        }
    }
}
