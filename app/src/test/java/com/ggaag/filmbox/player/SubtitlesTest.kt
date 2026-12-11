package com.ggaag.filmbox.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 5.0.0 外挂字幕解析 */
class SubtitlesTest {
    @Test fun srt() {
        val c = Subtitles.parse("1\r\n00:00:01,000 --> 00:00:02,500\r\n<i>你好</i>\r\n\r\n2\r\n00:00:03,000 --> 00:00:04,000\r\n第二行\r\nHello\r\n")
        assertEquals(2, c.size); assertEquals("你好", c[0].text); assertEquals(2500L, c[0].end)
        assertEquals("你好", Subtitles.at(c, 1500)); assertNull(Subtitles.at(c, 2700)); assertEquals("第二行\nHello", Subtitles.at(c, 3500))
    }
    @Test fun vtt() {
        val c = Subtitles.parse("WEBVTT\n\n00:01.000 --> 00:02.000 align:start\nhi\n")
        assertEquals(1, c.size); assertEquals(1000L, c[0].start)
    }
    @Test fun ass() {
        val c = Subtitles.parse("[Script Info]\nTitle: x\n\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
            "Dialogue: 0,0:00:01.00,0:00:03.50,Default,,0,0,0,,{\\fad(200,200)}中文,带逗号\\N第二行\n" +
            "Dialogue: 0,0:00:01.00,0:00:03.50,Eng,,0,0,0,,English\n")
        assertEquals(1, c.size); assertEquals("中文,带逗号\n第二行\nEnglish", c[0].text); assertEquals(3500L, c[0].end)
    }
    @Test fun gbk() {
        val b = "1\n00:00:01,000 --> 00:00:02,000\n简体中文\n".toByteArray(charset("GB18030"))
        assertEquals("简体中文", Subtitles.parse(Subtitles.decode(b))[0].text)
    }
    @Test fun query() { assertEquals("繁花 E03", Subtitles.query("繁花", "第03集")) }

    // 5.8.0 投屏字幕导出（带偏移）
    @Test fun exportSrtVtt() {
        val c = listOf(Subtitles.Cue(1_000, 2_500, "你好"), Subtitles.Cue(3_723_004, 3_725_000, "再见"))
        val srt = Subtitles.toSrt(c, 500)
        assertTrue(srt.startsWith("1\n00:00:01,500 --> 00:00:03,000\n你好"))
        assertTrue(srt.contains("2\n01:02:03,504 --> 01:02:05,500\n再见"))
        val vtt = Subtitles.toVtt(c, -1_500)
        assertTrue(vtt.startsWith("WEBVTT\n\n00:00:00,000".replace(',', '.')))
        assertEquals(c.size, Subtitles.parse(Subtitles.toSrt(c)).size)
    }
}
