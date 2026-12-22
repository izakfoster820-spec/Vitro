package com.izakfoster.vitro.ui.nav

import androidx.navigation3.runtime.NavKey
import androidx.savedstate.serialization.SavedStateConfiguration
import kotlinx.serialization.Serializable
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic

/**
 * The 3 fixed top-level destinations of Vitro v1.0 (§7).
 * Dialogs and sheets are NOT destinations.
 */
@Serializable
sealed interface VitroDestination : NavKey {

    @Serializable
    data object Library : VitroDestination

    @Serializable
    data class Studio(
        val packageId: String,
        val presetId: String? = null,
    ) : VitroDestination

    @Serializable
    data object Settings : VitroDestination
}

val VitroNavSavedStateConfiguration: SavedStateConfiguration = SavedStateConfiguration {
    serializersModule = SerializersModule {
        polymorphic(NavKey::class) {
            subclass(VitroDestination.Library::class, VitroDestination.Library.serializer())
            subclass(VitroDestination.Studio::class, VitroDestination.Studio.serializer())
            subclass(VitroDestination.Settings::class, VitroDestination.Settings.serializer())
        }
    }
}
