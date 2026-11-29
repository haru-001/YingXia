package com.ggaag.filmbox.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TvBoxTest {
    @Test fun parseConfig() {
        val cfg = """
        // 这是注释
        {
          "spider": "./jar/a.jar;md5;xxx",
          "sites": [
            {"key":"ff","name":"🎬非凡[直连]","type":1,"api":"http://ffzy.tv/api.php/provide/vod/","searchable":1},
            {"key":"lz","name":"量子(XML)","type":0,"api":"https://cj.lziapi.com/api.php/provide/vod/at/xml/","playUrl":"https://jx.example.com/?url="},
            {"key":"csp_A","name":"爬虫","type":3,"api":"csp_Abc"},
            {"key":"r","name":"远程","type":4,"api":"https://r.example.com/api","header":{"Referer":"https://r.example.com/"}}
          ],
          /* 解析 */
          "parses": [
            {"name":"Json并发","type":2,"url":"Parallel"},
            {"name":"jsonA","type":1,"url":"https://a.example.com/?url=","ext":{"flag":["qq","qiyi"]}},
            {"name":"web","type":0,"url":"https://w.example.com/?url="}
          ],
          "flags": ["qq","qiyi","youku"],
          "rules": [{"name":"非凡","hosts":["vip.ffzy"],"regex":["25.1"]},{"name":"proxy","hosts":["raw.githubusercontent.com"],"regex":["http://x"]}]
        }
        """
        val c = TvBox.parse(cfg)
        assertEquals(3, c.sites.size)
        assertEquals(1, c.skipped)
        assertEquals("非凡", c.sites[0].name)
        assertEquals("https://jx.example.com/?url=", c.sites[1].parser)
        assertEquals("https://r.example.com/", c.sites[2].headers["Referer"])
        assertEquals(2, c.parses.size)
        assertEquals(listOf("qq", "qiyi"), c.parses[0].flags)
        assertEquals(3, c.flags.size)
        assertEquals(1, c.rules.size)
        assertTrue(TvBox.looksLike(cfg))
    }

    @Test fun multiRepo() {
        val c = TvBox.parse("""{"urls":[{"name":"A","url":"https://a.com/a.json"},{"name":"B","url":"https://b.com/b.json"}]}""")
        assertEquals(2, c.repos.size)
    }
}
