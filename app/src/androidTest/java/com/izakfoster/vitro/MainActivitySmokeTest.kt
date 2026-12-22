package com.izakfoster.vitro

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.izakfoster.vitro.core.VitroPaths
import com.izakfoster.vitro.ui.MainActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainActivitySmokeTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Before
    fun setUp() {
        clearAppStorage()
    }

    @After
    fun tearDown() {
        clearAppStorage()
    }

    @Test
    fun launchesMainActivityAndShowsEmptyLibraryStateWithImportAction() {
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.izakfoster.vitro", appContext.packageName)
        composeRule.onNodeWithText(appContext.getString(R.string.library_title)).assertIsDisplayed()
        composeRule
            .onNodeWithText(appContext.getString(R.string.library_empty_message))
            .assertIsDisplayed()
        composeRule.onNodeWithText("Import").assertIsDisplayed()
    }

    private fun clearAppStorage() {
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        val paths = VitroPaths(appContext.filesDir, appContext.cacheDir)
        paths.packagesDir.deleteRecursively()
        paths.presetsDir.deleteRecursively()
        paths.stateDir.deleteRecursively()
        paths.importCacheDir.deleteRecursively()
    }
}
