package com.serdarkavri.upchord.ui.player

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.TextureView
import com.serdarkavri.upchord.data.TrackLog
import com.serdarkavri.upchord.playback.audio.RustDsp
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hybrid Rust ARM64 NEON + OpenGL ES real-time 60 fps Motion Interpolation (MEMC)
 * renderer for [MusicVideoEngine].
 *
 * Sits transparently between `ExoPlayer` (decoding hardware frames into an internal
 * `SurfaceTexture` with zero CPU copy of the full-resolution frame) and the UI's
 * [TextureView]:
 *
 * 1. Ingests each decoded video frame into a ping-pong full-res FBO pair (`prev` / `curr`).
 * 2. Downscales the current frame to a 160x90 luma FBO (~14 KB) and calls
 *    [RustDsp.estimateMotionFlow] to compute an 8x8 block motion field (`20x11` RGBA8)
 *    with ARM64 NEON SAD + scene-cut detection + 3x3 median smoothing.
 * 3. On every 60 Hz [Choreographer] VSync tick, synthesizes the intermediate frame at
 *    `t in [0, 1]` on the GPU via bidirectional motion-compensated warping with an
 *    occlusion guard, rendering directly to the attached [TextureView].
 *
 * Automatically bypasses interpolation (zero-warp pass-through) when:
 * - The source stream is already >= 48 fps
 * - Playback is paused or a hard scene cut is detected
 * - Native Rust library is unavailable
 * - The device exceeds the per-frame budget for consecutive frames (thermal/GPU guard)
 */
internal class MotionSmoothRenderer(
    private val onFrameDrawn: ((TextureView) -> Boolean)? = null,
    private val onOutputSurfaceError: (() -> Unit)? = null,
) {

    private companion object {
        private const val TAG = "MotionSmooth"
        private const val LUMA_W = 240
        private const val LUMA_H = 136
        private const val BLOCK_SIZE = 8
        private const val GRID_W = LUMA_W / BLOCK_SIZE // 30
        private const val GRID_H = LUMA_H / BLOCK_SIZE // 17
        private const val SEARCH_RADIUS = 12f
        private const val MAX_FBO_DIM = 2560
        private const val DEFAULT_SOURCE_INTERVAL_NS = 33_333_333L // 30 fps
        private const val MIN_SOURCE_INTERVAL_NS = 8_000_000L
        private const val MAX_SOURCE_INTERVAL_NS = 60_000_000L
        private const val HIGH_FPS_INTERVAL_NS = 21_000_000L // ~47.6 fps threshold for native 50/60fps detection
        private const val HIGH_FPS_STREAK_LIMIT = 12
        private const val TARGET_VSYNC_INTERVAL_NS = 13_500_000L // skips 120Hz odd ticks (8.33ms), locks even ticks (16.67ms) to 60.0 Hz
        private const val SLOW_FRAME_BUDGET_MS = 16L
        private const val SLOW_FRAME_STREAK_LIMIT = 10

        private val FULL_QUAD = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f,
        )

        private const val VERT_OES = """
            attribute vec2 aPos;
            attribute vec2 aUv;
            uniform mat4 uTexMatrix;
            varying vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = (uTexMatrix * vec4(aUv, 0.0, 1.0)).xy;
            }
        """

        private const val FRAG_OES = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vUv;
            uniform samplerExternalOES uTex;
            void main() {
                gl_FragColor = texture2D(uTex, vUv);
            }
        """

        private const val VERT_2D = """
            attribute vec2 aPos;
            attribute vec2 aUv;
            varying vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = aUv;
            }
        """

        private const val FRAG_LUMA = """
            precision mediump float;
            varying vec2 vUv;
            uniform sampler2D uTex;
            void main() {
                vec3 rgb = texture2D(uTex, vUv).rgb;
                float y = dot(rgb, vec3(0.299, 0.587, 0.114));
                gl_FragColor = vec4(y, y, y, 1.0);
            }
        """

        private const val FRAG_INTERP = """
            precision mediump float;
            varying vec2 vUv;
            uniform sampler2D uPrevTex;
            uniform sampler2D uCurrTex;
            uniform sampler2D uFlowTex;
            uniform float uAlpha;
            uniform vec2 uMaxShift;
            uniform float uBypass;

            void main() {
                if (uBypass > 0.5 || uAlpha >= 0.98) {
                    gl_FragColor = texture2D(uCurrTex, vUv);
                    return;
                }
                if (uAlpha <= 0.02) {
                    gl_FragColor = texture2D(uPrevTex, vUv);
                    return;
                }
                vec4 flow = texture2D(uFlowTex, vUv);
                if (flow.a < 0.5) {
                    gl_FragColor = (uAlpha < 0.5)
                        ? texture2D(uPrevTex, vUv)
                        : texture2D(uCurrTex, vUv);
                    return;
                }
                vec2 mv = (flow.rg - vec2(128.0 / 255.0)) * (255.0 / 127.0) * uMaxShift;
                float conf = flow.b;
                vec2 uvPrev = clamp(vUv - mv * uAlpha, vec2(0.001), vec2(0.999));
                vec2 uvCurr = clamp(vUv + mv * (1.0 - uAlpha), vec2(0.001), vec2(0.999));
                vec3 cPrev = texture2D(uPrevTex, uvPrev).rgb;
                vec3 cCurr = texture2D(uCurrTex, uvCurr).rgb;
                float diff = dot(abs(cPrev - cCurr), vec3(0.3333));
                float occGuard = smoothstep(0.32, 0.65, diff);
                float warpedMix = mix(uAlpha, step(0.5, uAlpha), occGuard * (1.0 - conf * 0.6));
                vec3 warped = mix(cPrev, cCurr, warpedMix);
                vec3 linearBlend = mix(texture2D(uPrevTex, vUv).rgb, texture2D(uCurrTex, vUv).rgb, uAlpha);
                vec3 outRgb = mix(linearBlend, warped, smoothstep(0.08, 0.35, conf));
                gl_FragColor = vec4(outRgb, 1.0);
            }
        """
    }

    private val released = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val glThread = HandlerThread("UpChord-MEMC-GL", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val glHandler = Handler(glThread.looper)

    @Volatile
    var inputSurface: Surface? = null
        private set

    /** Latest human-readable MEMC telemetry snapshot for UpChord's log header. */
    @Volatile
    var statusSummary: String = "init"
        private set

    // Main-thread tracked output TextureView
    @Volatile
    private var attachedView: TextureView? = null
    @Volatile
    private var notifiedView: TextureView? = null
    private var attachedListener: TextureView.SurfaceTextureListener? = null

    // GL-thread-only state
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglConfig: EGLConfig? = null
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var outputSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var outputWidth = 0
    private var outputHeight = 0

    private var inputSurfaceTexture: SurfaceTexture? = null
    private var oesTexId = 0
    private val texMatrix = FloatArray(16)

    private var progOes = 0
    private var progLuma = 0
    private var progInterp = 0
    private var quadBuffer: FloatBuffer? = null
    private var locOesPos = -1
    private var locOesUv = -1
    private var locOesTex = -1
    private var locOesMat = -1
    private var locLumaPos = -1
    private var locLumaUv = -1
    private var locLumaTex = -1
    private var locInterpPos = -1
    private var locInterpUv = -1
    private var locInterpPrev = -1
    private var locInterpCurr = -1
    private var locInterpFlow = -1
    private var locInterpAlpha = -1
    private var locInterpMaxShift = -1
    private var locInterpBypass = -1
    private var swapErrorStreak = 0

    // Ping-pong full-resolution frame FBOs
    private var fboWidth = 0
    private var fboHeight = 0
    private val frameFbos = IntArray(2)
    private val frameTexs = IntArray(2)
    private var currSlot = 0
    private var hasPrevFrame = false
    private var hasAnyFrame = false

    // Downscaled 160x90 luma FBO + CPU readback buffers
    private var lumaFbo = 0
    private var lumaTex = 0
    private var flowTex = 0
    private val lumaReadBuf: ByteBuffer = ByteBuffer.allocateDirect(LUMA_W * LUMA_H * 4).order(ByteOrder.nativeOrder())
    private var prevLuma = ByteArray(LUMA_W * LUMA_H)
    private var currLuma = ByteArray(LUMA_W * LUMA_H)
    private val flowRgba = ByteArray(GRID_W * GRID_H * 4)
    private val flowUploadBuf: ByteBuffer = ByteBuffer.allocateDirect(GRID_W * GRID_H * 4).order(ByteOrder.nativeOrder())

    // Timing & bypass state (GL thread)
    private var pendingNewFrame = false
    private var lastFrameArrivalNs = 0L
    private var estimatedIntervalNs = DEFAULT_SOURCE_INTERVAL_NS
    private var lastVsyncDrawNs = 0L
    private var playing = false
    private var highFpsBypass = false
    private var thermalBypass = false
    private var slowFrameStreak = 0
    private var highFpsCadenceStreak = 0
    private var sceneCut = false
    private var reportedSourceFps = 0f
    private var telemetryWindowStartNs = 0L
    private var telemetrySourceFrames = 0
    private var telemetryDrawnFrames = 0
    private var telemetrySceneCuts = 0
    private var telemetryTotalUs = 0L

    private var choreographer: Choreographer? = null
    private var vsyncScheduled = false
    private val vsyncCallback = Choreographer.FrameCallback { frameTimeNanos ->
        vsyncScheduled = false
        onVsyncTick(frameTimeNanos)
    }

    init {
        val latch = CountDownLatch(1)
        glHandler.post {
            try {
                initGl()
            } catch (t: Throwable) {
                Log.w(TAG, "EGL/GLES init failed, falling back to direct surface: ${t.message}")
                releaseGlResources()
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(1_500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** Attaches or detaches the destination [TextureView]. Main thread. */
    fun setOutputTextureView(view: TextureView?) {
        if (released.get()) return
        if (attachedView === view) {
            if (view != null) {
                notifiedView = null
                if (view.isAvailable) {
                    val st = view.surfaceTexture
                    if (st != null) {
                        val w = view.width
                        val h = view.height
                        glHandler.post {
                            if (outputSurface == EGL14.EGL_NO_SURFACE) {
                                attachOutputSurfaceGl(st, w, h)
                            } else if (hasAnyFrame) {
                                drawFrameGl(0L, forcePassThrough = !playing)
                            }
                        }
                    }
                }
            }
            return
        }

        attachedView?.let { prev ->
            if (prev.surfaceTextureListener === attachedListener) {
                prev.surfaceTextureListener = null
            }
        }
        attachedView = view
        notifiedView = null
        attachedListener = null

        if (view == null) {
            glHandler.post { detachOutputSurfaceGl() }
            return
        }

        val listener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                if (attachedView === view) {
                    glHandler.post { attachOutputSurfaceGl(st, width, height) }
                }
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                if (attachedView === view) {
                    glHandler.post {
                        outputWidth = width
                        outputHeight = height
                        drawFrameGl(0L, forcePassThrough = !playing)
                    }
                }
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                val latch = CountDownLatch(1)
                glHandler.post {
                    detachOutputSurfaceGl()
                    latch.countDown()
                }
                try {
                    latch.await(250L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
        attachedListener = listener
        view.surfaceTextureListener = listener
        if (view.isAvailable) {
            val st = view.surfaceTexture
            if (st != null) {
                glHandler.post { attachOutputSurfaceGl(st, view.width, view.height) }
            }
        }
    }

    /** Updates the source video dimensions for the internal ping-pong FBOs. */
    fun setVideoSize(width: Int, height: Int) {
        if (released.get() || width <= 0 || height <= 0) return
        glHandler.post {
            val scale = if (width > MAX_FBO_DIM || height > MAX_FBO_DIM) {
                MAX_FBO_DIM.toFloat() / maxOf(width, height).toFloat()
            } else {
                1f
            }
            val targetW = (width * scale).toInt().coerceAtLeast(16)
            val targetH = (height * scale).toInt().coerceAtLeast(16)
            if (targetW != fboWidth || targetH != fboHeight) {
                allocateFrameFbosGl(targetW, targetH)
            }
        }
    }

    /** Sets the source video frame rate; streams >= 48 fps bypass interpolation automatically. */
    fun setSourceFrameRate(fps: Float) {
        if (released.get() || fps <= 0f) return
        glHandler.post {
            reportedSourceFps = fps
            highFpsBypass = fps >= 48f
            estimatedIntervalNs = (1_000_000_000f / fps).toLong()
                .coerceIn(MIN_SOURCE_INTERVAL_NS, MAX_SOURCE_INTERVAL_NS)
            if (highFpsBypass) {
                statusSummary = "bypass(src=${fps.toInt()}fps)"
            }
        }
    }

    /** Starts or pauses the 60 Hz VSync interpolation loop. */
    fun setPlaying(isPlaying: Boolean) {
        if (released.get()) return
        glHandler.post {
            playing = isPlaying
            if (isPlaying) {
                scheduleVsyncGl()
            } else {
                cancelVsyncGl()
                if (hasAnyFrame) {
                    drawFrameGl(0L, forcePassThrough = true)
                }
            }
        }
    }

    /** Clears previous-frame history (call on seek within the same video). */
    fun resetHistory() {
        if (released.get()) return
        notifiedView = null
        glHandler.post {
            hasPrevFrame = false
            sceneCut = false
            lastFrameArrivalNs = 0L
            slowFrameStreak = 0
            highFpsCadenceStreak = 0
            if (reportedSourceFps <= 0f) highFpsBypass = false
            thermalBypass = false
            telemetryWindowStartNs = 0L
            telemetrySourceFrames = 0
            telemetryDrawnFrames = 0
            telemetrySceneCuts = 0
            telemetryTotalUs = 0L
        }
    }

    /**
     * Full reset on track switch / unload: drops both ping-pong frame slots,
     * stops VSync interpolation, and clears the output surface to black so
     * the previous video's last frame can never bleed into the next video.
     */
    fun resetForTrack() {
        if (released.get()) return
        notifiedView = null
        glHandler.post {
            cancelVsyncGl()
            playing = false
            hasAnyFrame = false
            hasPrevFrame = false
            pendingNewFrame = false
            sceneCut = false
            lastFrameArrivalNs = 0L
            lastVsyncDrawNs = 0L
            reportedSourceFps = 0f
            highFpsBypass = false
            highFpsCadenceStreak = 0
            slowFrameStreak = 0
            thermalBypass = false
            telemetryWindowStartNs = 0L
            telemetrySourceFrames = 0
            telemetryDrawnFrames = 0
            telemetrySceneCuts = 0
            telemetryTotalUs = 0L
            if (outputSurface != EGL14.EGL_NO_SURFACE && outputWidth > 0 && outputHeight > 0) {
                makeCurrentGl(outputSurface)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glViewport(0, 0, outputWidth, outputHeight)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                EGL14.eglSwapBuffers(eglDisplay, outputSurface)
            }
        }
    }

    /** Releases all EGL/GL resources and stops the render thread. */
    fun release() {
        if (!released.compareAndSet(false, true)) return
        attachedView?.let { prev ->
            if (prev.surfaceTextureListener === attachedListener) {
                prev.surfaceTextureListener = null
            }
        }
        attachedView = null
        attachedListener = null

        val latch = CountDownLatch(1)
        glHandler.post {
            cancelVsyncGl()
            releaseGlResources()
            latch.countDown()
        }
        try {
            latch.await(500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        glThread.quitSafely()
    }

    // =========================================================================
    // GL Thread Implementation
    // =========================================================================

    private fun initGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }

        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
            "eglChooseConfig failed"
        }
        val config = configs[0]!!
        eglConfig = config

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

        val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, config, pbufAttribs, 0)
        check(pbufferSurface != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface failed" }
        makeCurrentGl(pbufferSurface)

        quadBuffer = ByteBuffer.allocateDirect(FULL_QUAD.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(FULL_QUAD)
                position(0)
            }

        progOes = buildProgram(VERT_OES, FRAG_OES)
        progLuma = buildProgram(VERT_2D, FRAG_LUMA)
        progInterp = buildProgram(VERT_2D, FRAG_INTERP)
        locOesPos = GLES20.glGetAttribLocation(progOes, "aPos")
        locOesUv = GLES20.glGetAttribLocation(progOes, "aUv")
        locOesTex = GLES20.glGetUniformLocation(progOes, "uTex")
        locOesMat = GLES20.glGetUniformLocation(progOes, "uTexMatrix")
        locLumaPos = GLES20.glGetAttribLocation(progLuma, "aPos")
        locLumaUv = GLES20.glGetAttribLocation(progLuma, "aUv")
        locLumaTex = GLES20.glGetUniformLocation(progLuma, "uTex")
        locInterpPos = GLES20.glGetAttribLocation(progInterp, "aPos")
        locInterpUv = GLES20.glGetAttribLocation(progInterp, "aUv")
        locInterpPrev = GLES20.glGetUniformLocation(progInterp, "uPrevTex")
        locInterpCurr = GLES20.glGetUniformLocation(progInterp, "uCurrTex")
        locInterpFlow = GLES20.glGetUniformLocation(progInterp, "uFlowTex")
        locInterpAlpha = GLES20.glGetUniformLocation(progInterp, "uAlpha")
        locInterpMaxShift = GLES20.glGetUniformLocation(progInterp, "uMaxShift")
        locInterpBypass = GLES20.glGetUniformLocation(progInterp, "uBypass")

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTexId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // Create 160x90 luma FBO and 20x11 motion-flow texture
        initLumaAndFlowResourcesGl()

        // Default 720p FBOs until actual video size arrives
        allocateFrameFbosGl(1280, 720)

        val st = SurfaceTexture(oesTexId)
        st.setOnFrameAvailableListener({
            pendingNewFrame = true
            ingestNewFrameGl()
            if (playing) {
                scheduleVsyncGl()
            } else {
                drawFrameGl(0L, forcePassThrough = true)
            }
        }, glHandler)
        inputSurfaceTexture = st
        inputSurface = Surface(st)

        choreographer = runCatching { Choreographer.getInstance() }.getOrNull()
    }

    private fun initLumaAndFlowResourcesGl() {
        val fbos = IntArray(1)
        val texs = IntArray(2)
        GLES20.glGenFramebuffers(1, fbos, 0)
        GLES20.glGenTextures(2, texs, 0)
        lumaFbo = fbos[0]
        lumaTex = texs[0]
        flowTex = texs[1]

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lumaTex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, LUMA_W, LUMA_H, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, lumaFbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, lumaTex, 0,
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        // Initialize flow texture to zero-motion (128, 128, 0, 0)
        for (i in 0 until GRID_W * GRID_H) {
            val o = i * 4
            flowRgba[o] = 128.toByte()
            flowRgba[o + 1] = 128.toByte()
            flowRgba[o + 2] = 0
            flowRgba[o + 3] = 0
        }
        flowUploadBuf.clear()
        flowUploadBuf.put(flowRgba)
        flowUploadBuf.position(0)

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, flowTex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, GRID_W, GRID_H, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, flowUploadBuf,
        )
    }

    private fun allocateFrameFbosGl(width: Int, height: Int) {
        if (frameFbos[0] != 0) {
            GLES20.glDeleteFramebuffers(2, frameFbos, 0)
            GLES20.glDeleteTextures(2, frameTexs, 0)
            frameFbos[0] = 0
            frameFbos[1] = 0
        }
        fboWidth = width
        fboHeight = height
        GLES20.glGenFramebuffers(2, frameFbos, 0)
        GLES20.glGenTextures(2, frameTexs, 0)
        for (i in 0..1) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, frameTexs[i])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
            )
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, frameFbos[i])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, frameTexs[i], 0,
            )
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        val preserveFrame = hasAnyFrame && oesTexId != 0
        hasPrevFrame = false
        if (preserveFrame) {
            // Re-capture latest OES frame into the newly sized FBO so resolution changes never flash black.
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, frameFbos[0])
            GLES20.glViewport(0, 0, width, height)
            GLES20.glUseProgram(progOes)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glUniform1i(locOesTex, 0)
            GLES20.glUniformMatrix4fv(locOesMat, 1, false, texMatrix, 0)
            drawQuad(locOesPos, locOesUv)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            currSlot = 0
            hasAnyFrame = true
            drawFrameGl(0L, forcePassThrough = true)
        } else {
            hasAnyFrame = false
        }
    }

    private fun attachOutputSurfaceGl(st: SurfaceTexture, width: Int, height: Int) {
        detachOutputSurfaceGl()
        val cfg = eglConfig ?: return
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT) return
        val surf = EGL14.eglCreateWindowSurface(
            eglDisplay, cfg, st, intArrayOf(EGL14.EGL_NONE), 0,
        )
        if (surf == null || surf == EGL14.EGL_NO_SURFACE) {
            Log.w(TAG, "eglCreateWindowSurface failed")
            onOutputSurfaceError?.let { cb -> mainHandler.post { cb() } }
            return
        }
        outputSurface = surf
        swapErrorStreak = 0
        if (width > 0 && height > 0) {
            outputWidth = width
            outputHeight = height
        } else {
            val dim = IntArray(1)
            EGL14.eglQuerySurface(eglDisplay, surf, EGL14.EGL_WIDTH, dim, 0)
            outputWidth = dim[0]
            EGL14.eglQuerySurface(eglDisplay, surf, EGL14.EGL_HEIGHT, dim, 0)
            outputHeight = dim[0]
        }
        lastVsyncDrawNs = 0L
        if (hasAnyFrame) {
            drawFrameGl(0L, forcePassThrough = !playing)
        }
        if (playing) scheduleVsyncGl()
    }

    private fun detachOutputSurfaceGl() {
        if (outputSurface != EGL14.EGL_NO_SURFACE) {
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                makeCurrentGl(pbufferSurface)
            }
            EGL14.eglDestroySurface(eglDisplay, outputSurface)
            outputSurface = EGL14.EGL_NO_SURFACE
        }
        outputWidth = 0
        outputHeight = 0
    }

    private fun ingestNewFrameGl() {
        val st = inputSurfaceTexture ?: return
        if (!pendingNewFrame) return
        pendingNewFrame = false

        val activeSurface = if (outputSurface != EGL14.EGL_NO_SURFACE) outputSurface else pbufferSurface
        if (activeSurface == EGL14.EGL_NO_SURFACE) return
        makeCurrentGl(activeSurface)

        val tStart = System.nanoTime()
        st.updateTexImage()
        st.getTransformMatrix(texMatrix)

        // Advance ping-pong slot so old curr becomes prev
        val hadAny = hasAnyFrame
        val nextSlot = if (hadAny) (currSlot xor 1) else 0

        // Pass 1: OES external video texture -> full-resolution FBO[nextSlot]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, frameFbos[nextSlot])
        GLES20.glViewport(0, 0, fboWidth, fboHeight)
        GLES20.glUseProgram(progOes)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glUniform1i(locOesTex, 0)
        GLES20.glUniformMatrix4fv(locOesMat, 1, false, texMatrix, 0)
        drawQuad(locOesPos, locOesUv)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        currSlot = nextSlot
        hasAnyFrame = true

        // Update source frame cadence estimate (also detects native 50/60fps WebM/VP9 streams where frameRate == -1)
        if (lastFrameArrivalNs > 0L) {
            val dt = tStart - lastFrameArrivalNs
            if (dt in MIN_SOURCE_INTERVAL_NS..MAX_SOURCE_INTERVAL_NS) {
                estimatedIntervalNs = (estimatedIntervalNs * 3L + dt) / 4L
                if (reportedSourceFps <= 0f && !highFpsBypass) {
                    if (dt < HIGH_FPS_INTERVAL_NS) {
                        highFpsCadenceStreak++
                        if (highFpsCadenceStreak >= HIGH_FPS_STREAK_LIMIT) {
                            highFpsBypass = true
                            val estFps = (1_000_000_000L / estimatedIntervalNs.coerceAtLeast(1L)).toInt()
                            statusSummary = "bypass(measured=${estFps}fps)"
                            TrackLog.d(TAG, "MEMC auto-bypassed: native ~${estFps}fps stream detected")
                        }
                    } else if (highFpsCadenceStreak > 0) {
                        highFpsCadenceStreak--
                    }
                }
            }
        }
        lastFrameArrivalNs = tStart

        val shouldEstimate = playing && !highFpsBypass && !thermalBypass && RustDsp.available
        if (!shouldEstimate) {
            hasPrevFrame = false
            sceneCut = false
            drawFrameGl(0L, forcePassThrough = true)
            return
        }

        // Pass 2: Full-res FBO -> 160x90 Luma FBO + tiny 57 KB readback
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, lumaFbo)
        GLES20.glViewport(0, 0, LUMA_W, LUMA_H)
        GLES20.glUseProgram(progLuma)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, frameTexs[currSlot])
        GLES20.glUniform1i(locLumaTex, 0)
        drawQuad(locLumaPos, locLumaUv)

        lumaReadBuf.clear()
        GLES20.glReadPixels(0, 0, LUMA_W, LUMA_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, lumaReadBuf)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        // Swap prevLuma <-> currLuma and extract R channel (luma)
        val tmp = prevLuma
        prevLuma = currLuma
        currLuma = tmp
        var p = 0
        var b = 0
        val count = LUMA_W * LUMA_H
        while (p < count) {
            currLuma[p] = lumaReadBuf.get(b)
            p++
            b += 4
        }

        if (hadAny) {
            val status = RustDsp.estimateMotionFlow(prevLuma, currLuma, LUMA_W, LUMA_H, flowRgba)
            sceneCut = status == 1
            if (status >= 0) {
                flowUploadBuf.clear()
                flowUploadBuf.put(flowRgba)
                flowUploadBuf.position(0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, flowTex)
                GLES20.glTexSubImage2D(
                    GLES20.GL_TEXTURE_2D, 0, 0, 0, GRID_W, GRID_H,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, flowUploadBuf,
                )
                hasPrevFrame = true
            } else {
                hasPrevFrame = false
            }
        } else {
            hasPrevFrame = false
            sceneCut = false
        }

        val elapsedUs = (System.nanoTime() - tStart) / 1_000L
        val elapsedMs = elapsedUs / 1_000L
        if (elapsedMs > SLOW_FRAME_BUDGET_MS) {
            slowFrameStreak++
            if (slowFrameStreak >= SLOW_FRAME_STREAK_LIMIT) {
                thermalBypass = true
                statusSummary = "bypass(thermal=${elapsedMs}ms)"
                TrackLog.d(TAG, "MEMC auto-bypassed after $slowFrameStreak slow frames (${elapsedMs}ms)")
            }
        } else if (slowFrameStreak > 0) {
            slowFrameStreak--
        }

        if (telemetryWindowStartNs == 0L) telemetryWindowStartNs = tStart
        telemetrySourceFrames++
        telemetryTotalUs += elapsedUs
        if (sceneCut) telemetrySceneCuts++
        val windowNs = tStart - telemetryWindowStartNs
        if (windowNs >= 5_000_000_000L && telemetrySourceFrames > 0) {
            val windowSec = windowNs / 1_000_000_000.0
            val srcFps = if (reportedSourceFps > 0f) reportedSourceFps.toInt() else (telemetrySourceFrames / windowSec).toInt()
            val outFps = (telemetryDrawnFrames / windowSec).toInt()
            val avgMs = (telemetryTotalUs / telemetrySourceFrames) / 1000.0
            val summary = "active ${fboWidth}x${fboHeight} ${srcFps}->${outFps}fps avg=${String.format(java.util.Locale.US, "%.1f", avgMs)}ms cuts=$telemetrySceneCuts"
            statusSummary = summary
            TrackLog.d(TAG, "MEMC $summary")
            telemetryWindowStartNs = tStart
            telemetrySourceFrames = 0
            telemetryDrawnFrames = 0
            telemetrySceneCuts = 0
            telemetryTotalUs = 0L
        }

        // Let Choreographer pace steady-state 60 Hz draws cleanly on display VSync;
        // draw immediately only on first frame, scene cut, pause, or without Choreographer.
        if (!playing || choreographer == null || !hasPrevFrame || sceneCut) {
            drawFrameGl(0L, forcePassThrough = !hasPrevFrame || sceneCut || !playing)
        }
    }

    private fun onVsyncTick(frameTimeNanos: Long) {
        if (released.get() || !playing) return
        // Gate using Choreographer's strictly monotonic VSync timestamp so scheduling
        // jitter never skips the 16.67 ms slot on 60/120 Hz panels.
        if (hasAnyFrame && outputSurface != EGL14.EGL_NO_SURFACE &&
            (lastVsyncDrawNs == 0L || frameTimeNanos - lastVsyncDrawNs >= TARGET_VSYNC_INTERVAL_NS)
        ) {
            drawFrameGl(frameTimeNanos, forcePassThrough = false)
        }
        scheduleVsyncGl()
    }

    private fun drawFrameGl(nowNs: Long, forcePassThrough: Boolean) {
        if (outputSurface == EGL14.EGL_NO_SURFACE || !hasAnyFrame || outputWidth <= 0 || outputHeight <= 0) {
            return
        }
        makeCurrentGl(outputSurface)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, outputWidth, outputHeight)

        val bypass = forcePassThrough || !hasPrevFrame || highFpsBypass || thermalBypass || sceneCut || !playing
        val alpha = if (bypass || lastFrameArrivalNs == 0L) {
            1f
        } else {
            // Always compare against System.nanoTime() (same clock as lastFrameArrivalNs)
            // so Choreographer.frameTimeNanos offset never skews interpolation phase.
            val elapsed = (System.nanoTime() - lastFrameArrivalNs).coerceAtLeast(0L)
            (elapsed.toFloat() / estimatedIntervalNs.toFloat()).coerceIn(0f, 1f)
        }

        val prevSlot = currSlot xor 1
        GLES20.glUseProgram(progInterp)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, frameTexs[prevSlot])
        GLES20.glUniform1i(locInterpPrev, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, frameTexs[currSlot])
        GLES20.glUniform1i(locInterpCurr, 1)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, flowTex)
        GLES20.glUniform1i(locInterpFlow, 2)

        GLES20.glUniform1f(locInterpAlpha, alpha)
        GLES20.glUniform2f(
            locInterpMaxShift,
            SEARCH_RADIUS / LUMA_W.toFloat(),
            SEARCH_RADIUS / LUMA_H.toFloat(),
        )
        GLES20.glUniform1f(locInterpBypass, if (bypass) 1f else 0f)

        drawQuad(locInterpPos, locInterpUv)
        val swapped = EGL14.eglSwapBuffers(eglDisplay, outputSurface)
        if (nowNs > 0L) lastVsyncDrawNs = nowNs
        if (swapped) {
            swapErrorStreak = 0
            telemetryDrawnFrames++
            val view = attachedView
            if (view != null && notifiedView !== view) {
                notifiedView = view
                onFrameDrawn?.let { cb ->
                    mainHandler.post {
                        if (!cb(view) && notifiedView === view) {
                            notifiedView = null
                        }
                    }
                }
            }
        } else {
            swapErrorStreak++
            if (swapErrorStreak >= 3) {
                swapErrorStreak = 0
                detachOutputSurfaceGl()
                onOutputSurfaceError?.let { cb -> mainHandler.post { cb() } }
            }
        }
    }

    private fun drawQuad(posLoc: Int, uvLoc: Int) {
        val buf = quadBuffer ?: return
        if (posLoc < 0 || uvLoc < 0) return
        buf.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, buf)
        buf.position(2)
        GLES20.glEnableVertexAttribArray(uvLoc)
        GLES20.glVertexAttribPointer(uvLoc, 2, GLES20.GL_FLOAT, false, 16, buf)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(uvLoc)
    }

    private fun scheduleVsyncGl() {
        if (vsyncScheduled || released.get() || !playing) return
        val ch = choreographer
        if (ch != null) {
            vsyncScheduled = true
            ch.postFrameCallback(vsyncCallback)
        }
    }

    private fun cancelVsyncGl() {
        if (vsyncScheduled) {
            choreographer?.removeFrameCallback(vsyncCallback)
            vsyncScheduled = false
        }
    }

    private fun makeCurrentGl(surface: EGLSurface) {
        if (EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW) != surface ||
            EGL14.eglGetCurrentContext() != eglContext
        ) {
            EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)
        }
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        check(status[0] != 0) { "Shader link failed: ${GLES20.glGetProgramInfoLog(prog)}" }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] != 0) { "Shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}" }
        return shader
    }

    private fun releaseGlResources() {
        inputSurface?.release()
        inputSurface = null
        inputSurfaceTexture?.setOnFrameAvailableListener(null)
        inputSurfaceTexture?.release()
        inputSurfaceTexture = null

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            detachOutputSurfaceGl()
            if (pbufferSurface != EGL14.EGL_NO_SURFACE && eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
            }
            if (frameFbos[0] != 0) {
                GLES20.glDeleteFramebuffers(2, frameFbos, 0)
                GLES20.glDeleteTextures(2, frameTexs, 0)
            }
            if (lumaFbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(lumaFbo), 0)
            if (lumaTex != 0) GLES20.glDeleteTextures(1, intArrayOf(lumaTex), 0)
            if (flowTex != 0) GLES20.glDeleteTextures(1, intArrayOf(flowTex), 0)
            if (oesTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0)
            if (progOes != 0) GLES20.glDeleteProgram(progOes)
            if (progLuma != 0) GLES20.glDeleteProgram(progLuma)
            if (progInterp != 0) GLES20.glDeleteProgram(progInterp)

            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT,
            )
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                pbufferSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }
}
