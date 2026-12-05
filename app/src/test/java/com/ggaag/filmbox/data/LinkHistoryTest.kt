package com.ggaag.filmbox.data

import org.junit.Assert.*
import org.junit.Test

class LinkHistoryTest {
    private fun e(u: String, t: Long = 0) = LinkHistory.Entry(u, "抖音", "标题$u", time = t)

    @Test fun mergeDedupCap() {
        var l = emptyList<LinkHistory.Entry>()
        (1..12).forEach { l = LinkHistory.merge(l, e("u$it", it.toLong()), 10) }
        assertEquals(10, l.size); assertEquals("u12", l.first().url); assertEquals("u3", l.last().url)
        l = LinkHistory.merge(l, e("u5", 99), 10)
        assertEquals(10, l.size); assertEquals("u5", l.first().url); assertEquals(1, l.count { it.url == "u5" })
        assertTrue(LinkHistory.merge(l, e("x"), 0).isEmpty())
    }

    @Test fun roundTripAndKey() {
        val l = listOf(e("https://v.douyin.com/UhXlSx79DQw", 5).copy(cover = "c", author = "a", kind = "视频"))
        assertEquals(l, LinkHistory.parse(LinkHistory.dump(l)))
        assertEquals("https://v.douyin.com/UhXlSx79DQw", LinkHistory.keyOf("7.43 复制打开抖音，看看【某某的作品】 https://v.douyin.com/UhXlSx79DQw/ x@G.vs 12/05"))
        assertEquals("BV1xx411c7mD", LinkHistory.keyOf(" BV1xx411c7mD "))
    }
}
