package com.izakfoster.vitro.ui.studio

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewTreeObserver
import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.content.OnConfigurationChangedProvider
import androidx.core.util.Consumer
import androidx.lifecycle.compose.LifecycleResumeEffect

/**
 * Full-bleed SurfaceView-backed GL preview surface (`AndroidExternalSurface`) hosting
 * the `StudioViewModel`'s private [StudioRenderer] (`RenderThread`) (§3.1, §5.1).
 *
 * Surface destruction calls `detachSurfaceBlocking()`, tearing down only the window
 * `EGLSurface` while keeping the `EGLContext`, compiled shaders, and textures alive
 * across rotation and fold/unfold. No touch interactions are attached per v1.0 scope.
 *
 * Display-ID synchronization (API 30–36):
 * - Initial pre-attach setup on a newly created Activity/View falls back once to
 *   `context.display` only before this View has attached or reported a non-null `view.display`.
 * - Once attached or after observing an authoritative `view.display`, `context.display` is never
 *   used as a fallback, and temporary `view.display == null` during detach/migration preserves
 *   the last valid display ID.
 * - Live non-recreating transitions are observed via documented discrete Android callbacks (no
 *   per-frame polling): [View.OnAttachStateChangeListener] (attach/reattach),
 *   [LifecycleResumeEffect] (pause/resume), [DisplayManager.DisplayListener] on the main looper
 *   (display hotplug/unplug and foldable panel-state changes),
 *   [ViewTreeObserver.OnWindowFocusChangeListener] (focus-changing multi-display / desktop-mode
 *   window moves), [OnConfigurationChangedProvider] (non-recreating Activity configuration
 *   changes), and `AndroidExternalSurface` (`onSurface` / `surface.onChanged` when surface
 *   dimensions or format change).
 * - Platform limitation: Android SDK API 30–36 exposes no public `onMovedToDisplay` callback on
 *   `Activity`, `View`, or `SurfaceHolder` (`ViewRootImpl.onMovedToDisplay` is `@hide`). If a
 *   window moves between two already-active displays with identical `Configuration`, identical
 *   surface dimensions/format, unchanged attach state, unchanged `RESUMED` state, unchanged
 *   display topology/state, and unchanged window focus, no platform callback fires at the moment
 *   of the move; display ID will synchronize on the next discrete focus, lifecycle, attach,
 *   surface, or display-topology event.
 */
@Composable
fun PreviewSurface(
    renderer: StudioRenderer,
    onResumeChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onDisplayChanged: ((Int) -> Unit)? = null,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val currentOnDisplayChanged by rememberUpdatedState(onDisplayChanged)
    val displaySync = remember(view, context) {
        PreviewSurfaceDisplaySync(
            readViewDisplayId = { runCatching { view.display?.displayId }.getOrNull() },
            onDisplayChanged = { displayId -> currentOnDisplayChanged?.invoke(displayId) },
            readInitialContextDisplayId = { runCatching { context.display.displayId }.getOrNull() },
        )
    }

    DisposableEffect(view, context, displaySync) {
        displaySync.onStart(isViewAttached = view.isAttachedToWindow)

        var registeredVto: ViewTreeObserver? = null
        val focusListener = ViewTreeObserver.OnWindowFocusChangeListener {
            displaySync.onWindowFocusChanged()
        }
        fun unregisterFocusListener() {
            registeredVto?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListener)
            val currentVto = view.viewTreeObserver
            if (currentVto !== registeredVto && currentVto.isAlive) {
                currentVto.removeOnWindowFocusChangeListener(focusListener)
            }
            registeredVto = null
        }
        fun registerFocusListener() {
            unregisterFocusListener()
            val vto = view.viewTreeObserver
            if (vto.isAlive) {
                vto.addOnWindowFocusChangeListener(focusListener)
                registeredVto = vto
            }
        }
        registerFocusListener()

        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                registerFocusListener()
                displaySync.onViewAttached()
            }

            override fun onViewDetachedFromWindow(v: View) {
                unregisterFocusListener()
                displaySync.onViewDetached()
            }
        }
        view.addOnAttachStateChangeListener(attachListener)

        val displayManager = runCatching {
            context.getSystemService(DisplayManager::class.java)
        }.getOrNull()
        val displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                displaySync.onDisplayTopologyEvent()
            }

            override fun onDisplayRemoved(displayId: Int) {
                displaySync.onDisplayTopologyEvent()
            }

            override fun onDisplayChanged(displayId: Int) {
                displaySync.onDisplayTopologyEvent()
            }
        }
        val displayListenerRegistered = if (displayManager != null) {
            runCatching {
                displayManager.registerDisplayListener(
                    displayListener,
                    Handler(Looper.getMainLooper()),
                )
                true
            }.getOrDefault(false)
        } else {
            false
        }

        val configProvider = context.findOnConfigurationChangedProvider()
        val configListener = Consumer<Configuration> {
            displaySync.onConfigurationChanged()
        }
        configProvider?.addOnConfigurationChangedListener(configListener)

        onDispose {
            displaySync.dispose()
            configProvider?.removeOnConfigurationChangedListener(configListener)
            if (displayListenerRegistered && displayManager != null) {
                try {
                    displayManager.unregisterDisplayListener(displayListener)
                } catch (_: Throwable) {
                    // Best-effort cleanup.
                }
            }
            view.removeOnAttachStateChangeListener(attachListener)
            unregisterFocusListener()
        }
    }

    val currentDisplaySync by rememberUpdatedState(displaySync)

    LifecycleResumeEffect(displaySync, onResumeChanged) {
        displaySync.onResume(onResumeChanged)
        onPauseOrDispose {
            onResumeChanged(false)
        }
    }

    AndroidExternalSurface(
        modifier = modifier,
        isOpaque = true,
    ) {
        onSurface { surface, width, height ->
            currentDisplaySync.onSurfaceCreated {
                renderer.attachSurface(surface, width, height)
            }
            surface.onChanged { newWidth, newHeight ->
                currentDisplaySync.onSurfaceChanged {
                    renderer.resize(newWidth, newHeight)
                }
            }
            surface.onDestroyed {
                renderer.detachSurfaceBlocking()
            }
        }
    }
}

private tailrec fun Context.findOnConfigurationChangedProvider(): OnConfigurationChangedProvider? =
    when (this) {
        is OnConfigurationChangedProvider -> this
        is ContextWrapper -> baseContext?.findOnConfigurationChangedProvider()
        else -> null
    }

/**
 * Stateful, lifecycle-ordered display-ID synchronization controller for [PreviewSurface].
 *
 * State invariants:
 * - On initial start before this View has ever attached or reported an authoritative display ID,
 *   [readInitialContextDisplayId] may seed the initial display ID once (for newly created or
 *   recreated Activities).
 * - Once this View has observed an authoritative non-null `view.display` or has attached/detached,
 *   [readInitialContextDisplayId] is never used again, preventing a detached View from overwriting
 *   the active display ID with a stale `context.display`.
 * - A temporary `view.display == null` never overwrites the last valid display ID.
 * - After [dispose], all subsequent callbacks are ignored.
 * - Always propagates an available `view.display` ID strictly before opening the render gate,
 *   attaching a surface, or resizing an existing surface.
 */
internal class PreviewSurfaceDisplaySync(
    private val readViewDisplayId: () -> Int?,
    private val onDisplayChanged: (Int) -> Unit,
    private val readInitialContextDisplayId: () -> Int? = { null },
) {
    private var hasObservedAuthoritativeViewDisplay: Boolean = false
    private var hasAttachedOrDetached: Boolean = false
    private var isDisposed: Boolean = false

    fun onStart(isViewAttached: Boolean) {
        if (isDisposed) return
        val viewDisplayId = readViewDisplayId()
        if (viewDisplayId != null) {
            hasObservedAuthoritativeViewDisplay = true
            hasAttachedOrDetached = true
            onDisplayChanged(viewDisplayId)
            return
        }
        if (isViewAttached) {
            hasAttachedOrDetached = true
            return
        }
        if (!hasObservedAuthoritativeViewDisplay && !hasAttachedOrDetached) {
            val initialContextDisplayId = readInitialContextDisplayId()
            if (initialContextDisplayId != null) {
                onDisplayChanged(initialContextDisplayId)
            }
        }
    }

    fun syncFromViewDisplay() {
        if (isDisposed) return
        val viewDisplayId = readViewDisplayId() ?: return
        hasObservedAuthoritativeViewDisplay = true
        onDisplayChanged(viewDisplayId)
    }

    fun onViewAttached() {
        if (isDisposed) return
        hasAttachedOrDetached = true
        syncFromViewDisplay()
    }

    fun onViewDetached() {
        if (isDisposed) return
        hasAttachedOrDetached = true
    }

    fun onDisplayTopologyEvent() {
        syncFromViewDisplay()
    }

    fun onWindowFocusChanged() {
        syncFromViewDisplay()
    }

    fun onConfigurationChanged() {
        syncFromViewDisplay()
    }

    fun onResume(onResumeChanged: (Boolean) -> Unit) {
        syncFromViewDisplay()
        onResumeChanged(true)
    }

    fun onSurfaceCreated(attachSurface: () -> Unit) {
        syncFromViewDisplay()
        attachSurface()
    }

    fun onSurfaceChanged(resizeSurface: () -> Unit) {
        syncFromViewDisplay()
        resizeSurface()
    }

    fun dispose() {
        isDisposed = true
    }
}
