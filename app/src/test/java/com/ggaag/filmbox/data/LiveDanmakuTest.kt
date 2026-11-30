package com.ggaag.filmbox.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** 虎牙弹幕用的极简 TARS 编解码：编出去再读回来要一致 */
class LiveDanmakuTest {
    @Test fun tarsRoundTrip() {
        val inner = LiveDanmaku.TarsOut().long(0, 35184380055108L).bool(1, true).str(2, "").str(3, "弹幕").long(4, 1199515615774L).long(5, 0).toBytes()
        val outer = LiveDanmaku.TarsOut().long(0, 1).bytes(1, inner).strList(2, listOf("live:1", "chat:1")).toBytes()
        val o = LiveDanmaku.tarsRead(outer)
        assertEquals(1L, o[0])
        assertEquals(listOf("live:1", "chat:1"), o[2])
        val i = LiveDanmaku.tarsRead(o[1] as ByteArray)
        assertEquals(35184380055108L, i[0]); assertEquals(1L, i[1]); assertEquals("弹幕", i[3]); assertEquals(1199515615774L, i[4]); assertEquals(0L, i[5])
    }
}
