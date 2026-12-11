package com.ggaag.filmbox.player

import com.ggaag.filmbox.data.Net
import com.ggaag.filmbox.data.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 外挂字幕（5.0.0）：srt / vtt / ass / ssa 自己解析、自己画在画面上，所以 Exo 和 VLC 都能用，还能调偏移。
 * 内嵌字幕走内核（Exo 的 onCues）。
 */
object Subtitles {
    data class Cue(val start: Long, val end: Long, val text: String)

    // 5.8.0 投屏下发字幕：把当前字幕（带上用户调的偏移）转成 SRT（DLNA 电视）/ WebVTT（Chromecast）
    private fun stamp(ms: Long, sep: Char): String { val t = ms.coerceAtLeast(0); return "%02d:%02d:%02d%c%03d".format(t / 3600000, t / 60000 % 60, t / 1000 % 60, sep, t % 1000) }
    fun toSrt(cues: List<Cue>, offset: Long = 0): String = cues.filter { it.end + offset > 0 }.mapIndexed { i, c ->
        "${i + 1}\n${stamp(c.start + offset, ',')} --> ${stamp(c.end + offset, ',')}\n${c.text.trim()}\n"
    }.joinToString("\n")
    fun toVtt(cues: List<Cue>, offset: Long = 0): String = "WEBVTT\n\n" + cues.filter { it.end + offset > 0 }.joinToString("\n") { c ->
        "${stamp(c.start + offset, '.')} --> ${stamp(c.end + offset, '.')}\n${c.text.trim()}\n"
    }

    /** 字节 → 文本：BOM、UTF-8，不是合法 UTF-8 就按 GB18030（国内字幕大多是 GBK） */
    fun decode(b: ByteArray): String {
        if (b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return String(b, 2, b.size - 2, Charsets.UTF_16LE)
        if (b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return String(b, 2, b.size - 2, Charsets.UTF_16BE)
        val off = if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) 3 else 0
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(b, off, b.size - off)).toString()
        } catch (_: CharacterCodingException) { String(b, Charset.forName("GB18030")) }
    }

    fun parse(text0: String): List<Cue> {
        val text = text0.replace("\r\n", "\n").replace('\r', '\n')
        val out = if (text.contains("[Events]", true) || text.trimStart().startsWith("[Script Info]", true)) parseAss(text) else parseSrt(text)
        return out.sortedBy { it.start }
    }

    private val tsRe = Regex("""(?:(\d+):)?(\d{1,2}):(\d{1,2})[,.](\d{1,3})""")
    private fun ts(s: String): Long? {
        val m = tsRe.find(s.trim()) ?: return null
        val h = m.groupValues[1].ifEmpty { "0" }.toLong(); val mi = m.groupValues[2].toLong(); val se = m.groupValues[3].toLong()
        val ms = m.groupValues[4].padEnd(3, '0').toLong()
        return ((h * 60 + mi) * 60 + se) * 1000 + ms
    }

    /** SRT 和 WebVTT */
    private fun parseSrt(text: String): List<Cue> {
        val out = ArrayList<Cue>()
        for (block in text.split(Regex("\n\\s*\n"))) {
            val lines = block.lines().filter { it.isNotBlank() }
            val i = lines.indexOfFirst { it.contains("-->") }
            if (i < 0) continue
            val (a, b) = lines[i].split("-->").let { it[0] to it.getOrElse(1) { "" } }
            val s = ts(a) ?: continue; val e = ts(b.trim().substringBefore(' ')) ?: continue
            val body = lines.drop(i + 1).joinToString("\n") { it.replace(Regex("<[^>]+>"), "").replace(Regex("\\{[^}]*\\}"), "") }.trim()
            if (body.isNotEmpty()) out += Cue(s, e, body)
        }
        return out
    }

    /** ASS / SSA：按 Format 行找 Start / End / Text，去掉 {\\xxx} 特效，\\N 换行 */
    private fun parseAss(text: String): List<Cue> {
        val out = ArrayList<Cue>()
        var fmt = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
        var inEvents = false
        for (l in text.lines()) {
            val t = l.trim()
            if (t.startsWith("[")) { inEvents = t.equals("[Events]", true); continue }
            if (!inEvents) continue
            if (t.startsWith("Format:", true)) { fmt = t.substringAfter(':').split(',').map { it.trim().lowercase() }; continue }
            if (!t.startsWith("Dialogue:", true)) continue
            val parts = t.substringAfter(':').split(',', limit = fmt.size)
            if (parts.size < fmt.size) continue
            val s = ts(parts[fmt.indexOf("start")]) ?: continue
            val e = ts(parts[fmt.indexOf("end")]) ?: continue
            val body = parts[fmt.indexOf("text").coerceAtLeast(fmt.size - 1)].replace(Regex("\\{[^}]*\\}"), "").replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ").trim()
            if (body.isNotEmpty()) out += Cue(s, e, body)
        }
        // 同一时间的多行（双语字幕常拆成两条 Dialogue）合并
        return out.groupBy { it.start to it.end }.map { (k, v) -> Cue(k.first, k.second, v.joinToString("\n") { it.text }) }
    }

    /** 某个时间点要显示的文字（cues 已按开始时间排好） */
    fun at(cues: List<Cue>, ms: Long): String? {
        if (cues.isEmpty()) return null
        var lo = 0; var hi = cues.size - 1; var idx = -1
        while (lo <= hi) { val mid = (lo + hi) / 2; if (cues[mid].start <= ms) { idx = mid; lo = mid + 1 } else hi = mid - 1 }
        if (idx < 0) return null
        // 往回看几条，处理重叠
        val hits = (maxOf(0, idx - 5)..idx).map { cues[it] }.filter { ms < it.end }
        return hits.joinToString("\n") { it.text }.ifEmpty { null }
    }

    // ---------------- 在线搜字幕：射手网 assrt.net 开放接口（需要 token）
    data class Online(val id: Long, val name: String, val lang: String)
    data class OnlineFile(val name: String, val url: String)

    private fun api(path: String): JSONObject {
        val req = Request.Builder().url("https://api.assrt.net/v1/$path").header("User-Agent", Net.UA).build()
        val body = Net.strictClient.newCall(req).execute().use { it.body!!.string() }
        val j = JSONObject(body)
        if (j.optInt("status", 0) != 0) throw RuntimeException(j.optString("errmsg").ifBlank { "射手网返回错误 ${j.optInt("status")}" })
        return j
    }

    suspend fun search(q: String): List<Online> = withContext(Dispatchers.IO) {
        val tk = Store.assrtToken.ifBlank { throw RuntimeException("先在「设置 → 字幕」里填射手网 token") }
        val a = api("sub/search?token=$tk&cnt=15&q=" + URLEncoder.encode(q, "UTF-8")).optJSONObject("sub")?.optJSONArray("subs") ?: return@withContext emptyList()
        (0 until a.length()).map { a.getJSONObject(it) }.map { o ->
            val langs = o.optJSONObject("lang")?.optString("desc").orEmpty()
            Online(o.optLong("id"), o.optString("native_name").ifBlank { o.optString("videoname") }, langs)
        }
    }

    /** 一个字幕包里的文件（压缩包会拆开列出来，只留字幕文件） */
    suspend fun files(id: Long): List<OnlineFile> = withContext(Dispatchers.IO) {
        val s = api("sub/detail?token=${Store.assrtToken}&id=$id").optJSONObject("sub")?.optJSONArray("subs")?.optJSONObject(0) ?: return@withContext emptyList()
        val fl = s.optJSONArray("filelist")
        val list = if (fl != null && fl.length() > 0) (0 until fl.length()).map { fl.getJSONObject(it) }.map { OnlineFile(it.optString("f"), it.optString("url")) }
            else listOf(OnlineFile(s.optString("filename"), s.optString("url")))
        list.filter { it.url.isNotBlank() && Regex("\\.(srt|ass|ssa|vtt)$", RegexOption.IGNORE_CASE).containsMatchIn(it.name) }
    }

    suspend fun download(url: String): List<Cue> = withContext(Dispatchers.IO) { parse(decode(Net.getBytes(url))) }

    /** 搜索词：片名 + 集数（S01E02 / 第2集）去掉多余符号 */
    fun query(show: String, ep: String): String {
        val n = Regex("""\d+""").find(ep)?.value?.toIntOrNull()
        return if (n != null && ep != show) "$show E%02d".format(n) else show
    }
}
