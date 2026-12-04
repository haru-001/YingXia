package com.ggaag.filmbox.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 5.1.0 短视频：收藏存取、横竖屏判断、全屏地址 */
class ShortsTest {
    @Test fun jsonRoundTrip() {
        val a = Shorts.Item("BV1czkzzMEip", 44125193265, "买瓜剧组的日常", "https://i0.hdslb.com/x.jpg", "up主", "", 253, 1080, 1952, 12345, 678, "日常")
        val b = Shorts.Item.fromJson(org.json.JSONObject(a.toJson().toString()))
        assertEquals(a, b); assertTrue(b.vertical)
        assertFalse(a.copy(w = 1920, h = 1080).vertical)
        assertEquals("bshort:BV1czkzzMEip:44125193265", Shorts.scheme(a))
    }
    @Test fun counts() { assertEquals("1.2万", Shorts.fmtCount(12345)); assertEquals("999", Shorts.fmtCount(999)) }

    @Test fun extract() {
        assertEquals("https://alimov2.a.kwimgs.com/upic/a.mp4?x=1", Shorts.extractUrl("{\"code\":200,\"data\":\"https://alimov2.a.kwimgs.com/upic/a.mp4?x=1\\n\"}", "data"))
        assertEquals("https://a.com/b.mp4", Shorts.extractUrl("{\"x\":{\"v\":\"https:\\/\\/a.com\\/b.mp4\"}}", ""))
        assertEquals("https://a.com/c.mp4", Shorts.extractUrl("{\"r\":{\"u\":\"https://a.com/c.mp4\"}}", "r.u"))
        assertEquals("https://a.com/d.mp4", Shorts.extractUrl("https://a.com/d.mp4\n", ""))
        assertEquals("https://alimov2.a.kwimgs.com/x.mp4", Shorts.mirror("https://txmov2.a.kwimgs.com/x.mp4"))
        assertEquals(null, Shorts.mirror("https://a.com/x.mp4"))
    }
}
