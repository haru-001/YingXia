package com.ggaag.filmbox.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsAdFilterTest {
    private fun segs(n: Int, dur: String, dir: String, start: Int = 0) = (start until start + n).joinToString("") { "#EXTINF:$dur,\n$dir/seg$it.ts\n" }

    @Test fun ruleRemovesFfzyAdBlock() {
        val m3u8 = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:7\n" +
            segs(20, "6.000000", "/20241001/abc/2000kb/hls") +
            "#EXT-X-DISCONTINUITY\n" + segs(3, "6.666667", "/20241001/abc/2000kb/hls", 100) +
            "#EXT-X-DISCONTINUITY\n" + segs(20, "6.000000", "/20241001/abc/2000kb/hls", 20) + "#EXT-X-ENDLIST\n"
        val r = HlsAdFilter.filter(m3u8, "https://vip.ffzy-online5.com/20241001/abc/2000kb/hls/index.m3u8")
        assertNotNull(r); r!!
        assertEquals(3, r.removed)
        assertFalse(r.text.contains("seg100.ts"))
        assertTrue(r.text.contains("https://vip.ffzy-online5.com/20241001/abc/2000kb/hls/seg39.ts"))
        assertTrue(r.text.trimEnd().endsWith("#EXT-X-ENDLIST"))
    }

    @Test fun genericRemovesForeignHostGroup() {
        val m3u8 = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n" + segs(15, "5.000", "https://cdn.a.com/v") +
            "#EXT-X-DISCONTINUITY\n" + segs(2, "5.000", "https://ads.b.net/x", 50) +
            "#EXT-X-DISCONTINUITY\n" + segs(15, "5.000", "https://cdn.a.com/v", 15) + "#EXT-X-ENDLIST\n"
        val r = HlsAdFilter.filter(m3u8, "https://cdn.a.com/v/index.m3u8")
        assertNotNull(r); r!!
        assertEquals(2, r.removed)
        assertFalse(r.text.contains("ads.b.net"))
    }

    @Test fun precisionGroupRemoved() {
        val m3u8 = "#EXTM3U\n" + segs(20, "4.000000", "a") + "#EXT-X-DISCONTINUITY\n" + segs(3, "3.12", "a", 90) +
            "#EXT-X-DISCONTINUITY\n" + segs(20, "4.000000", "a", 20) + "#EXT-X-ENDLIST\n"
        val r = HlsAdFilter.filter(m3u8, "https://x.example.com/p/index.m3u8")
        assertNotNull(r); assertEquals(3, r!!.removed)
    }

    @Test fun cleanPlaylistUntouched() {
        val m3u8 = "#EXTM3U\n" + segs(30, "6.000000", "a") + "#EXT-X-ENDLIST\n"
        assertNull(HlsAdFilter.filter(m3u8, "https://x.example.com/p/index.m3u8"))
    }

    @Test fun longGroupNeverRemovedByRule() {
        // 规则 6.666667 命中但这一段有 30 片，是正片，不能删
        val m3u8 = "#EXTM3U\n" + segs(20, "6.000000", "h") + "#EXT-X-DISCONTINUITY\n" + segs(30, "6.666667", "h", 100) +
            "#EXT-X-DISCONTINUITY\n" + segs(5, "6.000000", "h", 20) + "#EXT-X-ENDLIST\n"
        val r = HlsAdFilter.filter(m3u8, "https://vip.ffzy-online5.com/x/index.m3u8")
        assertTrue(r == null || r.text.contains("seg129.ts"))
    }

    @Test fun cueOutRemoved() {
        val m3u8 = "#EXTM3U\n" + segs(10, "6.0", "m") + "#EXT-X-CUE-OUT:DURATION=12\n" + segs(2, "6.0", "m", 70) + "#EXT-X-CUE-IN\n" + segs(10, "6.0", "m", 10) + "#EXT-X-ENDLIST\n"
        val r = HlsAdFilter.filter(m3u8, "https://x.example.com/p/index.m3u8")
        assertNotNull(r); assertEquals(2, r!!.removed); assertFalse(r.text.contains("seg70"))
    }

    @Test fun absolutizeKeys() {
        val t = HlsAdFilter.absolutize("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key.key\"\n#EXTINF:5,\n0.ts\n", "https://h.com/a/b/index.m3u8")
        assertTrue(t.contains("URI=\"https://h.com/a/b/key.key\"")); assertTrue(t.contains("https://h.com/a/b/0.ts"))
    }

    @Test fun rulesParse() {
        val l = AdRules.parse(AdRules.BUILTIN)
        assertTrue(l.size >= 5)
        assertTrue(AdRules.forUrl("https://vip.ffzy-play.com/x.m3u8").isNotEmpty())
        assertTrue(AdRules.forUrl("https://example.com/x.m3u8").isEmpty())
        l.flatMap { it.regex }.filter { it.contains("#EXT") }.forEach { Regex(it) }
    }

    // 5.7.0：删掉中间切片的地方要有 DISCONTINUITY，否则时间戳跳变，电视投屏音画不同步
    @Test fun minorityCutAddsDiscontinuity() {
        val m3u8 = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n" + segs(15, "6.000000", "https://cdn.a.com/v/main") +
            segs(2, "6.000000", "https://cdn.a.com/v/adx", 50) + segs(15, "6.000000", "https://cdn.a.com/v/main", 15) + "#EXT-X-ENDLIST\n"
        val r = HlsAdFilter.filter(m3u8, "https://cdn.a.com/v/index.m3u8")
        assertNotNull(r); assertEquals(2, r!!.removed)
        val lines = r.text.lines()
        val i = lines.indexOfFirst { it.endsWith("main/seg15.ts") }
        assertEquals("#EXT-X-DISCONTINUITY", lines[i - 2])
        assertEquals(1, lines.count { it == "#EXT-X-DISCONTINUITY" })
    }

    @Test fun markerCutAddsDiscontinuity() {
        val m3u8 = "#EXTM3U\n" + segs(6, "4.0", "https://c.com/v") + "#EXT-X-CUE-OUT:8\n" + segs(2, "4.0", "https://c.com/v", 40) +
            "#EXT-X-CUE-IN\n" + segs(6, "4.0", "https://c.com/v", 6) + "#EXT-X-ENDLIST\n"
        val r = HlsAdFilter.filter(m3u8, "https://c.com/v/index.m3u8")!!
        val lines = r.text.lines()
        val i = lines.indexOfFirst { it.endsWith("v/seg6.ts") }
        assertEquals("#EXT-X-DISCONTINUITY", lines[i - 2])
        assertFalse(r.text.contains("seg40"))
    }

    @Test fun bestVariantKeepsSeparateAudio() {
        val master = "#EXTM3U\n#EXT-X-VERSION:6\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aac\",NAME=\"中文\",DEFAULT=YES,URI=\"audio/zh.m3u8\"\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"other\",NAME=\"x\",URI=\"audio/x.m3u8\"\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720,AUDIO=\"aac\"\nv720/index.m3u8\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080,AUDIO=\"aac\"\nv1080/index.m3u8\n"
        val v = HlsAdFilter.bestVariant(master, "https://h.com/p/master.m3u8")!!
        assertEquals("https://h.com/p/v1080/index.m3u8", v.url)
        val m = v.master!!
        assertTrue(m.contains("URI=\"https://h.com/p/audio/zh.m3u8\""))
        assertFalse(m.contains("audio/x.m3u8")); assertFalse(m.contains("v720"))
        val plain = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=640x360\na.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2,RESOLUTION=1280x720\nb.m3u8\n"
        val p = HlsAdFilter.bestVariant(plain, "https://h.com/x/m.m3u8")!!
        assertEquals("https://h.com/x/b.m3u8", p.url); assertNull(p.master)
    }
}
