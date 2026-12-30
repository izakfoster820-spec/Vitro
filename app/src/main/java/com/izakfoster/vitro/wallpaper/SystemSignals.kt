package com.izakfoster.vitro.wallpaper

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.view.Display
import androidx.core.content.ContextCompat
import com.izakfoster.vitro.signals.DisplayRotation
import com.izakfoster.vitro.signals.PowerSnapshot
import com.izakfoster.vitro.signals.PowerSource
import java.io.Closeable

/**
 * Service-scoped dynamic broadcast and power-status hub registered once in
 * [VitroWallpaperService.onCreate] and released in [VitroWallpaperService.onDestroy] (§4).
 */
class SystemSignals(
    context: Context,
    private val onScreenOn: (keyguardLocked: Boolean) -> Unit,
    private val onScreenOff: () -> Unit,
    private val onUserPresent: () -> Unit,
    private val onPowerSnapshot: (PowerSnapshot) -> Unit,
) : Closeable {
    private val appContext: Context = context.applicationContext ?: context
    private val powerManager: PowerManager? = appContext.getSystemService(PowerManager::class.java)
    private val keyguardManager: KeyguardManager? = appContext.getSystemService(KeyguardManager::class.java)
    private val displayManager: DisplayManager? = appContext.getSystemService(DisplayManager::class.java)
    private val powerSource = PowerSource(appContext, onPowerSnapshot)
    private val lock = Any()

    private var started: Boolean = false
    private var closed: Boolean = false
    private var screenReceiverRegistered: Boolean = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> onScreenOn(isKeyguardLocked())
                Intent.ACTION_SCREEN_OFF -> onScreenOff()
                Intent.ACTION_USER_PRESENT -> onUserPresent()
            }
        }
    }

    fun start() {
        synchronized(lock) {
            if (started || closed) return
            started = true
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            try {
                ContextCompat.registerReceiver(
                    appContext,
                    screenReceiver,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED,
                )
                screenReceiverRegistered = true
            } catch (_: Throwable) {
                // Best-effort receiver registration.
            }
        }
        powerSource.start()
    }

    /** Gate-transition query only; never call per frame. */
    fun isInteractive(): Boolean = runCatching {
        powerManager?.isInteractive ?: true
    }.getOrDefault(true)

    /** Gate-transition query only; never call per frame. */
    fun isKeyguardLocked(): Boolean = runCatching {
        keyguardManager?.isKeyguardLocked ?: false
    }.getOrDefault(false)

    /** Queries the default display rotation safely from a non-visual Service context. */
    fun currentDisplayRotation(): DisplayRotation = runCatching {
        val rotation = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0
        DisplayRotation.fromSurfaceRotation(rotation)
    }.getOrDefault(DisplayRotation.ROTATION_0)

    /** Creates a lifecycle-safe physical display refresh-rate source backed by [DisplayManager]. */
    fun createDisplayRefreshRateSource(
        displayIdProvider: () -> Int = { Display.DEFAULT_DISPLAY },
    ): com.izakfoster.vitro.gl.DisplayRefreshRateSource =
        com.izakfoster.vitro.gl.AndroidDisplayRefreshRateSource(displayManager, displayIdProvider)

    override fun close() {
        val unregisterScreen: Boolean
        synchronized(lock) {
            if (closed) return
            closed = true
            unregisterScreen = screenReceiverRegistered
            screenReceiverRegistered = false
        }
        if (unregisterScreen) {
            try {
                appContext.unregisterReceiver(screenReceiver)
            } catch (_: Throwable) {
                // Already unregistered or tearing down.
            }
        }
        try {
            powerSource.close()
        } catch (_: Throwable) {
            // Best-effort cleanup.
        }
    }
}
