package com.izakfoster.vitro.gl

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.view.Surface

enum class SwapResult {
    OK,
    SURFACE_LOST,
    CONTEXT_LOST,
    ERROR,
}

/**
 * Owns a single EGL14 display, OpenGL ES 3.0 context, a persistent 1x1 pbuffer surface,
 * and an optional window [EGLSurface] (§3.1, §3.2).
 *
 * Detaching a window surface binds the persistent 1x1 pbuffer before destroying the window
 * surface so the [EGLContext], compiled programs, and textures survive surface recreation
 * on 100% of EGL 1.4 drivers without requiring `EGL_KHR_surfaceless_context`.
 */
class EglCore {
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var config: EGLConfig? = null
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var windowSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var currentSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    val isInitialized: Boolean
        get() = display != EGL14.EGL_NO_DISPLAY && context != EGL14.EGL_NO_CONTEXT

    val hasWindowSurface: Boolean
        get() = windowSurface != EGL14.EGL_NO_SURFACE

    val eglContext: EGLContext
        get() = context

    fun init(): Boolean {
        if (isInitialized) return true

        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (dpy == EGL14.EGL_NO_DISPLAY) return false

        val version = IntArray(2)
        if (!EGL14.eglInitialize(dpy, version, 0, version, 1)) {
            return false
        }

        val chosenConfig = chooseConfig(dpy, EGLExt.EGL_OPENGL_ES3_BIT_KHR)
            ?: chooseConfig(dpy, EGL14.EGL_OPENGL_ES2_BIT)
        if (chosenConfig == null) {
            EGL14.eglTerminate(dpy)
            return false
        }

        val ctxAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL14.EGL_NONE,
        )
        val ctx = EGL14.eglCreateContext(dpy, chosenConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) {
            EGL14.eglTerminate(dpy)
            return false
        }

        val pbufAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE,
        )
        val pbuf = EGL14.eglCreatePbufferSurface(dpy, chosenConfig, pbufAttribs, 0)
        if (pbuf == null || pbuf == EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroyContext(dpy, ctx)
            EGL14.eglTerminate(dpy)
            return false
        }

        display = dpy
        config = chosenConfig
        context = ctx
        pbufferSurface = pbuf

        if (!makePbufferCurrent()) {
            release()
            return false
        }
        return true
    }

    fun makePbufferCurrent(): Boolean {
        if (!isInitialized || pbufferSurface == EGL14.EGL_NO_SURFACE) return false
        return makeCurrentInternal(pbufferSurface)
    }

    fun createWindowSurface(surface: Surface): Boolean {
        if (!isInitialized) return false
        val cfg = config ?: return false

        destroyWindowSurface()

        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        val win = EGL14.eglCreateWindowSurface(display, cfg, surface, surfAttribs, 0)
        if (win == null || win == EGL14.EGL_NO_SURFACE) {
            return false
        }

        windowSurface = win
        if (!makeCurrentInternal(win)) {
            destroyWindowSurface()
            return false
        }
        EGL14.eglSwapInterval(display, 1)
        return true
    }

    fun makeWindowCurrent(): Boolean {
        if (!isInitialized || windowSurface == EGL14.EGL_NO_SURFACE) return false
        return makeCurrentInternal(windowSurface)
    }

    /**
     * Binds the persistent 1x1 pbuffer and destroys only the window [EGLSurface],
     * preserving the [EGLContext] and all GL objects.
     */
    fun destroyWindowSurface() {
        if (windowSurface == EGL14.EGL_NO_SURFACE) return
        if (isInitialized) {
            makePbufferCurrent()
            EGL14.eglDestroySurface(display, windowSurface)
        }
        windowSurface = EGL14.EGL_NO_SURFACE
    }

    /**
     * Creates an offscreen pbuffer surface for validation, thumbnail capture, or tests.
     */
    fun createPbufferSurface(width: Int, height: Int): EGLSurface {
        check(isInitialized) { "EglCore must be initialized before creating a pbuffer surface" }
        val cfg = checkNotNull(config)
        val attribs = intArrayOf(
            EGL14.EGL_WIDTH, width.coerceAtLeast(1),
            EGL14.EGL_HEIGHT, height.coerceAtLeast(1),
            EGL14.EGL_NONE,
        )
        val surface = EGL14.eglCreatePbufferSurface(display, cfg, attribs, 0)
        check(surface != null && surface != EGL14.EGL_NO_SURFACE) {
            "eglCreatePbufferSurface(${width}x${height}) failed: 0x${EGL14.eglGetError().toString(16)}"
        }
        return surface
    }

    fun makeCurrent(surface: EGLSurface): Boolean {
        if (!isInitialized || surface == EGL14.EGL_NO_SURFACE) return false
        return makeCurrentInternal(surface)
    }

    fun destroySurface(surface: EGLSurface) {
        if (surface == EGL14.EGL_NO_SURFACE || !isInitialized) return
        if (currentSurface == surface) {
            makePbufferCurrent()
        }
        EGL14.eglDestroySurface(display, surface)
    }

    fun swapBuffers(): SwapResult {
        if (!isInitialized || windowSurface == EGL14.EGL_NO_SURFACE) {
            return SwapResult.SURFACE_LOST
        }
        if (EGL14.eglSwapBuffers(display, windowSurface)) {
            return SwapResult.OK
        }
        return when (EGL14.eglGetError()) {
            EGL14.EGL_BAD_SURFACE,
            EGL14.EGL_BAD_NATIVE_WINDOW,
            -> SwapResult.SURFACE_LOST

            EGL14.EGL_CONTEXT_LOST -> SwapResult.CONTEXT_LOST
            else -> SwapResult.ERROR
        }
    }

    fun release() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                display,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT,
            )
            if (windowSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, windowSurface)
            }
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, pbufferSurface)
            }
            if (context != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(display, context)
            }
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY
        config = null
        context = EGL14.EGL_NO_CONTEXT
        pbufferSurface = EGL14.EGL_NO_SURFACE
        windowSurface = EGL14.EGL_NO_SURFACE
        currentSurface = EGL14.EGL_NO_SURFACE
    }

    private fun makeCurrentInternal(surface: EGLSurface): Boolean {
        val ok = EGL14.eglMakeCurrent(display, surface, surface, context)
        if (ok) {
            currentSurface = surface
        }
        return ok
    }

    private fun chooseConfig(dpy: EGLDisplay, renderableType: Int): EGLConfig? {
        val attribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, renderableType,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, 0,
            EGL14.EGL_STENCIL_SIZE, 0,
            EGL14.EGL_SAMPLE_BUFFERS, 0,
            EGL14.EGL_SAMPLES, 0,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        val ok = EGL14.eglChooseConfig(dpy, attribs, 0, configs, 0, configs.size, numConfigs, 0)
        return if (ok && numConfigs[0] > 0) configs[0] else null
    }
}
