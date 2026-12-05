package com.ggaag.filmbox.data

import org.junit.Assert.*
import org.junit.Test

class LinkParseTest {
    @Test fun detect() {
        val bili = LinkParse.detect("【超好看的宅舞-哔哩哔哩】 https://b23.tv/AbCdEf1")
        assertTrue(bili is LinkParse.Link.BiliShort)
        val bv = LinkParse.detect("https://www.bilibili.com/video/BV1xx411c7mD/?p=3&spm=1") as LinkParse.Link.Bili
        assertEquals("BV1xx411c7mD", bv.bvid); assertEquals(3, bv.page)
        assertTrue(LinkParse.detect("看看这个 BV1xx411c7mD 不错") is LinkParse.Link.Bili)
        val dy = LinkParse.detect("7.43 复制打开抖音，看看【某某的作品】好美 # 穿搭 https://v.douyin.com/iRNBho6u/ x@G.vs 01/19 Mkp:/") as LinkParse.Link.Douyin
        assertEquals("https://v.douyin.com/iRNBho6u/", dy.url); assertNull(dy.id)
        assertEquals("7525082444551310602", (LinkParse.detect("https://www.douyin.com/user/MS4w?modal_id=7525082444551310602") as LinkParse.Link.Douyin).id)
        assertEquals("7525082444551310602", (LinkParse.detect("https://www.douyin.com/note/7525082444551310602") as LinkParse.Link.Douyin).id)
        assertNull(LinkParse.detect("今天天气不错 https://www.baidu.com/s?wd=1"))
        assertNull(LinkParse.detect(""))
    }

    @Test fun parseShareVideoAndGallery() {
        val video = """{"aweme_id":"111","desc":"好看","author":{"nickname":"小A"},"video":{"width":1080,"height":1920,
            "play_addr":{"uri":"v0200fg","url_list":["https://aweme.snssdk.com/aweme/v1/playwm/?video_id=v0200fg&ratio=720p&line=0"]},
            "cover":{"url_list":["https://p3.douyinpic.com/c.jpg"]}},"music":{"play_url":{"url_list":["https://sf.douyinvod.com/m.mp3"]}}}"""
        val html = "<html><script>window._ROUTER_DATA = {\"loaderData\":{\"video_layout\":null,\"video_(id)/page\":{\"videoInfoRes\":{\"item_list\":[$video]}}}}</script></html>"
        val p = LinkParse.parseShare(html)!!
        assertEquals("https://aweme.snssdk.com/aweme/v1/play/?video_id=v0200fg&ratio=720p&line=0", p.video)
        assertFalse(p.isGallery); assertEquals("小A", p.author); assertEquals(1920, p.h)

        val gal = """{"aweme_id":"222","desc":"九宫格","author":{"nickname":"小B"},"video":{"play_addr":{"uri":"https://sf.douyinvod.com/m.mp3","url_list":[]}},
            "images":[{"url_list":["https://p3.douyinpic.com/1.webp"]},{"url_list":["https://p3.douyinpic.com/2.webp"],"video":{"play_addr":{"url_list":["https://v.douyinvod.com/playwm/l.mp4"]}}}]}"""
        val g = LinkParse.parseShare("<script>window._ROUTER_DATA = {\"loaderData\":{\"note_(id)/page\":{\"videoInfoRes\":{\"item_list\":[$gal]}}}};</script>")!!
        assertTrue(g.isGallery); assertEquals(2, g.images.size); assertEquals("", g.video)
        assertEquals("https://v.douyinvod.com/play/l.mp4", g.images[1].live)

        assertNull(LinkParse.parseShare("<script>window._ROUTER_DATA = {\"loaderData\":{\"video_(id)/page\":{\"itemId\":\"1\"}}}</script>"))
        assertNull(LinkParse.parseShare("<html>nothing</html>"))
    }

    @Test fun promo() {
        assertTrue(Shorts.isPromo("这条裙子同款链接在评论区"))
        assertTrue(Shorts.isPromo("小黄车 领券立减"))
        assertFalse(Shorts.isPromo("周末去海边拍照"))
    }
}
