package com.ggaag.filmbox.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** 本地存储：观看记录、收藏在 SQLite（Room），片源和设置在 SharedPreferences；都以 StateFlow 暴露给界面。 */
object Store {
    /** 默认更新地址，留空表示没配置（在 设置 → 检查更新 里填） */
    const val DEFAULT_UPDATE_URL = ""
    private lateinit var sp: SharedPreferences

    private val _sources = MutableStateFlow<List<Source>>(emptyList())
    val sources: StateFlow<List<Source>> = _sources
    private val _history = MutableStateFlow<List<HistoryItem>>(emptyList())
    val history: StateFlow<List<HistoryItem>> = _history
    private val _favs = MutableStateFlow<List<FavItem>>(emptyList())
    val favs: StateFlow<List<FavItem>> = _favs
    private val _currentSite = MutableStateFlow("")
    val currentSite: StateFlow<String> = _currentSite

    fun prefs(): SharedPreferences = sp

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        sp = ctx.getSharedPreferences("filmbox", Context.MODE_PRIVATE)
        // 5.8.0：清掉 5.3.0 去掉儿童模式后留下的 kids_* 设置（只做一次）
        if (!sp.getBoolean("mig_580", false)) {
            val ed = sp.edit(); sp.all.keys.filter { Backup.obsolete(it) }.forEach { ed.remove(it) }; ed.putBoolean("mig_580", true).apply()
        }
        _sources.value = runCatching { Source.parseList(sp.getString("sources", "[]")!!) }.getOrDefault(emptyList())
        db = AppDb.get(ctx)
        migrateFromPrefs()
        _history.value = runCatching { db.history().all() }.getOrDefault(emptyList())
        _favs.value = runCatching { db.favs().all() }.getOrDefault(emptyList())
        _currentSite.value = sp.getString("current_site", "") ?: ""
        loadFolders()
        com.ggaag.filmbox.player.AdRules.imported = sp.getString("ad_rules", "") ?: ""
    }

    private lateinit var db: AppDb

    /** 2.x/3.0 把记录和收藏存在 SharedPreferences 的 JSON 里；导入旧备份也会写回这两个键。见到就搬进数据库并删掉 */
    private fun migrateFromPrefs() {
        if (sp.contains("history")) runCatching {
            db.history().replaceAll(readArr("history") { HistoryItem.fromJson(it) })
            sp.edit().remove("history").commit()
        }
        if (sp.contains("favs")) runCatching {
            db.favs().replaceAll(readArr("favs") { FavItem.fromJson(it) })
            sp.edit().remove("favs").commit()
        }
    }

    /** 备份用：导出成和旧版一样的 JSON 字符串，旧版也能导入 */
    fun historyJson(): String = JSONArray().apply { _history.value.forEach { put(it.toJson()) } }.toString()
    fun favsJson(): String = JSONArray().apply { _favs.value.forEach { put(it.toJson()) } }.toString()

    private fun io(block: () -> Unit) { ioHandler.post { runCatching(block) } }

    private fun <T> readArr(key: String, f: (JSONObject) -> T): List<T> = runCatching {
        val a = JSONArray(sp.getString(key, "[]")); (0 until a.length()).map { f(a.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    // ---------- 片源 ----------
    fun enabledSources() = _sources.value.filter { !it.disabled }
    fun source(key: String) = _sources.value.firstOrNull { it.key == key }
    fun currentSource(): Source? = source(_currentSite.value) ?: enabledSources().firstOrNull()
    fun setCurrentSite(key: String) { _currentSite.value = key; sp.edit().putString("current_site", key).apply() }

    fun saveSources(list: List<Source>) {
        // 去重 key
        val seen = HashSet<String>()
        val fixed = list.map { s -> var k = s.key; var i = 2; while (!seen.add(k)) k = s.key + "_" + i++; s.copy(key = k) }
        _sources.value = fixed
        sp.edit().putString("sources", JSONArray().apply { fixed.forEach { put(it.toJson()) } }.toString()).apply()
    }
    fun upsertSource(s: Source, oldKey: String? = null) {
        val l = _sources.value.toMutableList()
        val idx = l.indexOfFirst { it.key == (oldKey ?: s.key) }
        if (idx >= 0) l[idx] = s else l += s
        saveSources(l)
    }
    fun removeSource(key: String) = saveSources(_sources.value.filter { it.key != key })
    fun moveSource(key: String, delta: Int) {
        val l = _sources.value.toMutableList(); val i = l.indexOfFirst { it.key == key }; val j = i + delta
        if (i < 0 || j !in l.indices) return
        val t = l[i]; l[i] = l[j]; l[j] = t; saveSources(l)
    }
    fun exportSources(): String = JSONArray().apply { _sources.value.forEach { put(it.toJson()) } }.toString(2)

    // ---------- 观看记录 ----------
    fun saveHistory(h: HistoryItem) {
        val l = _history.value.filterNot { it.siteKey == h.siteKey && it.vodId == h.vodId }.toMutableList()
        l.add(0, h)
        val trimmed = l.take(300)
        _history.value = trimmed
        // 播放中只有当前这一条在变，合并后只写最新的一条；换了另一部片就先把上一条写掉
        pendingHistory?.let { p -> if (p.siteKey != h.siteKey || p.vodId != h.vodId) io { db.history().put(p) } }
        pendingHistory = h
        saveHistoryLater()
    }
    // 播放中每隔几秒就会更新进度，这里合并成 2 秒一次写盘
    private val ioHandler by lazy { android.os.Handler(android.os.HandlerThread("store-io").apply { start() }.looper) }
    @Volatile private var pendingHistory: HistoryItem? = null
    private val historyWriter = Runnable { pendingHistory?.let { pendingHistory = null; runCatching { db.history().put(it); db.history().trim() } } }
    private fun saveHistoryLater() { ioHandler.removeCallbacks(historyWriter); ioHandler.postDelayed(historyWriter, 2000) }
    fun flushHistory() { ioHandler.removeCallbacks(historyWriter); historyWriter.run() }
    fun clearHistory() { _history.value.forEach { tomb("h", it.siteKey + "|" + it.vodId) }; ioHandler.removeCallbacks(historyWriter); pendingHistory = null; _history.value = emptyList(); io { db.history().clear() } }
    fun removeHistory(h: HistoryItem) {
        tomb("h", h.siteKey + "|" + h.vodId)
        _history.value = _history.value - h
        if (pendingHistory?.let { it.siteKey == h.siteKey && it.vodId == h.vodId } == true) pendingHistory = null
        io { db.history().delete(h.siteKey, h.vodId) }
    }

    // ---------- 收藏 ----------
    private fun saveFavs(l: List<FavItem>) {
        val old = _favs.value; _favs.value = l
        val changed = l.filter { it !in old }
        val removed = old.filter { o -> l.none { it.siteKey == o.siteKey && it.vodId == o.vodId } }
        io { removed.forEach { db.favs().delete(it.siteKey, it.vodId) }; if (changed.isNotEmpty()) db.favs().putAll(changed) }
    }
    /** 追更检查结果：更新备注/集数，有变化时打上「有更新」 */
    fun updateFav(key: String, remarks: String, epCount: Int, markUpdated: Boolean) =
        saveFavs(_favs.value.map { if (it.key == key) it.copy(remarks = remarks, epCount = epCount, updated = it.updated || markUpdated) else it })
    /** 打开详情页后清掉「有更新」 */
    fun clearFavUpdate(siteKey: String, vodId: String) {
        if (_favs.value.any { it.siteKey == siteKey && it.vodId == vodId && it.updated })
            saveFavs(_favs.value.map { if (it.siteKey == siteKey && it.vodId == vodId) it.copy(updated = false) else it })
    }
    // ---------- 多设备同步用（5.0.0） ----------
    /** 删除记录（墓碑）：同步时别的设备上更早的同一条不会再被合并回来。kind = h 记录 / f 收藏 */
    private fun tomb(kind: String, key: String) = runCatching {
        val o = JSONObject(sp.getString("sync_del", "{}")!!)
        o.put("$kind|$key", System.currentTimeMillis())
        // 只留最近 1000 条
        if (o.length() > 1000) o.keys().asSequence().toList().sortedBy { o.getLong(it) }.take(o.length() - 1000).forEach { o.remove(it) }
        sp.edit().putString("sync_del", o.toString()).apply()
    }
    fun tombs(): JSONObject = runCatching { JSONObject(sp.getString("sync_del", "{}")!!) }.getOrDefault(JSONObject())
    fun saveTombs(o: JSONObject) { sp.edit().putString("sync_del", o.toString()).apply() }
    /** 同步合并后整体替换 */
    fun replaceHistory(l: List<HistoryItem>) { flushHistory(); _history.value = l.sortedByDescending { it.time }.take(300); io { db.history().replaceAll(_history.value) } }
    fun replaceFavs(l: List<FavItem>) { _favs.value = l.sortedByDescending { it.time }; io { db.favs().replaceAll(_favs.value) } }

    // ---------- 收藏夹（5.0.0）：想看 / 在追 / 看完，存在 prefs 里，不动数据库 ----------
    val FOLDERS = listOf("want" to "想看", "watching" to "在追", "done" to "看完")
    private val _folders = MutableStateFlow<Map<String, String>>(emptyMap())
    val folders: StateFlow<Map<String, String>> = _folders
    private fun loadFolders() { _folders.value = runCatching { JSONObject(sp.getString("fav_folder", "{}")!!).let { o -> o.keys().asSequence().associateWith { o.getString(it) } } }.getOrDefault(emptyMap()) }
    fun setFolder(key: String, folder: String?) {
        val m = _folders.value.toMutableMap(); if (folder == null) m.remove(key) else m[key] = folder
        _folders.value = m; sp.edit().putString("fav_folder", JSONObject(m as Map<*, *>).toString()).apply()
    }
    fun replaceFolders(m: Map<String, String>) { _folders.value = m; sp.edit().putString("fav_folder", JSONObject(m as Map<*, *>).toString()).apply() }
    /** 没手动分过的：有观看记录算「在追」，否则「想看」 */
    fun folderOf(f: FavItem): String = _folders.value[f.key] ?: if (_history.value.any { it.siteKey == f.siteKey && it.vodId == f.vodId }) "watching" else "want"

    /** 重新从存储加载（导入备份后） */
    fun reload() { if (::appCtx.isInitialized) init(appCtx) }

    fun toggleFav(v: Vod) {
        val l = _favs.value.toMutableList()
        if (l.removeAll { it.siteKey == v.siteKey && it.vodId == v.id }) tomb("f", v.siteKey + "|" + v.id)
        else l.add(0, FavItem(v.siteKey, v.id, v.name, v.pic, v.remarks, System.currentTimeMillis(),
            runCatching { CmsApi.parseLines(v).maxOfOrNull { it.episodes.size } ?: -1 }.getOrDefault(-1)))
        saveFavs(l)
    }

    // ---------- 设置 ----------
    var autoNext: Boolean
        get() = sp.getBoolean("auto_next", true)
        set(v) { sp.edit().putBoolean("auto_next", v).apply() }
    var defaultSpeed: Float
        get() = sp.getFloat("speed", 1f)
        set(v) { sp.edit().putFloat("speed", v).apply() }
    var downloadThreads: Int
        get() = sp.getInt("dl_threads", 4)
        set(v) { sp.edit().putInt("dl_threads", v).apply() }
    var searchHistory: List<String>
        get() = sp.getString("search_hist", "")!!.split('\u0001').filter { it.isNotBlank() }
        set(v) { sp.edit().putString("search_hist", v.take(20).joinToString("\u0001")).apply() }
    /** 源库订阅地址（首个默认萌芽采集清单，用户可删改） */
    var hubSubs: List<String>
        get() = sp.getString("hub_subs", null)?.split('\u0001')?.filter { it.isNotBlank() } ?: listOf(SourceHub.MYCJ_FEED)
        set(v) { sp.edit().putString("hub_subs", v.distinct().joinToString("\u0001")).apply() }
    /** 播放 m3u8 时自动剔除插播广告切片 */
    /** 界面模式：0 自动识别 1 手机 2 电视 */
    var uiMode: Int
        get() = sp.getInt("ui_mode", if (com.ggaag.filmbox.BuildConfig.TV) 2 else 0)   // 电视盒子版默认大屏界面
        set(v) { sp.edit().putInt("ui_mode", v).apply() }
    /** 检查更新地址（version.json 或 GitHub releases/latest API） */
    var updateUrl: String
        get() = sp.getString("update_url", null) ?: com.ggaag.filmbox.BuildConfig.UPDATE_REPO.let { if (it.isBlank()) DEFAULT_UPDATE_URL else "https://github.com/$it" }
        set(v) { sp.edit().putString("update_url", v.trim()).apply() }
    var updateLastCheck: Long
        get() = sp.getLong("update_last", 0)
        set(v) { sp.edit().putLong("update_last", v).apply() }
    /** 用户点了「忽略此版本」的版本名 */
    var updateIgnored: String
        get() = sp.getString("update_ignored_name", "") ?: ""
        set(v) { sp.edit().putString("update_ignored_name", v).apply() }
    /** GitHub 下载加速前缀（可选），例如 https://ghfast.top/ ，国内直连 github.com 慢时用 */
    var updateMirror: String
        get() = sp.getString("update_mirror", "") ?: ""
        set(v) { sp.edit().putString("update_mirror", v.trim()).apply() }
    var updateAuto: Boolean
        get() = sp.getBoolean("update_auto", true)
        set(v) { sp.edit().putBoolean("update_auto", v).apply() }
    // ---------------------------------------------------------------- TVBox 兼容 / 去广告 / 投屏
    fun parses(): List<TvBox.Parse> = TvBox.parsesFromJson(sp.getString("tvb_parses", "[]") ?: "[]")
    fun saveParses(l: List<TvBox.Parse>) { sp.edit().putString("tvb_parses", org.json.JSONArray().apply { l.forEach { put(it.toJson()) } }.toString()).apply() }
    /** 需要走解析接口的线路标识（vod_play_from） */
    var vipFlags: List<String>
        get() = sp.getString("tvb_flags", null)?.split('\n')?.filter { it.isNotBlank() } ?: TvBox.DEFAULT_FLAGS
        set(v) { sp.edit().putString("tvb_flags", v.joinToString("\n")).apply() }
    /** 每条线路（按线路标识）记住用户选的解析接口 */
    fun parseFor(flag: String): String = sp.getString("tvb_pick_$flag", "") ?: ""
    fun setParseFor(flag: String, name: String) { sp.edit().putString("tvb_pick_$flag", name).apply() }
    var tvboxUrl: String
        get() = sp.getString("tvb_url", "") ?: ""
        set(v) { sp.edit().putString("tvb_url", v).apply() }
    /** 导入的去广告规则（TVBox rules 格式 JSON 数组） */
    var adRulesJson: String
        get() = sp.getString("ad_rules", "") ?: ""
        set(v) { sp.edit().putString("ad_rules", v).apply(); com.ggaag.filmbox.player.AdRules.imported = v }
    /** 投屏时切片也由手机转发（电视连不上片源 CDN 或要特殊请求头时打开） */
    var castRelaySegments: Boolean
        get() = sp.getBoolean("cast_relay_seg", false)
        set(v) { sp.edit().putBoolean("cast_relay_seg", v).apply() }
    /** 5.8.0：局域网互通（遥控、接力、同步设置）在 App 运行期间一直开着 */
    var lanRemote: Boolean
        get() = sp.getBoolean("lan_remote", true)
        set(v) { sp.edit().putBoolean("lan_remote", v).apply() }
    /** 5.8.0：后台定期给片源测速 / 挂掉的源自动沉到最后 */
    var sourceHealthCheck: Boolean
        get() = sp.getBoolean("src_health_check", true)
        set(v) { sp.edit().putBoolean("src_health_check", v).apply() }
    var sourceAutoSink: Boolean
        get() = sp.getBoolean("src_auto_sink", true)
        set(v) { sp.edit().putBoolean("src_auto_sink", v).apply() }
    var sourceHealthLast: Long
        get() = sp.getLong("src_health_last", 0)
        set(v) { sp.edit().putLong("src_health_last", v).apply() }
    /** 5.8.0：底部隐藏的标签（只能隐藏短视频、直播） */
    val hiddenTabs: kotlinx.coroutines.flow.MutableStateFlow<Set<String>> by lazy { kotlinx.coroutines.flow.MutableStateFlow(sp.getStringSet("hidden_tabs", emptySet())!!.toSet()) }
    fun setTabHidden(route: String, hide: Boolean) {
        val n = if (hide) hiddenTabs.value + route else hiddenTabs.value - route
        hiddenTabs.value = n; sp.edit().putStringSet("hidden_tabs", n).apply()
    }
    /** 5.7.0：投屏时去广告（个别电视去广告后音画不同步，可以单独关掉） */
    var castAdFilter: Boolean
        get() = sp.getBoolean("cast_adfilter", true)
        set(v) { sp.edit().putBoolean("cast_adfilter", v).apply() }
    /** 多码率时直接用最高画质（关掉则按网速自适应） */
    var maxQuality: Boolean
        get() = sp.getBoolean("max_quality", true)
        set(v) { sp.edit().putBoolean("max_quality", v).apply() }

    /** 播放缓存上限（MB）：看过的片段存本地，往回拖、重看秒开。0 = 关闭（4.6.0） */
    var mediaCacheMb: Int
        get() = sp.getInt("media_cache_mb", 500)
        set(v) { sp.edit().putInt("media_cache_mb", v).apply() }

    // ---------------- 5.0.0
    /** WebDAV 多设备自动同步（记录、进度、收藏） */
    var davAutoSync: Boolean
        get() = sp.getBoolean("dav_auto_sync", false)
        set(v) { sp.edit().putBoolean("dav_auto_sync", v).apply() }
    var davLastSync: Long
        get() = sp.getLong("dav_last_sync", 0)
        set(v) { sp.edit().putLong("dav_last_sync", v).apply() }
    /** HLS 分片并行预取（播放缓存开着才有用） */
    var segPrefetch: Boolean
        get() = sp.getBoolean("seg_prefetch", true)
        set(v) { sp.edit().putBoolean("seg_prefetch", v).apply() }
    /** 隧道播放（电视盒子，默认关） */
    var tunneling: Boolean
        get() = sp.getBoolean("tunneling", false)
        set(v) { sp.edit().putBoolean("tunneling", v).apply() }
    /** 卡住超过 8 秒自动换片源接着播 */
    var autoSwitchOnStall: Boolean
        get() = sp.getBoolean("auto_switch_stall", true)
        set(v) { sp.edit().putBoolean("auto_switch_stall", v).apply() }
    /** 音轨偏好：按剧记住选过的语言（key = 剧，value = 语言代码） */
    fun audioLangFor(show: String): String? = sp.getString("alang|$show", null)
    fun setAudioLangFor(show: String, lang: String) { sp.edit().putString("alang|$show", lang).apply() }
    fun preferredAudioLangs(): Array<String> = arrayOf("zh", "chi", "zho")
    // 字幕样式：大小（倍数 x100）、离底部（屏高百分比）、偏移（毫秒，只对外挂字幕）
    var subSize: Int
        get() = sp.getInt("sub_size", 100)
        set(v) { sp.edit().putInt("sub_size", v).apply() }
    var subBottom: Int
        get() = sp.getInt("sub_bottom", 8)
        set(v) { sp.edit().putInt("sub_bottom", v).apply() }
    /** 射手网（assrt.net）开放接口 token，在线搜字幕用；在 assrt.net 注册后在个人页面拿 */
    var assrtToken: String
        get() = sp.getString("assrt_token", "") ?: ""
        set(v) { sp.edit().putString("assrt_token", v.trim()).apply() }

    var hlsAdFilter: Boolean
        get() = sp.getBoolean("hls_adfilter", true)
        set(v) { sp.edit().putBoolean("hls_adfilter", v).apply() }
    var dlCollapsed: Set<String>
        get() = sp.getStringSet("dl_collapsed", emptySet())!!.toSet()
        set(v) { sp.edit().putStringSet("dl_collapsed", v.toSet()).apply() }
    var localByFolder: Boolean
        get() = sp.getBoolean("local_by_folder", true)
        set(v) { sp.edit().putBoolean("local_by_folder", v).apply() }
    var localCollapsed: Set<String>
        get() = sp.getStringSet("local_collapsed", emptySet())!!.toSet()
        set(v) { sp.edit().putStringSet("local_collapsed", v.toSet()).apply() }
    var allFilesBannerHidden: Boolean
        get() = sp.getBoolean("allfiles_hide", false)
        set(v) { sp.edit().putBoolean("allfiles_hide", v).apply() }
    var vaultAutoLock: Boolean
        get() = sp.getBoolean("vault_autolock", true)
        set(v) { sp.edit().putBoolean("vault_autolock", v).apply() }
    /** 离开 App 多少秒后上锁（0 = 立即） */
    var vaultLockDelay: Int
        get() = sp.getInt("vault_lock_delay", 0)
        set(v) { sp.edit().putInt("vault_lock_delay", v).apply() }
    /** 片源/播放/下载/封面也严格校验 HTTPS 证书（默认关：很多采集站证书不规范） */
    var strictTls: Boolean
        get() = sp.getBoolean("strict_tls", false)
        set(v) { sp.edit().putBoolean("strict_tls", v).apply() }
    /** 下载完成后自动加密移入私密空间（上锁时先等着，下次解锁再移） */
    var dlToVault: Boolean
        get() = sp.getBoolean("dl_to_vault", false)
        set(v) { sp.edit().putBoolean("dl_to_vault", v).apply() }
    /** 只在 Wi-Fi / 不计流量网络下下载 */
    var dlWifiOnly: Boolean
        get() = sp.getBoolean("dl_wifi_only", false)
        set(v) { sp.edit().putBoolean("dl_wifi_only", v).apply() }
    /** M3U8 下载完成后转封装成 MP4 */
    var hlsToMp4: Boolean
        get() = sp.getBoolean("hls_to_mp4", true)
        set(v) { sp.edit().putBoolean("hls_to_mp4", v).apply() }
    /** 收藏追更检查 */
    var followCheck: Boolean
        get() = sp.getBoolean("follow_check", true)
        set(v) { sp.edit().putBoolean("follow_check", v).apply() }
    var followLastCheck: Long
        get() = sp.getLong("follow_last", 0)
        set(v) { sp.edit().putLong("follow_last", v).apply() }
    /** WebDAV 备份 */
    var davUrl: String
        get() = sp.getString("dav_url", "") ?: ""
        set(v) { sp.edit().putString("dav_url", v.trim()).apply() }
    var davUser: String
        get() = sp.getString("dav_user", "") ?: ""
        set(v) { sp.edit().putString("dav_user", v.trim()).apply() }
    var davPass: String
        get() = sp.getString("dav_pass", "") ?: ""
        set(v) { sp.edit().putString("dav_pass", v).apply() }
    var vaultEntryVisible: Boolean
        get() = sp.getBoolean("vault_entry_visible", false)
        set(v) { sp.edit().putBoolean("vault_entry_visible", v).apply() }
    var resumeEnabled: Boolean
        get() = sp.getBoolean("resume", true)
        set(v) { sp.edit().putBoolean("resume", v).apply() }
    /** 0 = 自动（Exo 优先，解不了自动切 VLC），1 = 始终 VLC */
    var defaultEngine: Int
        get() = sp.getInt("default_engine", 0)
        set(v) { sp.edit().putInt("default_engine", v).apply() }
    /** VLC 是否先尝试硬解；关掉就全程软解（兼容性最好，较耗电） */
    var vlcHw: Boolean
        get() = sp.getBoolean("vlc_hw", true)
        set(v) { sp.edit().putBoolean("vlc_hw", v).apply() }
    // ---------- VR ----------
    var vrEyeFov: Float
        get() = sp.getFloat("vr_eye_fov", 95f)
        set(v) { sp.edit().putFloat("vr_eye_fov", v).apply() }
    var vrDistortion: Boolean
        get() = sp.getBoolean("vr_distort", true)
        set(v) { sp.edit().putBoolean("vr_distort", v).apply() }
    var vrIpd: Float
        get() = sp.getFloat("vr_ipd", 0f)
        set(v) { sp.edit().putFloat("vr_ipd", v).apply() }
    // ---------- 链接识别（5.4.0）
    var clipDetect: Boolean
        get() = sp.getBoolean("clip_detect", true)
        set(v) { sp.edit().putBoolean("clip_detect", v).apply() }
    var clipLast: String
        get() = sp.getString("clip_last", "").orEmpty()
        set(v) { sp.edit().putString("clip_last", v).apply() }
    /** 自建抖音解析服务器（DouK Lite）：地址 + 密钥，都填了才启用 */
    var doukServer: String
        get() = sp.getString("douk_server", "https://harua.qzz.io").orEmpty()
        set(v) { sp.edit().putString("douk_server", v.trim()).apply() }
    var doukKey: String
        get() = sp.getString("douk_key", "").orEmpty()
        set(v) { sp.edit().putString("douk_key", v.trim()).apply() }
    /** 5.6.0 解析记录：JSON 数组，最新在前；上限 linkHistoryMax（0 = 不保存） */
    var linkHistoryJson: String
        get() = sp.getString("link_history", "[]").orEmpty()
        set(v) { sp.edit().putString("link_history", v).apply() }
    var linkHistoryMax: Int
        get() = sp.getInt("link_history_max", 10)
        set(v) { sp.edit().putInt("link_history_max", v).apply() }
    /** 短视频：标题像带货 / 推广的自动跳过 */
    var shortsSkipPromo: Boolean
        get() = sp.getBoolean("shorts_skip_promo", true)
        set(v) { sp.edit().putBoolean("shorts_skip_promo", v).apply() }
    /** 上次选的显示方式（手机单屏 / VR 眼镜），新的 VR 视频沿用 */
    var vrGlasses: Boolean
        get() = sp.getBoolean("vr_glasses", false)
        set(v) { sp.edit().putBoolean("vr_glasses", v).apply() }
    var vrScreen: Float
        get() = sp.getFloat("vr_screen", 70f)
        set(v) { sp.edit().putFloat("vr_screen", v).apply() }
    /** 每个视频记住自己的 VR 模式 */
    fun vrMode(k: String): String? = posSp.getString("vr_" + posKey(k), null)
    fun setVrMode(k: String, v: String?) = posSp.edit().apply { if (v == null) remove("vr_" + posKey(k)) else putString("vr_" + posKey(k), v) }.apply()

    /** 某个视频/线路之前 Exo 解不了 → 记住，下次直接用 VLC，不再先报错再切换 */
    fun preferVlc(k: String) = posSp.getBoolean("vlc_" + posKey(k), false)
    fun setPreferVlc(k: String, v: Boolean) = posSp.edit().apply { if (v) putBoolean("vlc_" + posKey(k), true) else remove("vlc_" + posKey(k)) }.apply()

    // ---------- 播放记忆：每个视频（在线某一集 / 本地文件 / 加密视频）各记一个位置 ----------
    private val posSp by lazy { appCtx.getSharedPreferences("positions", Context.MODE_PRIVATE) }
    private lateinit var appCtx: Context
    private fun posKey(k: String) = k.hashCode().toUInt().toString(16) + "_" + k.length
    fun savePosition(k: String, pos: Long, dur: Long) {
        if (pos < 5_000) return
        if (dur > 0 && pos > dur - 15_000) { posSp.edit().remove(posKey(k)).apply(); return } // 看完了就清掉
        posSp.edit().putLong(posKey(k), pos).apply()
    }
    fun position(k: String) = posSp.getLong(posKey(k), 0L)
    fun clearPosition(k: String) = posSp.edit().remove(posKey(k)).apply()
    /** 同步用：所有播放进度（已经是哈希过的键） */
    fun positionsRaw(): Map<String, Long> = posSp.all.filter { (k, v) -> v is Long && !k.startsWith("vr_") && !k.startsWith("vlc_") }.mapValues { it.value as Long }
    fun putPositionsRaw(m: Map<String, Long>) { val e = posSp.edit(); m.forEach { (k, v) -> e.putLong(k, v) }; e.apply() }

    fun skipIntro(key: String) = sp.getLong("skip_$key", 0L)
    fun setSkipIntro(key: String, ms: Long) = sp.edit().putLong("skip_$key", ms).apply()
    fun skipOutro(key: String) = sp.getLong("skipend_$key", 0L)
    fun setSkipOutro(key: String, ms: Long) = sp.edit().putLong("skipend_$key", ms).apply()
    /** 播放器里手势调过的亮度，-1 跟随系统 */
    var playerBrightness: Float
        get() = sp.getFloat("player_bright", -1f)
        set(v) { sp.edit().putFloat("player_bright", v).apply() }

    // ---------- 看过的集（在线：站点|影片 → 集地址集合） ----------
    private val watchSp by lazy { appCtx.getSharedPreferences("watched", Context.MODE_PRIVATE) }
    fun watched(siteKey: String, vodId: String): Set<String> = watchSp.getStringSet("$siteKey|$vodId", emptySet()) ?: emptySet()
    fun markWatched(siteKey: String, vodId: String, epUrl: String) {
        if (epUrl.isBlank()) return
        val cur = watched(siteKey, vodId)
        if (epUrl !in cur) watchSp.edit().putStringSet("$siteKey|$vodId", HashSet(cur).apply { add(epUrl) }).apply()
    }
    /** 选集倒序（按影片记） */
    fun epReverse(siteKey: String, vodId: String) = sp.getBoolean("eprev_$siteKey|$vodId", false)
    fun setEpReverse(siteKey: String, vodId: String, v: Boolean) = sp.edit().putBoolean("eprev_$siteKey|$vodId", v).apply()
    /** 画面比例 0 适应 1 填充 2 拉伸 3 16:9 4 4:3 */
    var scaleMode: Int
        get() = sp.getInt("scale_mode", 0); set(v) { sp.edit().putInt("scale_mode", v).apply() }
    /** 双击：0 左右快退快进/中间暂停  1 只暂停 */
    var doubleTapSeek: Boolean
        get() = sp.getBoolean("dtap_seek", true); set(v) { sp.edit().putBoolean("dtap_seek", v).apply() }
    var seekStepSec: Int
        get() = sp.getInt("seek_step", 10); set(v) { sp.edit().putInt("seek_step", v).apply() }
    /** 离开 App 时自动画中画 / 后台继续播放声音 */
    var autoPip: Boolean
        get() = sp.getBoolean("auto_pip", true); set(v) { sp.edit().putBoolean("auto_pip", v).apply() }
    var bgAudio: Boolean
        get() = sp.getBoolean("bg_audio", false); set(v) { sp.edit().putBoolean("bg_audio", v).apply() }
    /** 播放页屏幕方向：0 按视频自动（竖屏视频竖着放）1 横屏 2 竖屏 3 跟随重力（四个方向） */
    var rotateMode: Int
        get() = sp.getInt("rotate_mode", 0); set(v) { sp.edit().putInt("rotate_mode", v).apply() }
}
