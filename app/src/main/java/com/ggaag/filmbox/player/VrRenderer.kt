package com.ggaag.filmbox.player

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.tan

enum class Projection(val label: String) {
    FLAT("平面"), SPHERE360("360°全景"), SPHERE180("180°半球"), FISHEYE("鱼眼"), EAC("EAC立方体"), CINEMA("巨幕影院")
}
enum class StereoLayout(val label: String) { MONO("单画面"), SBS("左右3D"), TB("上下3D") }

data class VrConfig(
    val projection: Projection = Projection.FLAT,
    val stereo: StereoLayout = StereoLayout.MONO,
    val glasses: Boolean = false,  // 分屏（VR 眼镜）
    val gyro: Boolean = true,
    val swapEyes: Boolean = false, // 左右眼互换（RL / BT 片源）
    val fisheyeFov: Int = 180,     // 鱼眼镜头视场角：180 / 190 / 200 / 220
) {
    val isVr get() = projection != Projection.FLAT || stereo != StereoLayout.MONO || glasses
    /** 需要头部追踪（陀螺仪）的模式：球面类、巨幕，或眼镜模式下的平面（自动转巨幕） */
    val immersive get() = projection != Projection.FLAT || glasses
    fun encode() = "${projection.name},${stereo.name},${if (glasses) 1 else 0},${if (gyro) 1 else 0},${if (swapEyes) 1 else 0},$fisheyeFov"

    companion object {
        fun decode(s: String?): VrConfig? = runCatching {
            val p = s!!.split(',')
            VrConfig(Projection.valueOf(p[0]), StereoLayout.valueOf(p[1]), p[2] == "1", p[3] == "1",
                p.getOrNull(4) == "1", p.getOrNull(5)?.toIntOrNull() ?: 180)
        }.getOrNull()

        private fun has(n: String, re: String) = Regex(re).containsMatchIn(n)
        private const val SEP = "(^|[^a-z0-9])"
        private const val END = "([^a-z0-9]|$)"

        /**
         * 按文件名猜 VR 格式。兼容 DeoVR / SkyBox / Pigasus 常用命名：
         * _360 _180 _360x180 _180x180 _LR _RL _SBS _3DH _TB _BT _OU _3DV _FISHEYE _FISHEYE190 _MKX200 _RF52 _VRCA220 _EAC
         */
        fun guess(name: String): VrConfig {
            val n = name.lowercase()
            var fov = 180
            val proj = when {
                has(n, "${SEP}(eac|eac360|yt360)$END") -> Projection.EAC
                has(n, "fisheye|${SEP}f(180|190|200|220)$END|mkx2[0-9]{2}|rf52|vrca220") -> {
                    fov = when {
                        has(n, "220|vrca") -> 220
                        has(n, "mkx200|200") -> 200
                        has(n, "190|rf52") -> 190
                        else -> 180
                    }
                    Projection.FISHEYE
                }
                has(n, "${SEP}(180|180x180|180°|vr180|180度)$END|半球|180度") -> Projection.SPHERE180
                has(n, "${SEP}(360|360x180|360°|vr360|mono360|equirect|360度)$END|全景|360度") -> Projection.SPHERE360
                else -> Projection.FLAT
            }
            var swap = false
            val st = when {
                has(n, "${SEP}(rl|bt)$END") -> { swap = true; if (has(n, "${SEP}bt$END")) StereoLayout.TB else StereoLayout.SBS }
                has(n, "${SEP}(lr|sbs|3dh|hsbs|half-sbs|fsbs|full-sbs|3d-sbs)$END|左右") -> StereoLayout.SBS
                has(n, "${SEP}(tb|ou|3dv|htab|hou|over-under|top-bottom|3d-tb)$END|上下") -> StereoLayout.TB
                proj == Projection.SPHERE180 || proj == Projection.FISHEYE -> StereoLayout.SBS  // VR180 / 鱼眼基本都是左右
                else -> StereoLayout.MONO
            }
            return VrConfig(proj, st, false, true, swap, fov)
        }

        /** 名字里有 VR 线索但说不清是哪种（「VR」「全景」「3D」之类） */
        fun hasVrHint(name: String) = Regex("${SEP}(vr|3d|360|180)$END|全景|沉浸", RegexOption.IGNORE_CASE).containsMatchIn(name.lowercase())

        /**
         * 按分辨率猜（5.2.0）：VR 片源几乎都是 2:1（360° 单画面 / 180° 左右 3D）或 1:1（360° 上下 3D / 180° 左右 3D 每眼 1:1）。
         * 返回按可能性排好的候选；不像 VR 返回空。宽至少 2560 才算（普通视频不会这么宽又这么方）。
         */
        fun bySize(w: Int, h: Int, name: String = ""): List<VrConfig> {
            if (w < 2560 || h <= 0) return emptyList()
            val r = w.toFloat() / h
            val n = name.lowercase()
            val three = Regex("${SEP}(3d|sbs|lr)$END|左右").containsMatchIn(n)
            val s360 = VrConfig(Projection.SPHERE360, StereoLayout.MONO)
            val s360tb = VrConfig(Projection.SPHERE360, StereoLayout.TB)
            val s180 = VrConfig(Projection.SPHERE180, StereoLayout.SBS)
            return when {
                kotlin.math.abs(r - 2f) < 0.03f -> if (three) listOf(s180, s360) else listOf(s360, s180)
                kotlin.math.abs(r - 1f) < 0.03f -> if (three) listOf(s180, s360tb) else listOf(s360tb, s180)
                else -> emptyList()
            }
        }
        fun shortLabel(c: VrConfig) = when {
            c.projection == Projection.SPHERE360 && c.stereo == StereoLayout.TB -> "360° 上下3D"
            c.projection == Projection.SPHERE360 && c.stereo == StereoLayout.SBS -> "360° 左右3D"
            c.projection == Projection.SPHERE360 -> "360° 全景"
            c.projection == Projection.SPHERE180 -> "180° 3D"
            else -> c.projection.label + if (c.stereo != StereoLayout.MONO) " " + c.stereo.label else ""
        }
    }
}

/**
 * 全景 / 3D 渲染：视频解码到 SurfaceTexture(OES 纹理)，画一个铺满的矩形，
 * 在片元着色器里按像素算视线方向 → 按投影方式反查纹理坐标。
 * 这样所有投影（等距柱状 360/180、鱼眼、EAC、巨幕）共用一套，并能叠加 VR 眼镜的镜片畸变校正。
 */
class VrRenderer(private val view: GLSurfaceView, private val onSurface: (Surface) -> Unit) : GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {
    @Volatile var config = VrConfig()
    @Volatile var yaw = 0f
    @Volatile var pitch = 0f
    @Volatile var fov = 80f         // 单屏垂直视场角（双指缩放）
    @Volatile var eyeFov = 95f      // 眼镜模式每只眼的视场角
    @Volatile var distortion = true // 眼镜模式镜片畸变校正
    @Volatile var ipd = 0f          // 瞳距微调：-0.3 ~ 0.3（正值两眼画面中心往外移）
    @Volatile var screenSize = 70f  // 巨幕横向张角（度）
    @Volatile var videoW = 16
    @Volatile var videoH = 9
    val sensorMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    @Volatile var useSensor = false

    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var texId = 0
    private var program = 0
    private val stMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private var frameAvailable = false
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).also { it.position(0) }
    private var vpW = 1
    private var vpH = 1

    private val viewM = FloatArray(16); private val tmp = FloatArray(16); private val rot3 = FloatArray(9)
    private var uMap = HashMap<String, Int>()

    private val vs = """
        attribute vec2 aPos; varying vec2 vPos;
        void main(){ vPos = aPos; gl_Position = vec4(aPos, 0.0, 1.0); }
    """.trimIndent()

    private val fs = """
        #extension GL_OES_EGL_image_external : require
        #ifdef GL_FRAGMENT_PRECISION_HIGH
        precision highp float;
        #else
        precision mediump float;
        #endif
        varying vec2 vPos;
        uniform samplerExternalOES sTex;
        uniform mat4 uST;
        uniform vec4 uRegion;   // 本眼在整幅画面里的范围 (scaleU, scaleV, offU, offV)
        uniform mat3 uRot;      // 视线：相机 → 世界
        uniform vec2 uTan;      // 视锥半角正切 (x, y)
        uniform int uProj;      // 0 平面铺满 1 等距柱状 2 鱼眼 3 EAC 4 巨幕
        uniform float uSpan;    // 等距柱状经度跨度 / 鱼眼视场角（弧度）
        uniform vec2 uK;        // 镜片畸变系数 k1 k2
        uniform vec2 uCenter;   // 镜片中心
        uniform vec2 uFlat;     // 平面：屏幕→画面缩放；巨幕：屏幕半宽/半高
        const float PI = 3.14159265;

        vec4 tex(vec2 uv) {
            if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) return vec4(0.0, 0.0, 0.0, 1.0);
            vec2 t = uv * uRegion.xy + uRegion.zw;
            return texture2D(sTex, (uST * vec4(t, 0.0, 1.0)).xy);
        }

        // YouTube 等距角立方体：上排 左 前 右，下排 下 后 上（下排三个面各自旋转）
        vec2 eac(vec3 d) {
            vec3 a = abs(d); vec2 f; vec2 cell;
            if (a.x >= a.y && a.x >= a.z) {
                if (d.x > 0.0) { f = vec2(d.z, -d.y) / d.x; cell = vec2(2.0, 0.0); }
                else { f = vec2(-d.z, -d.y) / -d.x; cell = vec2(0.0, 0.0); }
            } else if (a.y >= a.z) {
                if (d.y > 0.0) { f = vec2(d.x, -d.z) / d.y; f = vec2(f.y, -f.x); cell = vec2(2.0, 1.0); }
                else { f = vec2(d.x, d.z) / -d.y; f = vec2(f.y, -f.x); cell = vec2(0.0, 1.0); }
            } else {
                if (d.z < 0.0) { f = vec2(d.x, -d.y) / -d.z; cell = vec2(1.0, 0.0); }
                else { f = vec2(-d.x, -d.y) / d.z; f = vec2(-f.y, f.x); cell = vec2(1.0, 1.0); }
            }
            vec2 t = atan(f) * (2.0 / PI) + 0.5;
            vec2 p = (cell + clamp(t, 0.002, 0.998)) / vec2(3.0, 2.0);
            return vec2(p.x, 1.0 - p.y);
        }

        void main() {
            vec2 p = vPos - uCenter;
            float r2 = dot(p, p);
            p = p * (1.0 + uK.x * r2 + uK.y * r2 * r2);
            if (uProj == 0) { gl_FragColor = tex(p * uFlat * 0.5 + 0.5); return; }
            vec3 d = normalize(uRot * vec3(p.x * uTan.x, p.y * uTan.y, -1.0));
            vec2 uv;
            if (uProj == 1) {
                float lon = atan(d.x, -d.z);
                float lat = asin(clamp(d.y, -1.0, 1.0));
                uv = vec2(lon / uSpan + 0.5, lat / PI + 0.5);
            } else if (uProj == 2) {
                float theta = acos(clamp(-d.z, -1.0, 1.0));
                float len = length(d.xy);
                vec2 dir = len > 1e-5 ? d.xy / len : vec2(0.0);
                uv = 0.5 + 0.5 * (theta / (uSpan * 0.5)) * dir;
            } else if (uProj == 3) {
                uv = eac(d);
            } else {
                if (d.z > -0.01) { gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0); return; }
                vec2 q = d.xy / -d.z;
                uv = q / uFlat * 0.5 + 0.5;
            }
            gl_FragColor = tex(uv);
        }
    """.trimIndent()

    fun release() { surface?.release(); surfaceTexture?.release(); surface = null; surfaceTexture = null }

    override fun onSurfaceCreated(gl: GL10?, cfg: EGLConfig?) {
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0); texId = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        program = link(vs, fs)
        uMap.clear()
        release()
        val st = SurfaceTexture(texId); st.setOnFrameAvailableListener(this)
        surfaceTexture = st
        val s = Surface(st); surface = s
        view.post { onSurface(s) }
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) { vpW = w; vpH = h }

    override fun onFrameAvailable(st: SurfaceTexture?) { synchronized(this) { frameAvailable = true }; view.requestRender() }

    private fun u(name: String) = uMap.getOrPut(name) { GLES20.glGetUniformLocation(program, name) }

    override fun onDrawFrame(gl: GL10?) {
        synchronized(this) { if (frameAvailable) { surfaceTexture?.updateTexImage(); surfaceTexture?.getTransformMatrix(stMatrix); frameAvailable = false } }
        GLES20.glViewport(0, 0, vpW, vpH)
        GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val c = config
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(u("sTex"), 0)
        GLES20.glUniformMatrix4fv(u("uST"), 1, false, stMatrix, 0)
        val aPos = GLES20.glGetAttribLocation(program, "aPos")
        quad.position(0); GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad); GLES20.glEnableVertexAttribArray(aPos)
        computeRotation(c)
        GLES20.glUniformMatrix3fv(u("uRot"), 1, false, rot3, 0)

        val eyes = if (c.glasses) 2 else 1
        for (eye in 0 until eyes) {
            val w = vpW / eyes
            GLES20.glViewport(eye * w, 0, w, vpH)
            val texEye = if (c.swapEyes) 1 - eye else eye
            val region = eyeRegion(c.stereo, texEye)
            val aspect = w.toFloat() / vpH.coerceAtLeast(1)
            // 单眼画面宽高比；半宽 SBS（如 1920×1080 每眼 960×1080）自动拉回 16:9
            var eyeAspect = (videoW * region[0]) / (videoH * region[1]).coerceAtLeast(1f)
            if (c.stereo == StereoLayout.SBS && eyeAspect < 1.0f) eyeAspect *= 2f
            if (c.stereo == StereoLayout.TB && eyeAspect > 2.5f) eyeAspect /= 2f
            var proj = when (c.projection) {
                Projection.FLAT -> if (c.glasses) 4 else 0
                Projection.SPHERE360, Projection.SPHERE180 -> 1
                Projection.FISHEYE -> 2
                Projection.EAC -> 3
                Projection.CINEMA -> 4
            }
            GLES20.glUniform4fv(u("uRegion"), 1, region, 0)
            GLES20.glUniform1i(u("uProj"), proj)
            GLES20.glUniform1f(u("uSpan"), when (c.projection) {
                Projection.SPHERE180 -> Math.PI.toFloat()
                Projection.FISHEYE -> Math.toRadians(c.fisheyeFov.toDouble()).toFloat()
                else -> (2 * Math.PI).toFloat()
            })
            val vf = if (c.glasses) eyeFov else fov
            val ty = tan(Math.toRadians(vf / 2.0)).toFloat()
            GLES20.glUniform2f(u("uTan"), ty * aspect, ty)
            if (c.glasses && distortion) GLES20.glUniform2f(u("uK"), 0.20f, 0.12f) else GLES20.glUniform2f(u("uK"), 0f, 0f)
            val cx = if (c.glasses) (if (eye == 0) ipd else -ipd) else 0f
            GLES20.glUniform2f(u("uCenter"), cx, 0f)
            if (proj == 0) {
                // 平面铺满：屏幕坐标 → 画面坐标的缩放
                if (eyeAspect > aspect) GLES20.glUniform2f(u("uFlat"), 1f, eyeAspect / aspect)
                else GLES20.glUniform2f(u("uFlat"), aspect / eyeAspect, 1f)
            } else if (proj == 4) {
                val hw = tan(Math.toRadians(screenSize / 2.0)).toFloat()
                GLES20.glUniform2f(u("uFlat"), hw, hw / eyeAspect)
            } else GLES20.glUniform2f(u("uFlat"), 1f, 1f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
    }

    /** 视图矩阵 = 陀螺仪 × 俯仰 × 偏航；着色器要的是它的逆（转置）：相机方向 → 世界方向 */
    private fun computeRotation(c: VrConfig) {
        Matrix.setIdentityM(viewM, 0)
        Matrix.rotateM(viewM, 0, pitch, 1f, 0f, 0f)
        Matrix.rotateM(viewM, 0, yaw, 0f, 1f, 0f)
        if (useSensor && c.gyro) { Matrix.multiplyMM(tmp, 0, sensorMatrix, 0, viewM, 0); System.arraycopy(tmp, 0, viewM, 0, 16) }
        for (col in 0..2) for (row in 0..2) rot3[col * 3 + row] = viewM[row * 4 + col]
    }

    /** (scaleU, scaleV, offU, offV)；纹理坐标 v=1 是画面顶部 */
    private fun eyeRegion(st: StereoLayout, eye: Int): FloatArray = when (st) {
        StereoLayout.MONO -> floatArrayOf(1f, 1f, 0f, 0f)
        StereoLayout.SBS -> floatArrayOf(0.5f, 1f, if (eye == 0) 0f else 0.5f, 0f)
        StereoLayout.TB -> floatArrayOf(1f, 0.5f, 0f, if (eye == 0) 0.5f else 0f)
    }

    private fun link(v: String, f: String): Int {
        fun sh(type: Int, src: String) = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, src); GLES20.glCompileShader(it)
            val ok = IntArray(1); GLES20.glGetShaderiv(it, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) android.util.Log.e("VrRenderer", GLES20.glGetShaderInfoLog(it))
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, sh(GLES20.GL_VERTEX_SHADER, v)); GLES20.glAttachShader(p, sh(GLES20.GL_FRAGMENT_SHADER, f))
        GLES20.glLinkProgram(p); return p
    }
}
