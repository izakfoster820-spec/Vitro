package com.izakfoster.vitro.ui.studio

import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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
) {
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
