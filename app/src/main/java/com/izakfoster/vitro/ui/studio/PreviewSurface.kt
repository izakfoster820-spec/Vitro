package com.izakfoster.vitro.ui.studio

import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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

    LifecycleResumeEffect(onResumeChanged) {
        onResumeChanged(true)
        onPauseOrDispose {
            onResumeChanged(false)
        }
    }

    AndroidExternalSurface(
        modifier = modifier,
        isOpaque = true,
    ) {
        onSurface { surface, width, height ->
            val displayId = runCatching { view.display?.displayId }.getOrNull()
            if (displayId != null) {
                currentOnDisplayChanged?.invoke(displayId)
            }
            renderer.attachSurface(surface, width, height)
            surface.onChanged { newWidth, newHeight ->
                renderer.resize(newWidth, newHeight)
            }
            surface.onDestroyed {
                renderer.detachSurfaceBlocking()
            }
        }
    }
}
