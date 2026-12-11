package com.ggaag.filmbox.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 5.8.0：接力消息、配对列表、片源下沉、备份过滤 */
class MultiDeviceTest {
    @Test fun handoffVodRoundTrip() {
        val v = Vod("123", "繁花", "http://p/1.jpg", siteKey = "ffzy", siteName = "非凡")
        val site = Source("ffzy", "非凡", "https://api.ffzy.com/api.php/provide/vod/", mapOf("Referer" to "https://x"))
        val s = DeviceLink.Handoff.vod(v, site, 1, "ffm3u8", listOf("第1集" to "https://a/1.m3u8", "第2集" to "https://a/2.m3u8"), 1, 754_000)
        val m = DeviceLink.Handoff.decode(s) as DeviceLink.Handoff.Msg.VodMsg
        assertEquals("繁花", m.vod.name); assertEquals("ffzy", m.vod.siteKey)
        assertEquals(site.api, m.site!!.api); assertEquals("https://x", m.site!!.headers["Referer"])
        assertEquals(1, m.index); assertEquals(754_000L, m.pos); assertEquals("ffm3u8", m.lineName)
        assertEquals("https://a/2.m3u8", m.eps[1].second)
    }

    @Test fun handoffUrlAndBadInput() {
        val s = DeviceLink.Handoff.url("本地.mp4", "http://192.168.1.5:40000/t/x/video.mp4", mapOf("Referer" to "r"), 5000)
        val m = DeviceLink.Handoff.decode(s) as DeviceLink.Handoff.Msg.UrlMsg
        assertEquals(5000L, m.pos); assertEquals("r", m.headers["Referer"])
        assertNull(DeviceLink.Handoff.decode("{\"t\":\"url\",\"url\":\"file:///sdcard/a.mp4\"}"))
        assertNull(DeviceLink.Handoff.decode("不是 json"))
        // 集数越界时夹到范围内
        val bad = "{\"t\":\"vod\",\"i\":9,\"vod\":{\"id\":\"1\"},\"eps\":[[\"1\",\"u\"]]}"
        assertEquals(0, (DeviceLink.Handoff.decode(bad) as DeviceLink.Handoff.Msg.VodMsg).index)
    }

    @Test fun peersMergeAndParse() {
        val a = DeviceLink.Peer("客厅电视", "192.168.1.9:9978", "k1", true)
        val b = DeviceLink.Peer("我的手机", "192.168.1.20:9978", "k2", false)
        var l = DeviceLink.merge(emptyList(), a); l = DeviceLink.merge(l, b)
        l = DeviceLink.merge(l, a.copy(host = "192.168.1.10:9978", key = "k3"))   // 电视换了 IP：同名替换
        assertEquals(2, l.size); assertEquals("k3", l.first().key)
        val json = org.json.JSONArray().apply { l.forEach { put(it.toJson()) } }.toString()
        assertEquals(l, DeviceLink.parsePeers(json))
        assertTrue(DeviceLink.parsePeers("坏的").isEmpty())
    }

    @Test fun sinkDeadSources() {
        val l = listOf("a", "b", "c", "d")
        assertEquals(listOf("a", "c", "b", "d"), SourceHealth.sink(l, { it }, { it == "b" || it == "d" }))
        assertNull(SourceHealth.sink(listOf("a", "b"), { it }, { it == "b" }))   // 已经在最后，不用动
        val stats = mapOf("a" to SourceHealth.Stat(1.0, 900.0, 3, 0), "b" to SourceHealth.Stat(1.0, 200.0, 2, 0), "c" to SourceHealth.Stat(0.2, 100.0, 5, 4))
        assertEquals(listOf("b" to 200L, "a" to 900L), SourceHealth.fastest(listOf("a", "b", "c", "x"), 3, stats))
    }

    @Test fun backupSkipsObsoleteAndLocal() {
        assertFalse(Backup.keep("kids_limit")); assertFalse(Backup.keep("kids_pin")); assertFalse(Backup.keep("mig_580"))
        assertFalse(Backup.keep("pair_peers")); assertFalse(Backup.keep("dav_pass"))
        assertTrue(Backup.keep("sources")); assertTrue(Backup.keep("auto_next"))
    }
}
