package com.izakfoster.vitro.ui.nav

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner

/**
 * Activity-scoped holder owning one [ViewModelStore] per Navigation 3 back-stack entry
 * without adding extra navigation-viewmodel dependencies.
 *
 * Stores survive configuration changes (rotation, fold/unfold) as long as the key remains
 * on the back stack, and are cleared immediately once the entry is popped so owners like
 * `StudioViewModel` release their `RenderThread`, sensors, and receivers deterministically.
 */
class NavEntryViewModelStoreHolder : ViewModel() {
    private val stores = HashMap<Any, ViewModelStore>()

    fun getOrCreateStore(key: Any): ViewModelStore {
        return stores.getOrPut(key) { ViewModelStore() }
    }

    fun getOrCreateOwner(key: Any): ViewModelStoreOwner {
        val store = getOrCreateStore(key)
        return object : ViewModelStoreOwner {
            override val viewModelStore: ViewModelStore = store
        }
    }

    fun clearStore(key: Any) {
        stores.remove(key)?.clear()
    }

    override fun onCleared() {
        stores.values.forEach { it.clear() }
        stores.clear()
    }
}
