package com.izakfoster.vitro.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.izakfoster.vitro.core.Clock
import com.izakfoster.vitro.core.SystemClock
import com.izakfoster.vitro.core.VitroActions
import com.izakfoster.vitro.core.VitroPaths
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes

enum class ConfigScope {
    ACTIVE,
    SETTINGS,
}

data class ConfigReloadEvent(
    val active: ActiveConfig?,
    val settings: VitroSettings,
    val activeChanged: Boolean,
    val settingsChanged: Boolean,
)

interface ConfigSyncScheduler {
    fun schedule(delayMs: Long, task: Runnable)
    fun cancel()
}

internal data class FileStamp(
    val exists: Boolean,
    val lastModifiedMs: Long,
    val lengthBytes: Long,
    val fileKey: Any?,
)

/**
 * Pure JVM revision-gating, deduplication, and debounce coordinator for [ConfigSync] (§5.3).
 *
 * Lock ordering invariant: `dispatchLock` -> `signalLock` (never reversed).
 * [onSignal] only acquires `signalLock` so callers such as `FileObserver`'s thread never block
 * on disk I/O or reload callbacks.
 */
class ConfigSyncCoordinator(
    private val paths: VitroPaths,
    private val activeConfigStore: ActiveConfigStore,
    private val settingsStore: SettingsStore,
    private val scheduler: ConfigSyncScheduler,
    private val clock: Clock = SystemClock,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    initialActiveRevision: Long = 0L,
    initialSettingsRevision: Long = 0L,
    private val onReload: (ConfigReloadEvent) -> Unit,
) {
    private val signalLock = Any()
    private val dispatchLock = Any()

    // Guarded by signalLock
    private var closed: Boolean = false
    private var pendingActive: Boolean = false
    private var pendingSettings: Boolean = false
    private var flushDeadlineNanos: Long = 0L
    private var appliedActiveRevision: Long = initialActiveRevision.coerceAtLeast(0L)
    private var appliedSettingsRevision: Long = initialSettingsRevision.coerceAtLeast(0L)

    // Guarded by dispatchLock
    private var lastActiveStamp: FileStamp? = null
    private var lastSettingsStamp: FileStamp? = null
    private var lastActive: ActiveConfig? = null
    private var lastSettings: VitroSettings? = null

    private val flushRunnable = Runnable { flushIfDue() }

    init {
        require(debounceMs >= 0L) { "debounceMs must be non-negative: $debounceMs" }
    }

    fun onSignal(scope: ConfigScope, hintedRevision: Long? = null) {
        synchronized(signalLock) {
            if (closed) return
            if (hintedRevision != null && hintedRevision <= appliedRevisionLocked(scope)) {
                return
            }
            when (scope) {
                ConfigScope.ACTIVE -> pendingActive = true
                ConfigScope.SETTINGS -> pendingSettings = true
            }
            flushDeadlineNanos = clock.monotonicNanos() + debounceMs * NANOS_PER_MS
            scheduler.schedule(debounceMs, flushRunnable)
        }
    }

    fun flushIfDue() {
        synchronized(signalLock) {
            if (closed || (!pendingActive && !pendingSettings)) return
            val remainingNs = flushDeadlineNanos - clock.monotonicNanos()
            if (remainingNs > 0L) {
                scheduler.schedule(nanosToCeilMs(remainingNs), flushRunnable)
                return
            }
        }

        synchronized(dispatchLock) {
            val checkActive: Boolean
            val checkSettings: Boolean
            synchronized(signalLock) {
                if (closed || (!pendingActive && !pendingSettings)) return
                val remainingNs = flushDeadlineNanos - clock.monotonicNanos()
                if (remainingNs > 0L) {
                    scheduler.schedule(nanosToCeilMs(remainingNs), flushRunnable)
                    return
                }
                checkActive = pendingActive
                checkSettings = pendingSettings
                pendingActive = false
                pendingSettings = false
            }

            val activeStampBefore = if (checkActive) readFileStamp(paths.activeConfigFile) else null
            val settingsStampBefore = if (checkSettings) readFileStamp(paths.settingsFile) else null
            evaluateAndDispatchLocked(
                checkActive = checkActive,
                checkSettings = checkSettings,
                activeStampBefore = activeStampBefore,
                settingsStampBefore = settingsStampBefore,
            )
        }
    }

    /**
     * Synchronous backstop for gate-open events (§5.3 layer 3).
     *
     * Performs a cheap attribute check (mtime + size + inode fileKey) so unchanged files do not
     * trigger JSON parsing, while catching missed broadcasts immediately with no debounce delay.
     */
    fun checkGateOpen(): Boolean {
        synchronized(dispatchLock) {
            synchronized(signalLock) {
                if (closed) return false
            }

            val activeStamp = readFileStamp(paths.activeConfigFile)
            val settingsStamp = readFileStamp(paths.settingsFile)
            val checkActive = shouldReadForGateOpen(activeStamp, lastActiveStamp)
            val checkSettings = shouldReadForGateOpen(settingsStamp, lastSettingsStamp)

            if (!checkActive && !checkSettings) {
                return false
            }

            return evaluateAndDispatchLocked(
                checkActive = checkActive,
                checkSettings = checkSettings,
                activeStampBefore = activeStamp,
                settingsStampBefore = settingsStamp,
            )
        }
    }

    fun markApplied(activeRevision: Long? = null, settingsRevision: Long? = null) {
        synchronized(signalLock) {
            if (activeRevision != null && activeRevision > appliedActiveRevision) {
                appliedActiveRevision = activeRevision
            }
            if (settingsRevision != null && settingsRevision > appliedSettingsRevision) {
                appliedSettingsRevision = settingsRevision
            }
        }
    }

    fun close() {
        synchronized(signalLock) {
            if (closed) return
            closed = true
            pendingActive = false
            pendingSettings = false
            scheduler.cancel()
        }
    }

    private fun evaluateAndDispatchLocked(
        checkActive: Boolean,
        checkSettings: Boolean,
        activeStampBefore: FileStamp?,
        settingsStampBefore: FileStamp?,
    ): Boolean {
        val diskActive = if (checkActive) activeConfigStore.read() else null
        val diskSettings = if (checkSettings) settingsStore.readOrNull() else null

        val emitActive: Boolean
        val emitSettings: Boolean
        synchronized(signalLock) {
            if (closed) return false
            emitActive = diskActive != null && diskActive.revision > appliedActiveRevision
            emitSettings = diskSettings != null && diskSettings.revision > appliedSettingsRevision
            if (emitActive) {
                appliedActiveRevision = diskActive.revision
            }
            if (emitSettings) {
                appliedSettingsRevision = diskSettings.revision
            }
        }

        if (checkActive) {
            lastActiveStamp = activeStampBefore
            if (emitActive) {
                lastActive = diskActive
            }
        }
        if (checkSettings) {
            lastSettingsStamp = settingsStampBefore
            if (emitSettings) {
                lastSettings = diskSettings
            }
        }

        if (!emitActive && !emitSettings) {
            return false
        }

        val event = ConfigReloadEvent(
            active = if (emitActive) diskActive else (lastActive ?: activeConfigStore.read()),
            settings = if (emitSettings && diskSettings != null) {
                diskSettings
            } else {
                lastSettings ?: settingsStore.read()
            },
            activeChanged = emitActive,
            settingsChanged = emitSettings,
        )
        onReload(event)
        return true
    }

    private fun shouldReadForGateOpen(current: FileStamp, previous: FileStamp?): Boolean {
        if (!current.exists && (previous == null || !previous.exists)) return false
        if (previous != null && current == previous && current.fileKey != null) return false
        return true
    }

    private fun appliedRevisionLocked(scope: ConfigScope): Long = when (scope) {
        ConfigScope.ACTIVE -> appliedActiveRevision
        ConfigScope.SETTINGS -> appliedSettingsRevision
    }

    private fun nanosToCeilMs(nanos: Long): Long {
        return (nanos + NANOS_PER_MS - 1L) / NANOS_PER_MS
    }

    private fun readFileStamp(file: File): FileStamp {
        return try {
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            if (!attrs.isRegularFile) {
                FileStamp(exists = false, lastModifiedMs = 0L, lengthBytes = 0L, fileKey = null)
            } else {
                FileStamp(
                    exists = true,
                    lastModifiedMs = attrs.lastModifiedTime().toMillis(),
                    lengthBytes = attrs.size(),
                    fileKey = attrs.fileKey(),
                )
            }
        } catch (_: NoSuchFileException) {
            FileStamp(exists = false, lastModifiedMs = 0L, lengthBytes = 0L, fileKey = null)
        } catch (_: IOException) {
            FileStamp(exists = false, lastModifiedMs = 0L, lengthBytes = 0L, fileKey = null)
        }
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS: Long = 50L
        private const val NANOS_PER_MS: Long = 1_000_000L
    }
}

/**
 * Three-layer cross-process reload watcher for `:wallpaper` (§5.3):
 * 1. Dynamic `BroadcastReceiver` (`RECEIVER_NOT_EXPORTED`) for [VitroActions.ACTION_RELOAD_CONFIG]
 * 2. API 29+ [FileObserver] (`File` constructor) watching `MOVED_TO` on `filesDir/state/`
 * 3. Synchronous [checkGateOpen] backstop checking file attributes and revisions
 */
class ConfigSync(
    context: Context,
    private val paths: VitroPaths,
    activeConfigStore: ActiveConfigStore,
    settingsStore: SettingsStore,
    handler: Handler = Handler(Looper.getMainLooper()),
    clock: Clock = SystemClock,
    debounceMs: Long = ConfigSyncCoordinator.DEFAULT_DEBOUNCE_MS,
    initialActiveRevision: Long = 0L,
    initialSettingsRevision: Long = 0L,
    onReload: (ConfigReloadEvent) -> Unit,
) : Closeable {
    private val appContext: Context = context.applicationContext ?: context
    private val lifecycleLock = Any()

    private val coordinator = ConfigSyncCoordinator(
        paths = paths,
        activeConfigStore = activeConfigStore,
        settingsStore = settingsStore,
        scheduler = HandlerScheduler(handler),
        clock = clock,
        debounceMs = debounceMs,
        initialActiveRevision = initialActiveRevision,
        initialSettingsRevision = initialSettingsRevision,
        onReload = onReload,
    )

    private var started: Boolean = false
    private var broadcastReceiver: BroadcastReceiver? = null
    // Strong reference retained for the lifetime of ConfigSync so GC cannot stop inotify events.
    private var fileObserver: FileObserver? = null

    fun start() {
        synchronized(lifecycleLock) {
            if (started) return

            val stateDir = paths.stateDir
            if (!stateDir.exists()) {
                stateDir.mkdirs()
            }

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent == null || intent.action != VitroActions.ACTION_RELOAD_CONFIG) return
                    val scope = when (intent.getStringExtra(VitroActions.EXTRA_SCOPE)) {
                        VitroActions.SCOPE_ACTIVE -> ConfigScope.ACTIVE
                        VitroActions.SCOPE_SETTINGS -> ConfigScope.SETTINGS
                        else -> return
                    }
                    val hintedRevision = if (intent.hasExtra(VitroActions.EXTRA_REVISION)) {
                        intent.getLongExtra(VitroActions.EXTRA_REVISION, -1L).takeIf { it >= 0L }
                    } else {
                        null
                    }
                    coordinator.onSignal(scope, hintedRevision)
                }
            }
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(VitroActions.ACTION_RELOAD_CONFIG),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            broadcastReceiver = receiver

            val activeFileName = paths.activeConfigFile.name
            val settingsFileName = paths.settingsFile.name
            val observer = object : FileObserver(stateDir, MOVED_TO) {
                override fun onEvent(event: Int, path: String?) {
                    when (path) {
                        activeFileName -> coordinator.onSignal(ConfigScope.ACTIVE, hintedRevision = null)
                        settingsFileName -> coordinator.onSignal(ConfigScope.SETTINGS, hintedRevision = null)
                    }
                }
            }
            observer.startWatching()
            fileObserver = observer
            started = true
        }
    }

    fun checkGateOpen(): Boolean = coordinator.checkGateOpen()

    fun markApplied(activeRevision: Long? = null, settingsRevision: Long? = null) {
        coordinator.markApplied(activeRevision = activeRevision, settingsRevision = settingsRevision)
    }

    override fun close() {
        synchronized(lifecycleLock) {
            coordinator.close()

            fileObserver?.stopWatching()
            fileObserver = null

            val receiver = broadcastReceiver
            broadcastReceiver = null
            if (receiver != null) {
                try {
                    appContext.unregisterReceiver(receiver)
                } catch (_: IllegalArgumentException) {
                    // Already unregistered by the system or prior teardown.
                }
            }
            started = false
        }
    }

    private class HandlerScheduler(
        private val handler: Handler,
    ) : ConfigSyncScheduler {
        private val lock = Any()
        private var pending: Runnable? = null

        override fun schedule(delayMs: Long, task: Runnable) {
            synchronized(lock) {
                pending?.let { handler.removeCallbacks(it) }
                pending = task
                handler.postDelayed(task, delayMs)
            }
        }

        override fun cancel() {
            synchronized(lock) {
                pending?.let { handler.removeCallbacks(it) }
                pending = null
            }
        }
    }
}
