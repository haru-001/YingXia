package com.ggaag.filmbox.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 5.0.0 多设备同步的合并规则 */
class SyncTest {
    private fun h(id: String, t: Long, ep: Int = 0) = HistoryItem("s", id, "片$id", "", 0, ep, "第${ep}集", 1000, 2000, t)
    private fun f(id: String, t: Long) = FavItem("s", id, "片$id", "", "", t)
    private fun snap(h: List<HistoryItem> = emptyList(), f: List<FavItem> = emptyList(), tomb: Map<String, Long> = emptyMap(), pos: Map<String, Long> = emptyMap()) =
        Sync.Snapshot(h, f, tomb, pos, emptyMap())

    @Test fun newestHistoryWins() {
        val m = Sync.merge(snap(h = listOf(h("1", 100, 3))), snap(h = listOf(h("1", 200, 5), h("2", 50))))
        assertEquals(2, m.history.size)
        assertEquals(5, m.history.first { it.vodId == "1" }.ep)
    }

    @Test fun tombstoneRemovesOlder() {
        // 本机删了记录 1（墓碑 150），远端还有 time=100 的 → 不合并回来；远端 time=200（删了之后又看）→ 保留
        assertTrue(Sync.merge(snap(tomb = mapOf("h|s|1" to 150)), snap(h = listOf(h("1", 100)))).history.isEmpty())
        assertEquals(1, Sync.merge(snap(tomb = mapOf("h|s|1" to 150)), snap(h = listOf(h("1", 200)))).history.size)
        assertTrue(Sync.merge(snap(f = listOf(f("9", 10))), snap(tomb = mapOf("f|s|9" to 20))).favs.isEmpty())
    }

    @Test fun positionsLocalFirst() {
        val m = Sync.merge(snap(pos = mapOf("a" to 1L)), snap(pos = mapOf("a" to 9L, "b" to 5L)))
        assertEquals(1L, m.positions["a"]); assertEquals(5L, m.positions["b"])
    }
}
