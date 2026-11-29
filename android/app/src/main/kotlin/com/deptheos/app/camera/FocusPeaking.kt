package com.deptheos.app.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES31
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Surface
import com.deptheos.app.engine.AppLog
import kotlin.math.exp
import kotlin.math.max

private val log = AppLog("peaking")

/**
 * The camera's live picture, and focus peaking over it, drawn with
 * OpenGL ES 3.1 compute shaders: the iOS camera's measure (ADR-162), all
 * on the GPU with no readback.
 *
 * Focus is how abruptly brightness changes, not how much: an in-focus
 * edge's one-pixel step is several times its slope over a few pixels, a
 * defocused edge's about the same. Per frame:
 * 1. the frame into the grid, one channel;
 * 2. a self-guided guided filter from box means: noise flattened, edges kept;
 * 3. per pixel, the strongest one-pixel step over four directions (fine)
 *    and the slope over a few pixels that way (coarse), squared, averaged
 *    over a small Gaussian window, with the frame's mean fine energy;
 * 4. score = (fine − coarse) / (coarse + noise floor), the floor from the
 *    frame's mean, kept only on edges;
 * 5. marks grown a pixel, and the score's mean and spread;
 * 6. three tiers (cyan, yellow, red), each past both a fixed level, which
 *    keeps a defocused frame quiet, and one from the frame's statistics.
 * A `BORDER` band at the edge is never marked nor counted.
 *
 * Its GL context lives on a thread of its own ("camera-peaking"), as a
 * context can't move between threads; nothing else runs there. The
 * camera writes into `surface`; the picture goes to the view's surface
 * given by `attach`, turned upright by `rotation`.
 */
class FocusPeaking(private var feed: Size) {
    private val thread = HandlerThread("camera-peaking").apply { start() }
    private val handler = Handler(thread.looper)

    /** The camera's output, once made on the GL thread; handed to the main thread by `prepare`. */
    @Volatile var surface: Surface? = null
        private set

    // ---- the GL thread's alone
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var windowTexture: SurfaceTexture? = null
    private var windowSize = Size(0, 0)
    private var cameraTexture: SurfaceTexture? = null
    private var oes = 0
    private val transform = FloatArray(16)
    private var pipeline: Pipeline? = null
    /** The context has ES 3.1's compute shaders, which the measure needs. */
    private var computes = false
    private var showProgram = 0
    private var frameWaiting = false
    private var frames = 0
    private var timedSince = 0L

    /** Set from the main thread, read on the GL thread. */
    @Volatile var peaking = true
    /** The turn from the sensor's picture to the screen's, whatever the camera's buffers already carry. */
    @Volatile var rotation = 0
    private var loggedTurn = -1

    /** Make the context and the camera's surface; `ready` runs on the main thread with it, or `null` if GL can't start. */
    fun prepare(ready: (Surface?) -> Unit) {
        val main = Handler(Looper.getMainLooper())
        handler.post {
            val made = try {
                start()
                surface
            } catch (e: Exception) {
                log.error { "the picture's GL didn't start: ${e.message}" }
                null
            }
            main.post { ready(made) }
        }
    }

    /** The camera's feed at another size (another lens): the measure is made again for it; `done` on the main thread. */
    fun resize(to: Size, done: () -> Unit) {
        val main = Handler(Looper.getMainLooper())
        handler.post {
            if (to != feed && display != EGL14.EGL_NO_DISPLAY) {
                feed = to
                EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
                cameraTexture?.setDefaultBufferSize(to.width, to.height)
                pipeline?.release()
                pipeline = measure(to)
            }
            main.post(done)
        }
    }

    /** Draw into `texture` (a `TextureView`'s), `width` by `height`. */
    fun attach(texture: SurfaceTexture, width: Int, height: Int) {
        handler.post {
            detachNow()
            if (display == EGL14.EGL_NO_DISPLAY) return@post
            window = EGL14.eglCreateWindowSurface(display, config, texture, intArrayOf(EGL14.EGL_NONE), 0)
            windowTexture = texture
            windowSize = Size(width, height)
            if (window == EGL14.EGL_NO_SURFACE) log.error { "no window surface: ${EGL14.eglGetError()}" }
        }
    }

    fun resized(width: Int, height: Int) {
        handler.post { windowSize = Size(width, height) }
    }

    /** The view's surface is going: drawing stops, and the surface is released here, or now once the thread is gone. */
    fun detach(texture: SurfaceTexture) {
        val posted = handler.post {
            if (windowTexture === texture) detachNow()
            texture.release()
        }
        if (!posted) texture.release()
    }

    /** Everything goes, the thread too; the view's surface goes with `detach`. */
    fun release() {
        handler.post {
            detachNow()
            pipeline?.release()
            pipeline = null
            if (showProgram != 0) GLES31.glDeleteProgram(showProgram)
            showProgram = 0
            cameraTexture?.release()
            cameraTexture = null
            surface?.release()
            surface = null
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
            display = EGL14.EGL_NO_DISPLAY
            thread.quitSafely()
        }
    }

    // ------------------------------------------------------------ the GL thread

    private fun start() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "EGL not initialized" }
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0) { "no EGL config" }
        config = configs[0]
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "no GL context" }
        pbuffer = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) { "GL context not current" }
        val textures = IntArray(1)
        GLES31.glGenTextures(1, textures, 0)
        oes = textures[0]
        GLES31.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes)
        GLES31.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES31.GL_TEXTURE_MIN_FILTER, GLES31.GL_LINEAR)
        GLES31.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES31.GL_TEXTURE_MAG_FILTER, GLES31.GL_LINEAR)
        GLES31.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES31.GL_TEXTURE_WRAP_S, GLES31.GL_CLAMP_TO_EDGE)
        GLES31.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES31.GL_TEXTURE_WRAP_T, GLES31.GL_CLAMP_TO_EDGE)
        val camera = SurfaceTexture(oes)
        camera.setDefaultBufferSize(feed.width, feed.height)
        camera.setOnFrameAvailableListener({ frameArrived() }, handler)
        cameraTexture = camera
        surface = Surface(camera)
        showProgram = program(PeakingShaders.QUAD_VERTEX, PeakingShaders.SHOW_FRAGMENT)
        val major = IntArray(1)
        val minor = IntArray(1)
        GLES31.glGetIntegerv(GLES31.GL_MAJOR_VERSION, major, 0)
        GLES31.glGetIntegerv(GLES31.GL_MINOR_VERSION, minor, 0)
        computes = major[0] > 3 || (major[0] == 3 && minor[0] >= 1)
        pipeline = measure(feed)
        log.info {
            "picture ${feed.width}×${feed.height}, GL ${GLES31.glGetString(GLES31.GL_VERSION)}, " +
                "peaking ${pipeline?.let { "${it.width}×${it.height}" } ?: if (computes) "off" else "off: no ES 3.1"}"
        }
    }

    /** The measure for `feed`; `null`, the plain picture, without ES 3.1 or should its shaders not build. */
    private fun measure(feed: Size): Pipeline? {
        if (!computes) return null
        return try {
            Pipeline(grid(feed), feed)
        } catch (e: Exception) {
            log.error { "focus peaking's shaders didn't build: ${e.message}" }
            null
        }
    }

    private fun detachNow() {
        if (window == EGL14.EGL_NO_SURFACE) return
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        EGL14.eglDestroySurface(display, window)
        window = EGL14.EGL_NO_SURFACE
        windowTexture = null
    }

    /** At most one draw waits, so a slow frame drops the next rather than queue it. */
    private fun frameArrived() {
        if (frameWaiting) return
        frameWaiting = true
        handler.post {
            frameWaiting = false
            draw()
        }
    }

    private fun draw() {
        val camera = cameraTexture ?: return
        val target = if (window != EGL14.EGL_NO_SURFACE) window else pbuffer
        if (!EGL14.eglMakeCurrent(display, target, target, context)) return
        camera.updateTexImage()
        camera.getTransformMatrix(transform)
        if (window == EGL14.EGL_NO_SURFACE || showProgram == 0) return
        val started = System.nanoTime()
        val built = builtTurn(transform)
        if (built != loggedTurn) {
            loggedTurn = built
            log.debug { "the camera's buffers come turned $built°" }
        }
        val pipeline = pipeline
        val marks = if (peaking && pipeline != null) pipeline.measure(oes, transform, built) else 0
        GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, 0)
        GLES31.glViewport(0, 0, windowSize.width, windowSize.height)
        show(oes, marks, built)
        EGL14.eglSwapBuffers(display, window)
        frames += 1
        if (marks != 0 && frames % 300 == 0) {
            val took = (System.nanoTime() - started) / 1e6
            if (System.nanoTime() - timedSince > 30_000_000_000L) {
                timedSince = System.nanoTime()
                log.debug { "peaking frame drawn in ${"%.1f".format(took)} ms" }
            }
        }
    }

    /** The camera's picture on the current surface, `marks` over it when not 0; `built` is the turn `transform` already gives. */
    private fun show(oes: Int, marks: Int, built: Int) {
        GLES31.glUseProgram(showProgram)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
        GLES31.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes)
        GLES31.glUniform1i(uniform(showProgram, "camera"), 0)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE1)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, marks)
        GLES31.glUniform1i(uniform(showProgram, "marks"), 1)
        GLES31.glUniformMatrix4fv(uniform(showProgram, "transform"), 1, false, transform, 0)
        GLES31.glUniform1i(uniform(showProgram, "peaking"), if (marks != 0) 1 else 0)
        GLES31.glUniform1i(uniform(showProgram, "rotation"), (rotation - built + 360) % 360)
        GLES31.glUniform1i(uniform(showProgram, "marksTurn"), built)
        GLES31.glDrawArrays(GLES31.GL_TRIANGLE_STRIP, 0, 4)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
    }

    /** The grid the measure runs at: the feed, its long side at most `MAX_LONG`. */
    private fun grid(feed: Size): Size {
        val long = max(feed.width, feed.height)
        if (long <= MAX_LONG) return feed
        val scale = MAX_LONG.toFloat() / long
        return Size((feed.width * scale).toInt(), (feed.height * scale).toInt())
    }

    /** The measure's programs and the grid's textures. GL thread only. */
    private class Pipeline(grid: Size, feed: Size) {
        val width = grid.width
        val height = grid.height
        private val frameProgram = program(PeakingShaders.QUAD_VERTEX, PeakingShaders.FRAME_FRAGMENT)
        private val luma = compute(PeakingShaders.LUMA)
        private val box32 = compute(PeakingShaders.box("rgba32f"))
        private val box16 = compute(PeakingShaders.box("rgba16f"))
        private val coefficients = compute(PeakingShaders.COEFFICIENTS)
        private val apply = compute(PeakingShaders.APPLY)
        private val gradients = compute(PeakingShaders.GRADIENTS)
        private val blur = compute(PeakingShaders.BLUR)
        private val score = compute(PeakingShaders.SCORE)
        private val grow = compute(PeakingShaders.GROW)
        private val overlay = compute(PeakingShaders.OVERLAY)
        private val reduce = compute(PeakingShaders.REDUCE)
        private val reduceFinal = compute(PeakingShaders.REDUCE_FINAL)

        private val frame = texture(GLES31.GL_RGBA8, linear = true)
        private val lumaPair = texture(GLES31.GL_RGBA32F)
        private val meanPair = texture(GLES31.GL_RGBA32F)
        private val coef = texture(GLES31.GL_RGBA16F)
        private val coefMean = texture(GLES31.GL_RGBA16F)
        private val clean = texture(GLES31.GL_R32F)
        private val grad = texture(GLES31.GL_RGBA16F)
        private val blurred = texture(GLES31.GL_RGBA16F)
        private val gradAvg = texture(GLES31.GL_RGBA16F)
        private val scored = texture(GLES31.GL_R32F)
        private val grown = texture(GLES31.GL_R32F)
        private val marks = texture(GLES31.GL_RGBA8, linear = true)
        private val framebuffer = IntArray(1).also { GLES31.glGenFramebuffers(1, it, 0) }[0]
        private val groupsX = (width + 15) / 16
        private val groupsY = (height + 15) / 16
        private val buffers = IntArray(2).also { GLES31.glGenBuffers(2, it, 0) }
        private val interior = max(1, (width - 2 * BORDER) * (height - 2 * BORDER)).toFloat()
        private val weights = gaussian(ENERGY_SIGMA, BLUR_RADIUS)
        /** Four taps when the feed is read well smaller. */
        private val multiTap = max(feed.width.toFloat() / width, feed.height.toFloat() / height) > 1.25f

        init {
            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffers[0])
            GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, groupsX * groupsY * 8, null, GLES31.GL_DYNAMIC_COPY)
            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffers[1])
            GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, 16, null, GLES31.GL_DYNAMIC_COPY)
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, framebuffer)
            GLES31.glFramebufferTexture2D(GLES31.GL_FRAMEBUFFER, GLES31.GL_COLOR_ATTACHMENT0, GLES31.GL_TEXTURE_2D, frame, 0)
            check(GLES31.glCheckFramebufferStatus(GLES31.GL_FRAMEBUFFER) == GLES31.GL_FRAMEBUFFER_COMPLETE) { "grid framebuffer incomplete" }
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, 0)
            checkGl("pipeline")
        }

        /** The marks for the frame in `oes`, unturned (`built` undone): a texture, opaque color where marked. */
        fun measure(oes: Int, transform: FloatArray, built: Int): Int {
            // 1. Into the grid.
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, framebuffer)
            GLES31.glViewport(0, 0, width, height)
            GLES31.glUseProgram(frameProgram)
            GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
            GLES31.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes)
            GLES31.glUniform1i(uniform(frameProgram, "camera"), 0)
            GLES31.glUniformMatrix4fv(uniform(frameProgram, "transform"), 1, false, transform, 0)
            GLES31.glUniform2f(uniform(frameProgram, "tap"), 1f / width, 1f / height)
            GLES31.glUniform1i(uniform(frameProgram, "multiTap"), if (multiTap) 1 else 0)
            GLES31.glUniform1i(uniform(frameProgram, "rotation"), (360 - built) % 360)
            GLES31.glDrawArrays(GLES31.GL_TRIANGLE_STRIP, 0, 4)
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, 0)
            step(luma, lumaPair, GLES31.GL_RGBA32F, "src" to frame)

            // 2. The self-guided filter.
            step(box32, meanPair, GLES31.GL_RGBA32F, "src" to lumaPair) { GLES31.glUniform1i(uniform(it, "radius"), GUIDE_RADIUS) }
            step(coefficients, coef, GLES31.GL_RGBA16F, "means" to meanPair) {
                GLES31.glUniform1f(uniform(it, "epsilon"), GUIDE_SIGMA * GUIDE_SIGMA)
            }
            step(box16, coefMean, GLES31.GL_RGBA16F, "src" to coef) { GLES31.glUniform1i(uniform(it, "radius"), GUIDE_RADIUS) }
            step(apply, clean, GLES31.GL_R32F, "luma" to lumaPair, "coefficients" to coefMean)

            // 3. Gradient energies, their mean over the frame, their window averages.
            step(gradients, grad, GLES31.GL_RGBA16F, "img" to clean) {
                GLES31.glUniform1i(uniform(it, "coarseStep"), COARSE_STEP)
                GLES31.glUniform1f(uniform(it, "gain"), GAIN)
            }
            statistics(grad, slot = 0)
            step(blur, blurred, GLES31.GL_RGBA16F, "src" to grad) { blurUniforms(it, 1, 0) }
            step(blur, gradAvg, GLES31.GL_RGBA16F, "src" to blurred) { blurUniforms(it, 0, 1) }

            // 4. Score.
            step(score, scored, GLES31.GL_R32F, "grad" to grad, "gradAvg" to gradAvg) {
                GLES31.glUniform1f(uniform(it, "floorScale"), FLOOR_SCALE)
                GLES31.glUniform1f(uniform(it, "floorMin"), FLOOR_MIN * FLOOR_MIN * GAIN * GAIN)
                GLES31.glUniform1f(uniform(it, "coarseWeight"), COARSE_WEIGHT)
                GLES31.glUniform1f(uniform(it, "contrastMin"), CONTRAST_MIN)
                GLES31.glUniform1f(uniform(it, "gateFraction"), GATE_FRACTION)
                GLES31.glUniform1i(uniform(it, "margin"), BORDER)
            }

            // 5. Grown, then the score's statistics.
            step(grow, grown, GLES31.GL_R32F, "src" to scored) { GLES31.glUniform1i(uniform(it, "radius"), GROW_RADIUS) }
            statistics(grown, slot = 1)

            // 6. The tiers.
            step(overlay, marks, GLES31.GL_RGBA8, "score" to grown) {
                GLES31.glUniform3f(uniform(it, "absolute"), 1.0f, 1.5f, 2.2f)
                GLES31.glUniform3f(uniform(it, "spread"), 2.0f, 3.0f, 4.5f)
                GLES31.glUniform4f(uniform(it, "color0"), 0.20f, 0.90f, 1.00f, 1f)
                GLES31.glUniform4f(uniform(it, "color1"), 1.00f, 0.85f, 0.10f, 1f)
                GLES31.glUniform4f(uniform(it, "color2"), 1.00f, 0.20f, 0.15f, 1f)
                GLES31.glUniform1i(uniform(it, "margin"), BORDER)
            }
            GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
            return marks
        }

        /** The mean and variance of `of`'s first channel over the interior, into the stats buffer at `slot`. */
        private fun statistics(of: Int, slot: Int) {
            GLES31.glUseProgram(reduce)
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, buffers[0])
            sampler(reduce, "src", of, 0)
            GLES31.glUniform1i(uniform(reduce, "margin"), BORDER)
            GLES31.glDispatchCompute(groupsX, groupsY, 1)
            GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT)
            GLES31.glUseProgram(reduceFinal)
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, buffers[0])
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, buffers[1])
            GLES31.glUniform1i(uniform(reduceFinal, "count"), groupsX * groupsY)
            GLES31.glUniform1f(uniform(reduceFinal, "pixels"), interior)
            GLES31.glUniform1i(uniform(reduceFinal, "slot"), slot)
            GLES31.glDispatchCompute(1, 1, 1)
            GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT)
        }

        private fun blurUniforms(program: Int, dx: Int, dy: Int) {
            GLES31.glUniform2i(uniform(program, "direction"), dx, dy)
            GLES31.glUniform1i(uniform(program, "radius"), BLUR_RADIUS)
            GLES31.glUniform1fv(uniform(program, "weights"), weights.size, weights, 0)
        }

        /** One compute step into `into`, its samplers bound in order. */
        private fun step(
            program: Int,
            into: Int,
            format: Int,
            vararg inputs: Pair<String, Int>,
            uniforms: (Int) -> Unit = {},
        ) {
            GLES31.glUseProgram(program)
            inputs.forEachIndexed { unit, (name, texture) -> sampler(program, name, texture, unit) }
            GLES31.glBindImageTexture(0, into, 0, false, 0, GLES31.GL_WRITE_ONLY, format)
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, buffers[1])
            uniforms(program)
            GLES31.glDispatchCompute(groupsX, groupsY, 1)
            GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)
        }

        private fun sampler(program: Int, name: String, texture: Int, unit: Int) {
            GLES31.glActiveTexture(GLES31.GL_TEXTURE0 + unit)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, texture)
            GLES31.glUniform1i(uniform(program, name), unit)
        }

        private fun texture(format: Int, linear: Boolean = false): Int {
            val id = IntArray(1).also { GLES31.glGenTextures(1, it, 0) }[0]
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, id)
            GLES31.glTexStorage2D(GLES31.GL_TEXTURE_2D, 1, format, width, height)
            val filter = if (linear) GLES31.GL_LINEAR else GLES31.GL_NEAREST
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MIN_FILTER, filter)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MAG_FILTER, filter)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_S, GLES31.GL_CLAMP_TO_EDGE)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_T, GLES31.GL_CLAMP_TO_EDGE)
            return id
        }

        fun release() {
            val textures = intArrayOf(frame, lumaPair, meanPair, coef, coefMean, clean, grad, blurred, gradAvg, scored, grown, marks)
            GLES31.glDeleteTextures(textures.size, textures, 0)
            GLES31.glDeleteFramebuffers(1, intArrayOf(framebuffer), 0)
            GLES31.glDeleteBuffers(2, buffers, 0)
            for (p in intArrayOf(
                frameProgram, luma, box32, box16, coefficients, apply, gradients, blur, score, grow, overlay,
                reduce, reduceFinal,
            )) {
                GLES31.glDeleteProgram(p)
            }
        }
    }

    private companion object {
        /** The feed is read at most this size, as iOS's. */
        const val MAX_LONG = 1920

        // Tuning, iOS's, set on preview frames at 1398×1864.
        const val GUIDE_RADIUS = 2
        const val GUIDE_SIGMA = 0.03f
        const val COARSE_STEP = 4
        const val ENERGY_SIGMA = 2.5f
        const val BLUR_RADIUS = 8
        const val FLOOR_SCALE = 1.0f
        const val FLOOR_MIN = 0.01f
        const val COARSE_WEIGHT = 1.0f
        const val CONTRAST_MIN = 2.0f
        const val GATE_FRACTION = 0.6f
        /** At least one past the coarse step, whose edge reads are clamped. */
        const val BORDER = 8
        const val GROW_RADIUS = 1
        /** Before squaring, so energies stay inside half-float range. */
        const val GAIN = 64f

        /** Normalized weights from the center out, `radius + 1` of them, padded to the shader's 17. */
        fun gaussian(sigma: Float, radius: Int): FloatArray {
            val w = FloatArray(17)
            for (i in 0..radius) w[i] = exp(-(i * i) / (2f * sigma * sigma))
            val total = w[0] + 2 * (1..radius).sumOf { w[it].toDouble() }.toFloat()
            for (i in 0..radius) w[i] /= total
            return w
        }

        fun uniform(program: Int, name: String) = GLES31.glGetUniformLocation(program, name)

        fun shader(type: Int, source: String): Int {
            val id = GLES31.glCreateShader(type)
            GLES31.glShaderSource(id, source)
            GLES31.glCompileShader(id)
            val ok = IntArray(1)
            GLES31.glGetShaderiv(id, GLES31.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                val why = GLES31.glGetShaderInfoLog(id)
                GLES31.glDeleteShader(id)
                error("shader didn't compile: $why")
            }
            return id
        }

        fun link(vararg shaders: Int): Int {
            val id = GLES31.glCreateProgram()
            shaders.forEach { GLES31.glAttachShader(id, it) }
            GLES31.glLinkProgram(id)
            shaders.forEach { GLES31.glDeleteShader(it) }
            val ok = IntArray(1)
            GLES31.glGetProgramiv(id, GLES31.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) {
                val why = GLES31.glGetProgramInfoLog(id)
                GLES31.glDeleteProgram(id)
                error("program didn't link: $why")
            }
            return id
        }

        fun program(vertex: String, fragment: String) =
            link(shader(GLES31.GL_VERTEX_SHADER, vertex), shader(GLES31.GL_FRAGMENT_SHADER, fragment))

        fun compute(source: String) = link(shader(GLES31.GL_COMPUTE_SHADER, source))

        fun checkGl(what: String) {
            val e = GLES31.glGetError()
            check(e == GLES31.GL_NO_ERROR) { "GL error $e in $what" }
        }
    }
}

/**
 * The quarter turn a `SurfaceTexture` transform gives besides its usual
 * flip of y, in the quad's terms (0, 90, 180 or 270): some phones turn the
 * camera's buffers by the sensor's orientation themselves.
 */
internal fun builtTurn(m: FloatArray): Int = when {
    kotlin.math.abs(m[4]) <= kotlin.math.abs(m[0]) -> if (m[0] >= 0) 0 else 180
    m[4] < 0 -> 90
    else -> 270
}
