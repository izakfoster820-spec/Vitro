package com.izakfoster.vitro.wallpaper

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.service.wallpaper.WallpaperService
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.data.ActiveConfig
import com.izakfoster.vitro.data.ActiveConfigStore
import com.izakfoster.vitro.data.WallpaperState
import com.izakfoster.vitro.data.WallpaperStatus
import com.izakfoster.vitro.data.WallpaperStatusStore
import com.izakfoster.vitro.pkg.PackageStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class WallpaperProcessIsolationTest {

    @Test
    fun wallpaperServiceManifestRegistrationIsIsolated() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val component = ComponentName(context, VitroWallpaperService::class.java)
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getServiceInfo(
                component,
                PackageManager.ComponentInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getServiceInfo(component, PackageManager.GET_META_DATA)
        }

        assertEquals("com.izakfoster.vitro:wallpaper", info.processName)
        assertEquals(Manifest.permission.BIND_WALLPAPER, info.permission)
        assertTrue(info.exported)
        assertFalse(info.directBootAware)
        assertTrue(info.metaData?.containsKey(WallpaperService.SERVICE_META_DATA) == true)
    }

    @Test
    fun crossProcessConfigSyncAndProcessIsolation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val paths = VitroPaths(context.filesDir, context.cacheDir)
        val packageStore = PackageStore(paths)
        val activeStore = ActiveConfigStore.withBroadcast(context, paths)
        val statusStore = WallpaperStatusStore(paths)

        val pkgId = "cross-proc-test"
        val stagingMarkerDir = paths.stagingDir("keep-me-marker")
        val stagingMarkerFile = File(stagingMarkerDir, "probe.txt")

        // Pre-install package before starting :wallpaper and plant a .staging marker.
        val pkgStaging = paths.stagingDir(UUID.randomUUID().toString())
        pkgStaging.mkdirs()
        File(pkgStaging, "manifest.json").writeText(
            """{"schema":1,"id":"$pkgId","name":"Cross Process Test","version":"1.0.0"}""",
            Charsets.UTF_8,
        )
        File(pkgStaging, "scene.frag").writeText(MINIMAL_FRAG, Charsets.UTF_8)
        packageStore.installFromStaging(pkgStaging, id = pkgId, replaceExisting = true)

        stagingMarkerDir.mkdirs()
        stagingMarkerFile.writeText("preserve-in-wallpaper-process", Charsets.UTF_8)

        val replyThread = HandlerThread("SyncTestReplyClient").apply { start() }
        val connectedLatch = CountDownLatch(1)
        val serviceMessengerRef = AtomicReference<Messenger?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                serviceMessengerRef.set(Messenger(service))
                connectedLatch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                serviceMessengerRef.set(null)
            }
        }

        var bound = false
        try {
            val intent = Intent(context, WallpaperProcessSyncTestService::class.java)
            bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            assertTrue("Failed to bind debug :wallpaper test service", bound)
            assertTrue("Timed out waiting for :wallpaper service connection", connectedLatch.await(5, TimeUnit.SECONDS))

            val remoteMessenger = checkNotNull(serviceMessengerRef.get())
            val firstInfo = queryProcessInfo(remoteMessenger, replyThread)
            val remotePid = firstInfo.getInt(WallpaperProcessSyncTestService.KEY_PID)
            val remoteProcessName = firstInfo.getString(WallpaperProcessSyncTestService.KEY_PROCESS_NAME)
            val remoteIsMainProcess = firstInfo.getBoolean(WallpaperProcessSyncTestService.KEY_IS_MAIN_PROCESS)
            val sessionInitialized = firstInfo.getBoolean(WallpaperProcessSyncTestService.KEY_SESSION_INITIALIZED)

            assertNotEquals("Expected :wallpaper service in distinct PID", Process.myPid(), remotePid)
            assertEquals("com.izakfoster.vitro:wallpaper", remoteProcessName)
            assertFalse("isMainProcess must be false in :wallpaper", remoteIsMainProcess)
            assertTrue("WallpaperSession failed to initialize within timeout", sessionInitialized)
            assertTrue(
                "VitroApp must NOT clean .staging entries in :wallpaper",
                stagingMarkerFile.isFile,
            )

            // 1. Write active.json + explicit ACTION_RELOAD_CONFIG broadcast and observe wallpaper_status.json.
            val startWriteMs = System.currentTimeMillis()
            val written = activeStore.write(ActiveConfig(packageId = pkgId))
            val appliedStatus = awaitStatus(statusStore, timeoutMs = 3_000L) { status ->
                status.appliedRevision == written.revision &&
                    status.state == WallpaperState.OK &&
                    status.packageId == pkgId
            }
            val latencyMs = System.currentTimeMillis() - startWriteMs
            Log.i(TAG, "Cross-process active reload applied rev=${written.revision} in ${latencyMs}ms (remotePid=$remotePid)")
            assertNotNull(
                "Timed out waiting for rev=${written.revision} OK status; last=${statusStore.read()}",
                appliedStatus,
            )

            // 2. Clear active config and confirm SAFE_MODE(NO_PACKAGE) without restarting :wallpaper PID.
            val startClearMs = System.currentTimeMillis()
            val cleared = activeStore.clear()
            val clearedStatus = awaitStatus(statusStore, timeoutMs = 3_000L) { status ->
                status.appliedRevision == cleared.revision &&
                    status.state == WallpaperState.SAFE_MODE &&
                    status.reason == WallpaperStatus.REASON_NO_PACKAGE
            }
            val clearLatencyMs = System.currentTimeMillis() - startClearMs
            Log.i(TAG, "Cross-process clear applied rev=${cleared.revision} in ${clearLatencyMs}ms (remotePid=$remotePid)")
            assertNotNull(
                "Timed out waiting for rev=${cleared.revision} SAFE_MODE status; last=${statusStore.read()}",
                clearedStatus,
            )

            val secondInfo = queryProcessInfo(remoteMessenger, replyThread)
            assertEquals(remotePid, secondInfo.getInt(WallpaperProcessSyncTestService.KEY_PID))

            val sharedPrefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
            assertFalse("shared_prefs directory must not exist", sharedPrefsDir.exists())
        } finally {
            if (bound) {
                try {
                    context.unbindService(connection)
                } catch (_: IllegalArgumentException) {
                    // Already unbound.
                }
            }
            replyThread.quitSafely()
            stagingMarkerDir.deleteRecursively()
            packageStore.deletePackage(pkgId)
            paths.activeConfigFile.delete()
            paths.wallpaperStatusFile.delete()
            paths.renderSentinelFile.delete()
        }
    }

    private fun queryProcessInfo(remote: Messenger, replyThread: HandlerThread): Bundle {
        val replyLatch = CountDownLatch(1)
        val replyRef = AtomicReference<Bundle?>()
        val replyHandler = object : Handler(replyThread.looper) {
            override fun handleMessage(msg: Message) {
                if (msg.what == WallpaperProcessSyncTestService.MSG_PROCESS_INFO_REPLY) {
                    replyRef.set(Bundle(msg.data))
                    replyLatch.countDown()
                }
            }
        }
        val request = Message.obtain(null, WallpaperProcessSyncTestService.MSG_GET_PROCESS_INFO).apply {
            replyTo = Messenger(replyHandler)
        }
        remote.send(request)
        assertTrue("Timed out waiting for :wallpaper process info reply", replyLatch.await(5, TimeUnit.SECONDS))
        return checkNotNull(replyRef.get())
    }

    private fun awaitStatus(
        store: WallpaperStatusStore,
        timeoutMs: Long,
        predicate: (WallpaperStatus) -> Boolean,
    ): WallpaperStatus? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() <= deadline) {
            val current = store.read()
            if (current != null && predicate(current)) {
                return current
            }
            Thread.sleep(20L)
        }
        return null
    }

    companion object {
        private const val TAG = "VitroProcIsolationTest"
        private const val MINIMAL_FRAG = """#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;
void main() { fragColor = vec4(vUv, 0.2, 1.0); }
"""
    }
}
