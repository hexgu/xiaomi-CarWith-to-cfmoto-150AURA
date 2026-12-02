package com.example.carwithin

import android.content.Context
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * BDD end-to-end test of the 春风 settings UI on Android.
 *
 * Given the app is open, When the user selects 春风 5 寸 in 当前输出 and turns on 仪表自动启动,
 * Then the 春风 settings render and the choice persists for the next session.
 */
@RunWith(AndroidJUnit4::class)
class CfmotoUiE2eTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val prefs get() = InstrumentationRegistry.getInstrumentation().targetContext
        .getSharedPreferences("projection", Context.MODE_PRIVATE)

    private fun waitForService() {
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("启动本机 CarLife").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun selectingCfmotoFiveRendersSettingsAndPersists() {
        waitForService()
        compose.onNodeWithContentDescription("设置").performClick()
        compose.onNode(hasText("当前输出") and hasClickAction()).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNode(hasText("当前输出") and hasClickAction()).performScrollTo().performClick()
        compose.onNode(hasText("春风 5 寸") and hasClickAction() and hasAnyAncestor(isPopup())).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("春风仪表（PXC）").performScrollTo().assertExists()
        assertEquals("CFMOTO_FIVE", prefs.getString("model", null))
    }

    @Test
    fun enablingCfmotoAutoStartPersists() {
        waitForService()
        compose.onNodeWithContentDescription("设置").performClick()
        compose.onNode(hasText("诊断与实验") and hasClickAction()).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("检测到春风仪表自动启动").performScrollTo().assertExists()
        val before = prefs.getBoolean("cfmoto_auto_start", false)
        compose.onNodeWithContentDescription("春风仪表自动启动开关").performClick()
        compose.waitForIdle()
        assertEquals(!before, prefs.getBoolean("cfmoto_auto_start", false))
    }
}
