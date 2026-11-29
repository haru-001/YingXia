package com.ggaag.filmbox.player

import android.net.Uri
import com.ggaag.filmbox.data.Source
import com.ggaag.filmbox.data.Vod
import com.ggaag.filmbox.download.Downloads

/** 打开播放器时传递的内容（不走 Intent 序列化，避免列表太大） */
object PlayQueue {
    data class Item(
        val title: String,
        val url: String,              // 原始地址：在线是 CMS 给的地址，本地是 content:// / file://，加密库是 vault://id
        val needsResolve: Boolean,    // 在线地址需要走解析
        val localName: String = "",   // 本地文件名（用来猜 VR 格式）
        val key: String = "",         // 进度记忆用的键（已下载的集用原始剧集地址，和在线播放共用进度）
        val online: String = "",      // 已下载的集：对应的在线剧集地址（文件丢了就回退在线播放）
        val ep: Int = -1,             // 在线路里的原始集序号（历史记录用）
        val lines: List<String> = emptyList(), // 直播：电视台的所有线路（好的在前），放不了自动换下一条
        val live: String = "",        // 直播类型："tv" 电视台；"bili" / "huya" 平台房间（url 是房间号，播放时现取地址）
    ) {
        val isDownloaded get() = online.isNotBlank() && url.startsWith("file:")
    }

    var items: List<Item> = emptyList()
    var index = 0
    var startPos = 0L
    var vod: Vod? = null
    var line = 0
    var lineName = ""
    var site: Source? = null
    var isLocal = false
    var isLive = false

    /** 在线剧集：已经下载完成的集自动换成本地文件播放（秒开、省流量） */
    fun online(vod: Vod, site: Source?, line: Int, eps: List<Pair<String, String>>, index: Int, startPos: Long, lineName: String = "") {
        isLive = false
        this.vod = vod; this.site = site; this.line = line; this.lineName = lineName; this.index = index; this.startPos = startPos; isLocal = false
        items = eps.mapIndexed { i, (n, u) -> withLocal(Item(n, u, true, key = u, ep = i)) }
    }

    fun withLocal(it: Item): Item {
        val v = vod ?: return it
        val f = Downloads.localFor(v.siteKey, v.id, it.online.ifBlank { it.url }) ?: return it
        return it.copy(url = Uri.fromFile(f).toString(), needsResolve = false, localName = f.name, online = it.online.ifBlank { it.url })
    }

    /** 只有已下载的集（片源连不上时） */
    fun offline(vod: Vod, site: Source?, line: Int, lineName: String, list: List<Item>, index: Int) {
        this.vod = vod; this.site = site; this.line = line; this.lineName = lineName; this.index = index; startPos = 0; isLocal = false; items = list
    }

    /** 直播：电视台列表或平台房间列表，「选集」面板就是换台 */
    fun live(list: List<Item>, index: Int) {
        vod = null; site = null; lineName = ""; isLocal = true; isLive = true; this.index = index; startPos = 0; items = list
    }

    fun local(list: List<Item>, index: Int, startPos: Long = 0) {
        isLive = false
        vod = null; site = null; lineName = ""; isLocal = true; this.index = index; this.startPos = startPos; items = list
    }
}
