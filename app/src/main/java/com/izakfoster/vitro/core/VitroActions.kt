package com.izakfoster.vitro.core

import android.content.Context
import android.content.Intent

/**
 * Internal package-scoped broadcast contract between the UI process and `:wallpaper` (§5.2).
 *
 * All senders call [Intent.setPackage] with the app package name, and all receivers register
 * dynamically with `ContextCompat.RECEIVER_NOT_EXPORTED`.
 */
object VitroActions {
    const val ACTION_RELOAD_CONFIG: String = "com.izakfoster.vitro.action.RELOAD_CONFIG"
    const val ACTION_STATUS_UPDATED: String = "com.izakfoster.vitro.action.STATUS_UPDATED"

    const val EXTRA_SCOPE: String = "com.izakfoster.vitro.extra.SCOPE"
    const val EXTRA_REVISION: String = "com.izakfoster.vitro.extra.REVISION"

    const val SCOPE_ACTIVE: String = "active"
    const val SCOPE_SETTINGS: String = "settings"

    fun reloadConfigIntent(context: Context, scope: String, revision: Long): Intent {
        require(scope == SCOPE_ACTIVE || scope == SCOPE_SETTINGS) {
            "Invalid reload scope: $scope"
        }
        return Intent(ACTION_RELOAD_CONFIG)
            .setPackage(context.packageName)
            .putExtra(EXTRA_SCOPE, scope)
            .putExtra(EXTRA_REVISION, revision)
    }

    fun statusUpdatedIntent(context: Context, revision: Long): Intent {
        return Intent(ACTION_STATUS_UPDATED)
            .setPackage(context.packageName)
            .putExtra(EXTRA_REVISION, revision)
    }

    fun sendReloadConfig(context: Context, scope: String, revision: Long) {
        val appContext = context.applicationContext ?: context
        appContext.sendBroadcast(reloadConfigIntent(appContext, scope, revision))
    }

    fun sendStatusUpdated(context: Context, revision: Long) {
        val appContext = context.applicationContext ?: context
        appContext.sendBroadcast(statusUpdatedIntent(appContext, revision))
    }
}
