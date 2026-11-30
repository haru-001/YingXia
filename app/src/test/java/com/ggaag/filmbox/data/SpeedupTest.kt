package com.ggaag.filmbox.data

import com.ggaag.filmbox.ui.SearchCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/** 4.6.0 提速相关的纯逻辑 */
class SpeedupTest {
    @Test fun dnsPutsIpv4First() {
        val v6 = InetAddress.getByName("2001:db8::1")
        val v4a = InetAddress.getByName("192.0.2.1")
        val v4b = InetAddress.getByName("192.0.2.2")
        assertEquals(listOf(v4a, v4b, v6), Net.FastDns.order(listOf(v6, v4a, v4b)))
        // 只有 IPv6 的主机照常返回
        assertEquals(listOf(v6), Net.FastDns.order(listOf(v6)))
    }

    @Test fun searchSettlesEarly() {
        fun v(site: String, name: String) = Vod(id = "1", name = name, siteKey = site)
        // 搜完 80% 就收起进度条
        assertTrue(SearchCache.settled("x", 8, 10, emptyList()))
        assertFalse(SearchCache.settled("x", 7, 10, emptyList()))
        // 两个源搜到同名片也收起
        assertTrue(SearchCache.settled("繁花", 2, 30, listOf(v("a", "繁花"), v("b", "繁花 "))))
        assertFalse(SearchCache.settled("繁花", 2, 30, listOf(v("a", "繁花"), v("a", "繁花"))))
        assertFalse(SearchCache.settled("繁花", 2, 30, listOf(v("a", "繁花"), v("b", "繁花似锦"))))
    }
}
