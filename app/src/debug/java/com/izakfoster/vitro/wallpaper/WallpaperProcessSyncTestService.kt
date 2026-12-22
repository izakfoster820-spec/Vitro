package com.izakfoster.vitro.wallpaper

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import com.izakfoster.vitro.VitroApp
import java.util.concurrent.Executors

/**
 * Debug-only unexported bound service declared in `android:process=":wallpaper"` so instrumented
 * tests can verify distinct-PID process isolation and live [ConfigSync] without attempting to bind
 * the system-protected `BIND_WALLPAPER` [VitroWallpaperService].
 *
 * Lives strictly under `app/src/debug/` so zero test-service code enters release builds.
 */
class WallpaperProcessSyncTestService : Service() {

    private val replyExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VitroSyncTestReply").apply { isDaemon = true }
    }
    private var session: WallpaperSession? = null

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (msg.what != MSG_GET_PROCESS_INFO) {
                super.handleMessage(msg)
                return
            }
            val replyTo = msg.replyTo ?: return
            val activeSession = session
            replyExecutor.execute {
                val initialized = activeSession?.awaitInitialized(INIT_WAIT_TIMEOUT_MS) ?: false
                val reply = Message.obtain(null, MSG_PROCESS_INFO_REPLY).apply {
                    data = Bundle().apply {
                        putInt(KEY_PID, Process.myPid())
                        putString(KEY_PROCESS_NAME, Application.getProcessName())
                        putBoolean(KEY_IS_MAIN_PROCESS, (application as VitroApp).isMainProcess)
                        putBoolean(KEY_SESSION_INITIALIZED, initialized)
                    }
                }
                try {
                    replyTo.send(reply)
                } catch (_: Exception) {
                    // Client process may have already disconnected or timed out.
                }
            }
        }
    }

    private val messenger = Messenger(incomingHandler)

    override fun onCreate() {
        super.onCreate()
        val created = WallpaperSession(this, requireEngineForOkStatus = false)
        created.start()
        session = created
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        session?.close()
        session = null
        replyExecutor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val MSG_GET_PROCESS_INFO: Int = 1
        const val MSG_PROCESS_INFO_REPLY: Int = 2

        const val KEY_PID: String = "pid"
        const val KEY_PROCESS_NAME: String = "process_name"
        const val KEY_IS_MAIN_PROCESS: String = "is_main_process"
        const val KEY_SESSION_INITIALIZED: String = "session_initialized"

        private const val INIT_WAIT_TIMEOUT_MS: Long = 2_000L
    }
}
