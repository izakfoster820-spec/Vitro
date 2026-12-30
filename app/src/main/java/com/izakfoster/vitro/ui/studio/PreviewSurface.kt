package com.izakfoster.vitro.ui.studio

import android.view.View
import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.LifecycleResumeEffect

/**
 * Full-bleed SurfaceView-backed GL preview surface (`AndroidExternalSurface`) hosting
 * the `StudioViewModel`'s private [StudioRenderer] (`RenderThread`) (§3.1, §5.1).
 *
 * Surface destruction calls `detachSurfaceBlocking()`, tearing down only the window
 * `EGLSurface` while keeping the `EGLContext`, compiled shaders, and textures alive
 * across rotation and fold/unfold. No touch interactions are attached per v1.0 scope.
 */
@Composable
fun PreviewSurface(
    renderer: StudioRenderer,
    onResumeChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onDisplayChanged: ((Int) -> Unit)? = null,
) {
    val view = LocalView.current
    val currentOnDisplayChanged by rememberUpdatedState(onDisplayChanged)
    val displaySync = remember(view) {
        PreviewSurfaceDisplaySync(
            readViewDisplayId = { runCatching { view.display?.displayId }.getOrNull() },
            onDisplayChanged = { displayId -> currentOnDisplayChanged?.invoke(displayId) },
        )
    }

    DisposableEffect(view, displaySync) {
        if (view.isAttachedToWindow) {
            displaySync.onViewAttached()
        }
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                displaySync.onViewAttached()
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        }
        view.addOnAttachStateChangeListener(attachListener)
        onDispose {
            view.removeOnAttachStateChangeListener(attachListener)
        }
    }

    LifecycleResumeEffect(view, onResumeChanged) {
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
            displaySync.onSurfaceCreated {
                renderer.attachSurface(surface, width, height)
            }
            surface.onChanged { newWidth, newHeight ->
                displaySync.onSurfaceChanged {
                    renderer.resize(newWidth, newHeight)
                }
            }
            surface.onDestroyed {
                renderer.detachSurfaceBlocking()
            }
        }
    }
}

/**
 * Resolves the authoritative display ID for Studio. Prefers the attached [View]'s display ID
 * whenever available, never falls back to a potentially stale [Context.getDisplay] once the view
 * is already attached, and returns `null` when unavailable so a valid non-default display ID is
 * never overwritten by an arbitrary default.
 */
internal fun resolveAuthoritativeDisplayId(
    attachedViewDisplayId: Int?,
    isViewAttached: Boolean,
    contextDisplayId: Int?,
): Int? {
    if (attachedViewDisplayId != null) return attachedViewDisplayId
    if (isViewAttached) return null
    return contextDisplayId
}

/**
 * Lifecycle-ordered display-ID synchronization helper for [PreviewSurface]. Always propagates the
 * attached view's current display ID before opening the render gate, attaching a surface, or
 * resizing an existing surface.
 */
internal class PreviewSurfaceDisplaySync(
    private val readViewDisplayId: () -> Int?,
    private val onDisplayChanged: (Int) -> Unit,
) {
    fun syncDisplayId() {
        val displayId = readViewDisplayId()
        if (displayId != null) {
            onDisplayChanged(displayId)
        }
    }

    fun onViewAttached() {
        syncDisplayId()
    }

    fun onResume(onResumeChanged: (Boolean) -> Unit) {
        syncDisplayId()
        onResumeChanged(true)
    }

    fun onSurfaceCreated(attachSurface: () -> Unit) {
        syncDisplayId()
        attachSurface()
    }

    fun onSurfaceChanged(resizeSurface: () -> Unit) {
        syncDisplayId()
        resizeSurface()
    }
}
