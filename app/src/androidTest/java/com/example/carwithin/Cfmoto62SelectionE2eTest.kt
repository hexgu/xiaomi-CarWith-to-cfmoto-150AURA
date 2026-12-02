package com.example.carwithin

import android.content.Context
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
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
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * BDD end-to-end test for choosing the 春风 6.2 寸（150AURA）dashboard.
 *
 * Regression under test: selecting 150AURA rendered a very long canvas-size detail
 * ("1200×544（赛600超宽满屏）") that stole the row width and squeezed the
 * "CarLife 画布尺寸" label into a per-character wrap ("CarLif / e 画布 / 尺寸"),
 * making the settings text layout look broken on a 400×890 dp phone (Xiaomi 14).
 *
 * Given the app is on the home screen,
 * When 春风 6.2 寸（150AURA） is chosen in 当前输出,
 * Then the settings page shows the model with an un-squeezed, single-line
 * canvas-size label, the output page shows the PXC section and the segmented
 * link-mode control, and the choice is persisted as CFMOTO_62.
 */
@RunWith(AndroidJUnit4::class)
class Cfmoto62SelectionE2eTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val prefs get() = InstrumentationRegistry.getInstrumentation().targetContext
        .getSharedPreferences("projection", Context.MODE_PRIVATE)

    private fun awaitHome() {
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("启动本机 CarLife").fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Drives 设置 → 当前输出 → 春风 6.2 寸（150AURA）; ends on the 仪表投屏 page. */
    private fun selectCfmoto62() {
        awaitHome()
        compose.onNodeWithContentDescription("设置").performClick()
        compose.waitForIdle()
        compose.onNode(hasText("当前输出") and hasClickAction()).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNode(hasText("当前输出") and hasClickAction()).performScrollTo().performClick()
        compose.onNode(hasText("春风 6.2 寸（150AURA）") and hasClickAction() and hasAnyAncestor(isPopup()))
            .performClick()
        compose.waitForIdle()
    }

    @Test
    fun givenCfmoto62Selected_thenSettingsTextLayoutIsNotSqueezed() {
        selectCfmoto62()
        // Back from 仪表投屏 to 设置, where the canvas-size row lives.
        compose.onNodeWithContentDescription("返回").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("春风 6.2 寸（150AURA）").performScrollTo().assertExists()

        // The row is clickable, so read the actual text node from the unmerged tree.
        val label = compose.onNodeWithText("CarLife 画布尺寸", useUnmergedTree = true).performScrollTo()
        label.assertExists()
        val bounds = label.getUnclippedBoundsInRoot()
        val labelWidth = bounds.right - bounds.left
        val labelHeight = bounds.bottom - bounds.top
        assertTrue(
            "画布尺寸标签被右侧长文案挤压（宽度=$labelWidth）",
            labelWidth >= 100.dp,
        )
        assertTrue(
            "画布尺寸标签换行过多（高度=$labelHeight）",
            labelHeight <= 40.dp,
        )
        // The full canvas preset must stay readable instead of being crushed.
        compose.onNodeWithText("1200×544（赛600超宽满屏）").performScrollTo().assertExists()

        assertEquals("CFMOTO_62", prefs.getString("model", null))
    }

    @Test
    fun givenCfmoto62Selected_thenOutputShowsPxcSectionAndSegmentedLinkMode() {
        selectCfmoto62()
        compose.onNodeWithText("春风仪表（PXC）").performScrollTo().assertExists()
        compose.onNodeWithText(
            "春风 5 寸 800×386 · 25 FPS；6.2 寸 1024×516 · 30 FPS。实际发送尺寸与帧率由仪表协商。"
        ).performScrollTo().assertExists()
        compose.onNodeWithText("WLAN 直连").performScrollTo().assertExists().assertHasClickAction()
        compose.onNodeWithText("车机热点").performScrollTo().assertExists().assertHasClickAction()
    }

    @Test
    fun givenCfmoto62Selected_thenChoicePersists() {
        selectCfmoto62()
        compose.waitForIdle()
        assertEquals("CFMOTO_62", prefs.getString("model", null))
    }
}
