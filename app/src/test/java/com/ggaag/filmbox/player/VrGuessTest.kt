package com.ggaag.filmbox.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VrGuessTest {
    @Test fun chineseNames() {
        assertEquals(Projection.SPHERE360, VrConfig.guess("海边 全景 8K").projection)
        assertEquals(Projection.SPHERE180, VrConfig.guess("演唱会 VR180 左右").projection)
        assertEquals(Projection.SPHERE180, VrConfig.guess("180度 半球").projection)
        assertEquals(Projection.FLAT, VrConfig.guess("流浪地球2 第01集").projection)
    }
    @Test fun bySize() {
        assertEquals(Projection.SPHERE360, VrConfig.bySize(3840, 1920)[0].projection)
        assertEquals(StereoLayout.TB, VrConfig.bySize(3840, 3840)[0].stereo)
        assertEquals(Projection.SPHERE180, VrConfig.bySize(5760, 2880, "xx 3D LR")[0].projection)
        assertTrue(VrConfig.bySize(1920, 1080).isEmpty())
        assertTrue(VrConfig.bySize(3840, 2160).isEmpty())
        assertTrue(VrConfig.hasVrHint("某某 VR 视频"))
        assertTrue(!VrConfig.hasVrHint("流浪地球2"))
    }
}
