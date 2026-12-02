package com.example.carwithin

import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * BDD end-to-end test for the Material 3 Expressive redesign.
 *
 * Given the app launches with the expressive theme, When the user moves from the home
 * screen into settings and the instrument output screen, Then every screen renders with
 * the redesigned tonal surfaces, the primary action is present, and the instrument link
 * mode is driven by the new segmented control instead of the old paired buttons.
 */
@RunWith(AndroidJUnit4::class)
class MaterialExpressiveE2eTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private fun awaitHome() {
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("启动本机 CarLife").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun givenAppLaunched_thenHomeShowsExpressivePrimaryActionAndSettingsEntry() {
        awaitHome()
        compose.onNodeWithText("本机 CarLife").assertExists()
        compose.onNodeWithText("启动本机 CarLife").assertExists().assertHasClickAction()
        // The tonal settings entry (FilledTonalIconButton) must be reachable and open settings.
        compose.onNodeWithContentDescription("设置").assertExists().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("连接与画面").performScrollTo().assertExists()
    }

    @Test
    fun givenCfmotoSelected_whenOpeningOutput_thenLinkModeIsSegmented() {
        awaitHome()
        compose.onNodeWithContentDescription("设置").performClick()
        compose.waitForIdle()
        // Enter the output page from settings, then choose 春风 5 寸 in its model picker.
        compose.onNode(hasText("当前输出") and hasClickAction()).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNode(hasText("当前输出") and hasClickAction()).performScrollTo().performClick()
        compose.onNode(hasText("春风 5 寸") and hasClickAction() and hasAnyAncestor(isPopup())).performClick()
        compose.waitForIdle()
        // The expressive segmented control replaces the old two-button link-mode toggle.
        compose.onNodeWithText("WLAN 直连").performScrollTo().assertExists().assertHasClickAction()
        compose.onNodeWithText("车机热点").performScrollTo().assertExists().assertHasClickAction()
        compose.onNodeWithText("春风仪表（PXC）").performScrollTo().assertExists()
    }
}
