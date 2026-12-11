package com.ggaag.filmbox.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** B 站 view 412 兜底：wbi 和手机端签名（期望值用独立的 Python 实现算出，并用真实接口验证过） */
class BiliViewTest {
    @Test fun wbi() {
        val key = BiliView.mixinKey("https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png",
            "https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png")
        assertEquals("ea1db124af3c7062474693fa704f4ff8", key)
        assertEquals("bvid=BV1uv411q7Mv&wts=1702204169&w_rid=a469014fafd7c2bab30eef8040b87389",
            BiliView.wbiSign(mapOf("wts" to "1702204169", "bvid" to "BV1uv411q7Mv"), key))
    }

    @Test fun app() {
        assertEquals("aid=2&appkey=1d8b6e7d45233436&ts=1702204169&sign=cbe7610e2e8ef43ca8a9f17e6dd2c85f",
            BiliView.appSign(mapOf("ts" to "1702204169", "aid" to "2")))
    }
}
