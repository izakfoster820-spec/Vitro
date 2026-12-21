package com.izakfoster.vitro

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.izakfoster.vitro.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainActivitySmokeTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun launchesMainActivityAndShowsLibraryPlaceholder() {
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.izakfoster.vitro", appContext.packageName)
        composeRule.onNodeWithText(appContext.getString(R.string.library_title)).assertIsDisplayed()
        composeRule
            .onNodeWithText(appContext.getString(R.string.library_empty_message))
            .assertIsDisplayed()
    }
}
