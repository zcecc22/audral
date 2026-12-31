package xyz.frentzel.audral

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.frentzel.audral.testing.PHONE

/** The real app with its real objects, as far as the JVM goes. */
@RunWith(RobolectricTestRunner::class)
@Config(application = AudralApplication::class, qualifiers = PHONE)
class MainActivityTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test
    fun `opens empty, and every screen can be reached and left`() {
        rule.waitUntil(5_000) { runCatching { rule.onNodeWithText("Add Folder").assertIsDisplayed() }.isSuccess }
        rule.onNodeWithContentDescription("Downloads").performClick()
        rule.onNodeWithText("Hold a folder on a server to select it, then download it to play without a network.").assertIsDisplayed()
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithContentDescription("Settings").performClick()
        rule.onNodeWithText("Licence").performScrollTo().performClick()
        rule.onNodeWithText("Add Server").performScrollTo().performClick()
        rule.onNodeWithText("Test Connection").assertIsDisplayed()
        rule.activityRule.scenario.recreate()
        rule.onNodeWithText("Test Connection").assertIsDisplayed()
    }

    @Test
    fun `a form that was left opens empty the next time`() {
        rule.waitUntil(5_000) { runCatching { rule.onNodeWithText("Add Server").assertIsDisplayed() }.isSuccess }
        rule.onNodeWithText("Add Server").performClick()
        rule.onNodeWithText("Address").performTextInput("https://old.example.org/")
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithText("Add Server").performClick()
        rule.onNodeWithText("https://old.example.org/").assertDoesNotExist()
    }
}
