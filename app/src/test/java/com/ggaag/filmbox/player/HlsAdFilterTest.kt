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
}
