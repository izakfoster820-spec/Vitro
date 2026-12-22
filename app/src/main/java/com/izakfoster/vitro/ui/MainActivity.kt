package com.izakfoster.vitro.ui

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.izakfoster.vitro.VitroApp
import com.izakfoster.vitro.ui.library.ImportStager
import com.izakfoster.vitro.ui.library.StagedImportItem
import com.izakfoster.vitro.ui.nav.VitroNavHost
import com.izakfoster.vitro.ui.theme.ObsidianTheme
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/**
 * Single Activity entry point (`launchMode="singleTop"`).
 * Handles external VIEW / SEND / SEND_MULTIPLE intents in both [onCreate] and [onNewIntent],
 * staging URI bytes immediately on an IO coroutine and consuming each intent once.
 */
class MainActivity : ComponentActivity() {

    private val incomingImportChannel = Channel<List<StagedImportItem>>(capacity = Channel.UNLIMITED)
    private val incomingStagedImports = incomingImportChannel.receiveAsFlow()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )

        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
        }

        val appGraph = (application as VitroApp).appGraph
        setContent {
            ObsidianTheme {
                VitroNavHost(
                    appGraph = appGraph,
                    incomingStagedImports = incomingStagedImports,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming == null) return
        val uris = extractImportUris(incoming)
        if (uris.isEmpty()) return

        // Replace stored intent immediately so rotation/recreation never replays the import.
        setIntent(Intent(this, MainActivity::class.java))

        val appGraph = (application as VitroApp).appGraph
        lifecycleScope.launch {
            val staged = ImportStager.stageUris(
                contentResolver = contentResolver,
                uris = uris,
                paths = appGraph.paths,
            )
            if (staged.isNotEmpty()) {
                incomingImportChannel.trySend(staged)
            }
        }
    }

    companion object {
        internal fun extractImportUris(intent: Intent): List<Uri> {
            val action = intent.action ?: return emptyList()
            val found = LinkedHashSet<Uri>()

            when (action) {
                Intent.ACTION_VIEW -> {
                    intent.data?.let(found::add)
                    appendClipDataUris(intent, found)
                }
                Intent.ACTION_SEND -> {
                    IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                        ?.let(found::add)
                    if (found.isEmpty()) {
                        intent.data?.let(found::add)
                    }
                    appendClipDataUris(intent, found)
                }
                Intent.ACTION_SEND_MULTIPLE -> {
                    IntentCompat.getParcelableArrayListExtra(
                        intent,
                        Intent.EXTRA_STREAM,
                        Uri::class.java,
                    )?.forEach(found::add)
                    appendClipDataUris(intent, found)
                }
            }
            return found.toList()
        }

        private fun appendClipDataUris(intent: Intent, out: MutableSet<Uri>) {
            val clipData = intent.clipData ?: return
            for (i in 0 until clipData.itemCount) {
                clipData.getItemAt(i)?.uri?.let(out::add)
            }
        }
    }
}
