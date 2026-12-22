package com.izakfoster.vitro.wallpaper

import com.izakfoster.vitro.data.ActiveConfig
import com.izakfoster.vitro.data.ActiveConfigStore
import com.izakfoster.vitro.data.ConfigReloadEvent
import com.izakfoster.vitro.data.SettingsStore
import com.izakfoster.vitro.data.ValueResolver
import com.izakfoster.vitro.data.VitroSettings
import com.izakfoster.vitro.data.WallpaperState
import com.izakfoster.vitro.data.WallpaperStatus
import com.izakfoster.vitro.data.WallpaperStatusStore
import com.izakfoster.vitro.gl.FrameStats
import com.izakfoster.vitro.gl.RenderConfig
import com.izakfoster.vitro.gl.RenderState
import com.izakfoster.vitro.gl.TierProfile
import com.izakfoster.vitro.pkg.PackageStore
import com.izakfoster.vitro.pkg.model.InstalledPackage
import com.izakfoster.vitro.pkg.model.LoadedPackage
import com.izakfoster.vitro.pkg.model.LoadedTexture
import com.izakfoster.vitro.pkg.model.ParamValue
import com.izakfoster.vitro.pkg.model.PostSpec
import java.io.File
import java.io.IOException

data class DiskPackageSnapshot(
    val installed: InstalledPackage,
    val loaded: LoadedPackage,
)

fun interface PackageSnapshotLoader {
    fun load(packageId: String): DiskPackageSnapshot?
}

/**
 * Loads an installed package's manifest metadata and GLSL source in one pass from [PackageStore].
 * Returns `null` on missing directories or transient I/O errors so callers can apply replace retry.
 */
class PackageStoreSnapshotLoader(
    private val packageStore: PackageStore,
) : PackageSnapshotLoader {
    override fun load(packageId: String): DiskPackageSnapshot? {
        return try {
            val installed = packageStore.getInstalled(packageId) ?: return null
            val fragFile = File(installed.directory, "scene.frag")
            if (!fragFile.isFile) return null
            val fragSource = fragFile.readText(Charsets.UTF_8)
            val textures = installed.manifest.textures.map { spec ->
                LoadedTexture(
                    spec = spec,
                    absolutePath = File(installed.directory, spec.file).absolutePath,
                )
            }
            val loaded = LoadedPackage(
                id = installed.id,
                fragSource = fragSource,
                textures = textures,
                post = installed.manifest.post,
            )
            DiskPackageSnapshot(installed = installed, loaded = loaded)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

/**
 * Caps system wallpaper preview engines at [TierProfile.BALANCED] so concurrent live + preview
 * rendering never pushes both engines into [TierProfile.ULTRA].
 */
fun effectiveTierForEngine(baseTier: TierProfile, isPreview: Boolean): TierProfile {
    return if (isPreview && baseTier == TierProfile.ULTRA) {
        TierProfile.BALANCED
    } else {
        baseTier
    }
}

data class ResolvedWallpaperTarget(
    val dispatchSeq: Long,
    val activeRevision: Long,
    val activePackageId: String?,
    val loadedPackage: LoadedPackage?,
    val installedPackage: InstalledPackage?,
    val paramValues: Map<String, ParamValue>,
    val postOverride: PostSpec?,
    val baseTier: TierProfile,
    val safeModeReason: String?,
) {
    fun toRenderConfig(isPreview: Boolean): RenderConfig = RenderConfig(
        loadedPackage = loadedPackage,
        paramValues = paramValues,
        postOverride = postOverride,
        effectiveTier = effectiveTierForEngine(baseTier, isPreview),
        configRevision = dispatchSeq,
    )
}

/**
 * Pure JVM coordinator encapsulating `:wallpaper` startup sentinel recovery, atomic replace
 * read retry, missing-package Safe fallback, healthy-frame sentinel clearing, and status
 * reporting deduplication (§2.5, §3.8, §5.4).
 *
 * Contains zero Android framework imports so every branch is deterministically unit-tested.
 */
class WallpaperCoordinator(
    private val activeConfigStore: ActiveConfigStore,
    private val settingsStore: SettingsStore,
    private val statusStore: WallpaperStatusStore,
    private val crashSentinel: CrashSentinel,
    private val packageLoader: PackageSnapshotLoader,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val requireEngineForOkStatus: Boolean = true,
) {
    private val lock = Any()

    private var dispatchSeq: Long = 0L
    private var currentTarget: ResolvedWallpaperTarget = ResolvedWallpaperTarget(
        dispatchSeq = 0L,
        activeRevision = 0L,
        activePackageId = null,
        loadedPackage = null,
        installedPackage = null,
        paramValues = emptyMap(),
        postOverride = null,
        baseTier = TierProfile.BALANCED,
        safeModeReason = WallpaperStatus.REASON_NO_PACKAGE,
    )
    private var quarantinedPackageId: String? = null
    private var lastArmedLoadedPackage: LoadedPackage? = null
    private var sentinelArmed: Boolean = false
    private var lastObservedFramesRendered: Long = -1L
    private var lastWrittenStatusKey: StatusKey? = null

    fun currentTarget(): ResolvedWallpaperTarget = synchronized(lock) {
        currentTarget
    }

    fun initialize(): ResolvedWallpaperTarget = synchronized(lock) {
        val crashedSentinel = crashSentinel.checkForCrash()
        val active = activeConfigStore.read()
        val settings = settingsStore.read()

        if (crashedSentinel != null &&
            (active == null || active.packageId.isNullOrBlank() || active.packageId == crashedSentinel.packageId)
        ) {
            quarantinedPackageId = crashedSentinel.packageId
            lastArmedLoadedPackage = null
            sentinelArmed = false
            val target = nextSafeTarget(
                activeRevision = active?.revision ?: crashedSentinel.revision,
                activePackageId = crashedSentinel.packageId,
                baseTier = settings.tier,
                safeModeReason = WallpaperStatus.REASON_CRASHED_ON_LOAD,
            )
            writeStatusDeduped(
                WallpaperStatus(
                    appliedRevision = target.activeRevision,
                    state = WallpaperState.SAFE_MODE,
                    reason = WallpaperStatus.REASON_CRASHED_ON_LOAD,
                    packageId = crashedSentinel.packageId,
                ),
            )
            return@synchronized target
        }

        if (crashedSentinel != null) {
            crashSentinel.clear()
        }

        resolveAndApplyLocked(active = active, settings = settings)
    }

    fun onConfigReload(event: ConfigReloadEvent): ResolvedWallpaperTarget = synchronized(lock) {
        if (event.activeChanged) {
            quarantinedPackageId = null
        }

        val active = event.active
        val activePkgId = active?.packageId
        if (!activePkgId.isNullOrBlank() && activePkgId == quarantinedPackageId) {
            val target = nextSafeTarget(
                activeRevision = active.revision,
                activePackageId = activePkgId,
                baseTier = event.settings.tier,
                safeModeReason = WallpaperStatus.REASON_CRASHED_ON_LOAD,
            )
            writeStatusDeduped(
                WallpaperStatus(
                    appliedRevision = target.activeRevision,
                    state = WallpaperState.SAFE_MODE,
                    reason = WallpaperStatus.REASON_CRASHED_ON_LOAD,
                    packageId = activePkgId,
                ),
            )
            return@synchronized target
        }

        resolveAndApplyLocked(active = active, settings = event.settings)
    }

    fun onEngineFrameStats(stats: FrameStats, isAuthoritative: Boolean) = synchronized(lock) {
        if (!isAuthoritative) return@synchronized

        val target = currentTarget
        val previousFrames = lastObservedFramesRendered
        val advancedFrame = previousFrames >= 0L && stats.framesRendered > previousFrames
        if (stats.appliedConfigRevision >= target.dispatchSeq) {
            lastObservedFramesRendered = stats.framesRendered
        }

        if (sentinelArmed &&
            stats.state == RenderState.OK &&
            stats.appliedConfigRevision >= target.dispatchSeq &&
            target.loadedPackage != null &&
            advancedFrame
        ) {
            if (crashSentinel.onHealthyFrame()) {
                sentinelArmed = false
            }
        }

        if (stats.appliedConfigRevision < target.dispatchSeq && stats.state != RenderState.FAILED) {
            return@synchronized
        }

        if (target.loadedPackage == null && stats.state != RenderState.FAILED) {
            return@synchronized
        }

        val glRenderer = stats.glRenderer.ifBlank { null }
        when (stats.state) {
            RenderState.OK -> {
                writeStatusDeduped(
                    WallpaperStatus(
                        appliedRevision = target.activeRevision,
                        state = WallpaperState.OK,
                        packageId = target.activePackageId,
                        hdrFormat = stats.hdrFormat.label,
                        glRenderer = glRenderer,
                    ),
                )
            }
            RenderState.ERROR -> {
                crashSentinel.clear()
                sentinelArmed = false
                lastArmedLoadedPackage = null
                writeStatusDeduped(
                    WallpaperStatus(
                        appliedRevision = target.activeRevision,
                        state = WallpaperState.ERROR,
                        packageId = target.activePackageId,
                        message = stats.errorMessage,
                        hdrFormat = stats.hdrFormat.label,
                        glRenderer = glRenderer,
                    ),
                )
            }
            RenderState.SAFE_MODE -> {
                crashSentinel.clear()
                sentinelArmed = false
                writeStatusDeduped(
                    WallpaperStatus(
                        appliedRevision = target.activeRevision,
                        state = WallpaperState.SAFE_MODE,
                        reason = stats.errorMessage ?: WallpaperStatus.REASON_TOO_HEAVY,
                        packageId = target.activePackageId,
                        message = stats.errorMessage,
                        hdrFormat = stats.hdrFormat.label,
                        glRenderer = glRenderer,
                    ),
                )
            }
            RenderState.FAILED -> {
                crashSentinel.clear()
                sentinelArmed = false
                writeStatusDeduped(
                    WallpaperStatus(
                        appliedRevision = target.activeRevision,
                        state = WallpaperState.FAILED,
                        packageId = target.activePackageId,
                        message = stats.errorMessage,
                        hdrFormat = stats.hdrFormat.label,
                        glRenderer = glRenderer,
                    ),
                )
            }
        }
    }

    private fun resolveAndApplyLocked(
        active: ActiveConfig?,
        settings: VitroSettings,
    ): ResolvedWallpaperTarget {
        val packageId = active?.packageId?.takeIf { it.isNotBlank() }
        if (active == null || packageId == null) {
            crashSentinel.clear()
            lastArmedLoadedPackage = null
            sentinelArmed = false
            val target = nextSafeTarget(
                activeRevision = active?.revision ?: 0L,
                activePackageId = null,
                baseTier = settings.tier,
                safeModeReason = WallpaperStatus.REASON_NO_PACKAGE,
            )
            writeStatusDeduped(
                WallpaperStatus(
                    appliedRevision = target.activeRevision,
                    state = WallpaperState.SAFE_MODE,
                    reason = WallpaperStatus.REASON_NO_PACKAGE,
                ),
            )
            return target
        }

        val snapshot = loadWithRetry(packageId)
        if (snapshot == null) {
            crashSentinel.clear()
            lastArmedLoadedPackage = null
            sentinelArmed = false
            val target = nextSafeTarget(
                activeRevision = active.revision,
                activePackageId = packageId,
                baseTier = settings.tier,
                safeModeReason = WallpaperStatus.REASON_PACKAGE_MISSING,
            )
            writeStatusDeduped(
                WallpaperStatus(
                    appliedRevision = target.activeRevision,
                    state = WallpaperState.SAFE_MODE,
                    reason = WallpaperStatus.REASON_PACKAGE_MISSING,
                    packageId = packageId,
                ),
            )
            return target
        }

        val resolved = ValueResolver.resolve(
            manifest = snapshot.installed.manifest,
            builtInPreset = null,
            overrides = active.values,
            post = active.post,
        )

        if (snapshot.loaded != lastArmedLoadedPackage) {
            crashSentinel.write(snapshot.loaded.id, active.revision)
            lastArmedLoadedPackage = snapshot.loaded
            sentinelArmed = true
        }

        val target = ResolvedWallpaperTarget(
            dispatchSeq = ++dispatchSeq,
            activeRevision = active.revision,
            activePackageId = packageId,
            loadedPackage = snapshot.loaded,
            installedPackage = snapshot.installed,
            paramValues = resolved.params,
            postOverride = resolved.post,
            baseTier = settings.tier,
            safeModeReason = null,
        )
        currentTarget = target
        lastObservedFramesRendered = -1L

        if (!requireEngineForOkStatus) {
            writeStatusDeduped(
                WallpaperStatus(
                    appliedRevision = target.activeRevision,
                    state = WallpaperState.OK,
                    packageId = snapshot.loaded.id,
                ),
            )
        }
        return target
    }

    private fun nextSafeTarget(
        activeRevision: Long,
        activePackageId: String?,
        baseTier: TierProfile,
        safeModeReason: String,
    ): ResolvedWallpaperTarget {
        val target = ResolvedWallpaperTarget(
            dispatchSeq = ++dispatchSeq,
            activeRevision = activeRevision,
            activePackageId = activePackageId,
            loadedPackage = null,
            installedPackage = null,
            paramValues = emptyMap(),
            postOverride = null,
            baseTier = baseTier,
            safeModeReason = safeModeReason,
        )
        currentTarget = target
        lastObservedFramesRendered = -1L
        return target
    }

    private fun loadWithRetry(packageId: String): DiskPackageSnapshot? {
        val first = safeLoadOnce(packageId)
        if (first != null) return first
        try {
            sleeper(REPLACE_RETRY_DELAY_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        return safeLoadOnce(packageId)
    }

    private fun safeLoadOnce(packageId: String): DiskPackageSnapshot? {
        return try {
            packageLoader.load(packageId)
        } catch (_: Exception) {
            null
        }
    }

    private fun writeStatusDeduped(status: WallpaperStatus) {
        val key = StatusKey(
            appliedRevision = status.appliedRevision,
            state = status.state,
            reason = status.reason,
            packageId = status.packageId,
            message = status.message,
            hdrFormat = status.hdrFormat,
            glRenderer = status.glRenderer,
        )
        if (key == lastWrittenStatusKey) return
        lastWrittenStatusKey = key
        statusStore.write(status)
    }

    private data class StatusKey(
        val appliedRevision: Long,
        val state: WallpaperState,
        val reason: String?,
        val packageId: String?,
        val message: String?,
        val hdrFormat: String?,
        val glRenderer: String?,
    )

    companion object {
        const val REPLACE_RETRY_DELAY_MS: Long = 200L
    }
}
