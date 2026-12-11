package com.ggaag.filmbox.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.upstream.ParsingLoadable
import java.io.ByteArrayInputStream
import java.io.InputStream

/** Exo 用：解析 m3u8 前先去广告 */
@OptIn(UnstableApi::class)
class AdFilterParserFactory : HlsPlaylistParserFactory {
    private val base = DefaultHlsPlaylistParserFactory()
    override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> = wrap(base.createPlaylistParser())
    override fun createPlaylistParser(multivariantPlaylist: HlsMultivariantPlaylist, previousMediaPlaylist: HlsMediaPlaylist?): ParsingLoadable.Parser<HlsPlaylist> =
        wrap(base.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist))

    private fun wrap(p: ParsingLoadable.Parser<HlsPlaylist>) = ParsingLoadable.Parser<HlsPlaylist> { uri, input ->
        val bytes = input.readBytes()
        val filtered = runCatching { HlsAdFilter.filter(String(bytes, Charsets.UTF_8), uri.toString()) }.getOrNull()
        filtered?.let { HlsAdFilter.onFiltered?.invoke(it.removed) }
        p.parse(uri, ByteArrayInputStream(filtered?.text?.toByteArray(Charsets.UTF_8) ?: bytes) as InputStream)
    }
}

/**
 * m3u8 去广告。纯 Kotlin，不依赖 Android（单元测试直接跑）。手机播放、下载、投屏中转共用这一套。
 *
 * 1. 站点规则：兼容 TVBox / 影视仓配置里的 "rules"（hosts + regex）。内置一份常见采集站规则（AdRules.BUILTIN），
 *    导入 TVBox 配置时会把配置里的规则合并进来。regex 带 #EXT 标签的按正则整段删除；纯数字按「不连续分组的第一片时长
 *    或分组总时长」匹配，负数只匹配分组最后一片。
 * 2. 通用识别（任何源都跑）：
 *    - 切片目录/域名的少数派（广告素材和正片放在不同目录）
 *    - #EXT-X-CUE-OUT / SCTE-35 / DATERANGE 广告标记，地址带 ad/advert/preroll 等关键字
 *    - 被 #EXT-X-DISCONTINUITY 隔开的短分组：域名不同，或只有 1–2 片且目录不同
 *    - 切片时长小数位数和正片不一样的短分组（广告素材常用另一种编码参数）
 * 3. 安全阀：单个规则命中超过 20 片的整段不删；总删除量超过 35% 或删完不是有效列表，就原样返回。
 */
object HlsAdFilter {
    class Result(val text: String, val removed: Int)

    /** 每次过滤后回调删掉的切片数（播放器拿来提示「已跳过 N 段广告」） */
    @Volatile var onFiltered: ((Int) -> Unit)? = null

    private const val DISC = "#EXT-X-DISCONTINUITY"
    private val adUri = Regex("(?i)(^|[/?&=_.-])(ads?|adv|advert(ise(ment)?)?|adjump|commercial|preroll|pre-roll|midroll|mid-roll|postroll|sponsor|scte|vast|vmap|interstitial|bumper)([/?&=_.-]|$)")
    private val adDomains = listOf("adservice", "adserver", "adsystem", "doubleclick", "googlesyndication", "advertising", "2mdn.net", "moatads")
    private val extinf = Regex("#EXTINF:\\s*([\\d.]+)")

    /** 返回 null 表示没有可删的（或判断不清，原样播放） */
    fun filter(raw: String, playlistUrl: String = ""): Result? {
        var text = raw.removePrefix("\uFEFF").replace("\r\n", "\n")
        if (!text.trimStart().startsWith("#EXTM3U") || !text.contains("#EXTINF") || text.contains("#EXT-X-STREAM-INF")) return null
        val total = segCount(text)
        if (total < 3) return null
        val vod = text.contains("#EXT-X-ENDLIST")
        // 直播列表（没有 ENDLIST）一律不动：直播列表每几秒刷新一次，删切片、去掉开头的 DISCONTINUITY 会让
        // 媒体序号 / 不连续序号前后对不上，播放器认为列表错乱，表现就是「播几秒就卡住不动」
        if (!vod) return null
        text = absolutize(text, playlistUrl)
        var removed = 0

        // 1. 站点规则
        val rules = AdRules.forUrl(playlistUrl.ifBlank { firstSeg(text) })
        if (rules.isNotEmpty()) {
            for (r in rules.filter { it.contains(DISC) || it.contains("#EXTINF") || it.contains("#EXT-X-CUE") }) {
                val re = runCatching { Regex(r) }.getOrNull() ?: continue
                val hits = re.findAll(text).map { it.value.replace("#EXT-X-ENDLIST", "") }.filter { it.isNotBlank() && segCount(it) in 1..20 }.toList()
                for (h in hits.distinct()) { val n = text.split(h).size - 1; text = text.replace(h, if (h.trimStart().startsWith(DISC)) "$DISC\n" else ""); removed += segCount(h) * n }
            }
            val nums = rules.filter { it.toDoubleOrNull()?.let { d -> d != 0.0 } == true }
            if (nums.isNotEmpty()) {
                val gs = groups(text)
                val keep = gs.filter { g ->
                    if (g.segs == 0 || g.segs > 20) return@filter true
                    val ds = extinf.findAll(g.lines.joinToString("\n")).map { it.groupValues[1] }.toList()
                    if (ds.isEmpty()) return@filter true
                    val first = ds.first().toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString() ?: ds.first()
                    val last = ds.last().toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString() ?: ds.last()
                    val sum = ds.sumOf { it.toBigDecimalOrNull() ?: java.math.BigDecimal.ZERO }.stripTrailingZeros().toPlainString()
                    val hit = nums.any { n -> if (n.startsWith("-")) last.startsWith(n.drop(1)) || ds.last().startsWith(n.drop(1)) else first.startsWith(n) || ds.first().startsWith(n) || sum.startsWith(n) }
                    if (hit) removed += g.segs
                    !hit
                }
                if (keep.size != gs.size) text = keep.joinToString("") { it.text() }
            }
        }

        // 2. 通用识别
        minority(text)?.let { (t, n) -> text = t; removed += n }
        markers(text)?.let { (t, n) -> text = t; removed += n }
        if (vod && text.contains(DISC)) {
            shortGroups(text)?.let { (t, n) -> text = t; removed += n }
            precisionGroups(text)?.let { (t, n) -> text = t; removed += n }
        }

        if (removed == 0) return null
        if (removed > total * 0.35) return null
        val out = normalize(text).let { if (vod && !it.contains("#EXT-X-ENDLIST")) it + "#EXT-X-ENDLIST\n" else it }
        if (!playable(out)) return null
        return Result(out, removed)
    }

    // ---------------------------------------------------------------- 工具

    private fun segCount(t: String) = t.lineSequence().count { val l = it.trim(); l.isNotEmpty() && !l.startsWith("#") }
    private fun firstSeg(t: String) = t.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }.orEmpty()

    fun resolve(base: String, rel: String): String {
        if (rel.startsWith("http://", true) || rel.startsWith("https://", true) || base.isBlank()) return rel
        return runCatching { java.net.URI(base.replace(" ", "%20")).resolve(rel.replace(" ", "%20")).toString() }.getOrElse {
            if (rel.startsWith("/")) base.substringBefore("://") + "://" + base.substringAfter("://").substringBefore('/') + rel
            else base.substringBeforeLast('/') + "/" + rel
        }
    }

    private val uriAttr = Regex("URI=\"([^\"]+)\"")

    class Variant(val url: String, val master: String?)
    /**
     * 5.7.0 投屏用：主列表里挑分辨率最高（同分辨率挑码率最高）的一路。
     * 这一路音频单独放在 #EXT-X-MEDIA:TYPE=AUDIO 里时，只给电视视频列表就没声音（或者电视自己拿别的音轨去对，音画错位），
     * 这时返回只留这一路 + 它用到的音轨/字幕的精简主列表（地址都转成绝对地址），否则 master=null 直接给子列表。
     */
    fun bestVariant(master: String, base: String): Variant? {
        val lines = master.removePrefix("\uFEFF").replace("\r\n", "\n").lines()
        var best = -1L; var bestInf: String? = null; var bestUrl: String? = null
        lines.forEachIndexed { i, l ->
            if (!l.startsWith("#EXT-X-STREAM-INF")) return@forEachIndexed
            val bw = Regex("[^-]BANDWIDTH=(\\d+)").find(l)?.groupValues?.get(1)?.toLongOrNull() ?: 0
            val res = Regex("RESOLUTION=(\\d+)x(\\d+)").find(l)?.let { it.groupValues[1].toLong() * it.groupValues[2].toLong() } ?: 0
            val score = res * 1_000_000_000L + bw
            val next = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") } ?: return@forEachIndexed
            if (score >= best) { best = score; bestInf = l.trim(); bestUrl = resolve(base, next.trim()) }
        }
        val inf = bestInf ?: return null; val url = bestUrl ?: return null
        fun attr(l: String, k: String) = Regex("(?:^|[:,])$k=\"([^\"]*)\"").find(l)?.groupValues?.get(1)
        val groups = listOf("AUDIO", "SUBTITLES").mapNotNull { k -> attr(inf, k)?.let { k to it } }
        val media = lines.map { it.trim() }.filter { l -> l.startsWith("#EXT-X-MEDIA") && groups.any { (k, g) -> attr(l, "TYPE")?.equals(k) != false && attr(l, "GROUP-ID") == g } }
        if (media.none { it.contains("TYPE=AUDIO") && it.contains("URI=") }) return Variant(url, null)
        val head = lines.map { it.trim() }.filter { it.startsWith("#EXT-X-VERSION") || it.startsWith("#EXT-X-INDEPENDENT-SEGMENTS") }
        val out = (listOf("#EXTM3U") + head + media.map { l -> uriAttr.replace(l) { m -> "URI=\"" + resolve(base, m.groupValues[1]) + "\"" } } + inf + url).joinToString("\n") + "\n"
        return Variant(url, out)
    }

    /** 切片和 KEY/MAP 地址都转成绝对地址（投屏时 m3u8 由手机转发，相对地址会指错） */
    fun absolutize(text: String, base: String): String {
        if (base.isBlank()) return text
        return text.lineSequence().joinToString("\n") { raw ->
            val l = raw.trim()
            when {
                l.isEmpty() -> l
                l.startsWith("#EXT-X-KEY") || l.startsWith("#EXT-X-MAP") || l.startsWith("#EXT-X-MEDIA") ->
                    uriAttr.replace(l) { m -> "URI=\"" + resolve(base, m.groupValues[1]) + "\"" }
                l.startsWith("#") -> l
                else -> resolve(base, l)
            }
        }.let { if (it.endsWith("\n")) it else it + "\n" }
    }

    private class Group {
        val lines = ArrayList<String>(); var segs = 0; var dur = 0.0; var host = ""; var dir = ""; var adLike = 0
        fun add(raw: String) {
            lines += raw
            val l = raw.trim()
            extinf.find(l)?.let { if (l.startsWith("#EXTINF")) dur += it.groupValues[1].toDoubleOrNull() ?: 0.0 }
            if (l.isEmpty() || l.startsWith("#")) { if (l.startsWith("#EXT-X-CUE") || l.contains("SCTE35")) adLike++; return }
            segs++
            if (adUri.containsMatchIn(l) || adDomains.any { l.contains(it, true) }) adLike++
            if (host.isEmpty()) host = l.substringAfter("://", "").substringBefore('/')
            if (dir.isEmpty()) dir = l.substringBefore('?').substringBeforeLast('/', "")
        }
        fun text() = lines.joinToString("") { "$it\n" }
    }

    private fun groups(text: String): List<Group> {
        val out = ArrayList<Group>(); var g = Group()
        for (raw in text.split('\n')) {
            if (raw.isEmpty()) continue
            if (raw.trim().startsWith(DISC) && !raw.trim().startsWith("#EXT-X-DISCONTINUITY-SEQUENCE") && g.segs > 0) { out += g; g = Group() }
            g.add(raw)
        }
        if (g.lines.isNotEmpty()) out += g
        return out
    }

    /** 切片目录（或域名）的少数派 */
    private fun minority(text: String): Pair<String, Int>? {
        val segs = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
        if (segs.size < 10) return null
        fun dir(u: String) = u.substringBefore('?').substringBeforeLast('/')
        fun host(u: String) = u.substringAfter("://", "").substringBefore('/')
        var key: (String) -> String = ::dir
        var counts = segs.groupingBy(key).eachCount()
        if (counts.size < 2) return null
        if (counts.values.max() < segs.size * 0.8) {
            key = ::host; counts = segs.groupingBy(key).eachCount()
            if (counts.size < 2 || counts.values.max() < segs.size * 0.8) return null
        }
        val main = counts.maxBy { it.value }.key
        // 别的目录也有大量切片的（比如正片本来就分两个目录）不当广告
        val bad = counts.filter { it.key != main && it.value <= 15 }.keys
        if (bad.isEmpty()) return null
        val n = segs.count { key(it) in bad }
        if (n > segs.size * 0.3) return null
        val sb = StringBuilder(); val pending = ArrayList<String>(); var cut = false; var seen = false
        for (raw in text.split('\n')) {
            val l = raw.trim(); if (l.isEmpty()) continue
            if (l.startsWith("#EXTINF") || l.startsWith("#EXT-X-BYTERANGE") || l.startsWith("#EXT-X-PROGRAM-DATE-TIME")) { pending += l; continue }
            if (l.startsWith("#")) { pending.forEach { sb.append(it).append('\n') }; pending.clear(); sb.append(l).append('\n'); continue }
            if (key(l) in bad) { pending.clear(); cut = true; continue }
            // 5.7.0：删掉切片的地方补 DISCONTINUITY。不补的话时间戳在这里跳一下，电视的解码器（以及部分手机硬解）
            // 会按旧时间轴继续算，表现就是投屏后音画不同步、越播差得越多
            if (cut && seen) sb.append(DISC).append('\n')
            cut = false; seen = true
            pending.forEach { sb.append(it).append('\n') }; pending.clear(); sb.append(l).append('\n')
        }
        return sb.toString() to n
    }

    /** CUE-OUT…CUE-IN、SCTE-35、带广告关键字的切片 */
    private fun markers(text: String): Pair<String, Int>? {
        val sb = StringBuilder(); val pending = ArrayList<String>(); var inBreak = false; var n = 0; var cut = false; var seen = false
        for (raw in text.split('\n')) {
            val l = raw.trim(); if (l.isEmpty()) continue
            if (l.startsWith("#EXT-X-CUE-OUT") && !l.startsWith("#EXT-X-CUE-OUT-CONT")) { pending.forEach { sb.append(it).append('\n') }; pending.clear(); inBreak = true; continue }
            if (l.startsWith("#EXT-X-CUE-IN")) { inBreak = false; pending.clear(); continue }
            if (l.startsWith("#")) {
                if (l.startsWith("#EXT-X-DATERANGE") && (l.contains("SCTE35", true) || l.contains("X-ASSET", true))) continue
                if (inBreak && !l.startsWith("#EXT-X-ENDLIST")) continue
                if (l.startsWith("#EXTINF") || l.startsWith("#EXT-X-BYTERANGE") || l.startsWith("#EXT-OATCLS-SCTE35") || l.startsWith("#EXT-X-CUE")) pending += l
                else { pending.forEach { sb.append(it).append('\n') }; pending.clear(); sb.append(l).append('\n') }
                continue
            }
            val adSig = pending.any { it.startsWith("#EXT-OATCLS-SCTE35") || it.startsWith("#EXT-X-CUE") }
            if (inBreak || adSig || adUri.containsMatchIn(l.substringAfter("://").substringAfter('/')) || adDomains.any { l.contains(it, true) }) { pending.clear(); n++; cut = true; continue }
            if (cut && seen) sb.append(DISC).append('\n')   // 5.7.0：同 minority，删除处补不连续标记
            cut = false; seen = true
            pending.filter { !it.startsWith("#EXT-X-CUE") && !it.startsWith("#EXT-OATCLS") }.forEach { sb.append(it).append('\n') }; pending.clear(); sb.append(l).append('\n')
        }
        return if (n == 0) null else sb.toString() to n
    }

    /** 不连续分组里的短组：域名不同 / 有广告特征 / 只有 1–2 片且目录不同 */
    private fun shortGroups(text: String): Pair<String, Int>? {
        val gs = groups(text)
        if (gs.size < 3) return null
        val main = gs.filter { it.segs > 0 }.maxByOrNull { if (it.dur > 0) it.dur else it.segs.toDouble() } ?: return null
        if (main.segs < 3) return null
        var n = 0
        val keep = gs.filterIndexed { i, g ->
            if (g === main || g.segs == 0) return@filterIndexed true
            val short = g.segs <= 2 || (main.dur > 0 && g.dur > 0 && g.dur < main.dur * 0.18 && g.segs <= 12)
            val diffHost = main.host.isNotEmpty() && g.host.isNotEmpty() && main.host != g.host
            val diffDir = main.dir.isNotEmpty() && g.dir.isNotEmpty() && main.dir != g.dir
            val ad = g.adLike > 0 || diffHost || (g.segs <= 2 && diffDir)
            val drop = short && ad && !(i == gs.lastIndex && !diffHost && g.adLike == 0)
            if (drop) n += g.segs
            !drop
        }
        return if (n == 0) null else keep.joinToString("") { it.text() } to n
    }

    private fun precision(l: String): Int {
        if (!l.startsWith("#EXTINF")) return -1
        val v = l.substringAfter(':').substringBefore(',').trim()
        return if ('.' in v) v.length - v.indexOf('.') - 1 else 0
    }

    /** 时长小数位数和正片不同的短分组（例如正片都是 6 位小数，广告是 3 位） */
    private fun precisionGroups(text: String): Pair<String, Int>? {
        val gs = groups(text)
        if (gs.size < 2) return null
        val all = gs.flatMap { g -> g.lines.map { precision(it.trim()) }.filter { it >= 0 } }
        if (all.size < 8) return null
        val counts = all.groupingBy { it }.eachCount()
        if (counts.size < 2) return null
        val (major, cnt) = counts.maxBy { it.value }
        if (cnt < all.size * 0.7) return null
        var n = 0
        val keep = gs.filterIndexed { i, g ->
            if (i == gs.lastIndex || g.segs == 0 || g.segs > 12) return@filterIndexed true
            val ps = g.lines.map { precision(it.trim()) }.filter { it >= 0 }
            val drop = ps.isNotEmpty() && ps.none { it == major }
            if (drop) n += g.segs
            !drop
        }
        if (n == 0 || n > all.size * 0.3) return null
        return keep.joinToString("") { it.text() } to n
    }

    /** 去掉开头和连续重复的 DISCONTINUITY，ENDLIST 前的也去掉 */
    private fun normalize(text: String): String {
        val sb = StringBuilder(); var seenMedia = false; var pendingDisc = false
        for (raw in text.split('\n')) {
            val l = raw.trim(); if (l.isEmpty()) continue
            if (l.startsWith(DISC) && !l.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE")) { if (seenMedia) pendingDisc = true; continue }
            if (pendingDisc) { if (!l.startsWith("#EXT-X-ENDLIST")) sb.append(DISC).append('\n'); pendingDisc = false }
            sb.append(l).append('\n')
            if (!l.startsWith("#")) seenMedia = true
        }
        return sb.toString()
    }

    private fun playable(t: String): Boolean {
        if (!t.startsWith("#EXTM3U")) return false
        var media = 0; var pending = false
        for (raw in t.split('\n')) {
            val l = raw.trim(); if (l.isEmpty()) continue
            if (l.startsWith("#EXTINF")) { if (pending) return false; pending = true }
            else if (!l.startsWith("#")) { media++; pending = false }
        }
        return media > 0 && !pending
    }
}
