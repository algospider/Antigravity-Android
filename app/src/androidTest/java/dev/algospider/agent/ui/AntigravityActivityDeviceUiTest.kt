package dev.algospider.agent.ui

import android.Manifest
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.rule.GrantPermissionRule
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckResult.AccessibilityCheckResultType
import com.google.android.apps.common.testing.accessibility.framework.integrations.espresso.AccessibilityValidator
import dev.algospider.agent.AntigravityActivity
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 34)
class AntigravityActivityDeviceUiTest {
    private val permissionRule: GrantPermissionRule =
        if (Build.VERSION.SDK_INT >= 36) {
            GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS, "android.permission.ACCESS_LOCAL_NETWORK")
        } else {
            GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)
        }

    private val activityRule = createAndroidComposeRule<AntigravityActivity>()

    @get:Rule val ruleChain: RuleChain = RuleChain.outerRule(permissionRule).around(activityRule)

    @Before
    fun enableStrictAccessibilityChecks() {
        val validator =
            AccessibilityValidator()
                .setRunChecksFromRootView(true)
                .setThrowExceptionFor(AccessibilityCheckResultType.ERROR)
        activityRule.enableAccessibilityChecks(validator)
    }

    private fun waitForComposeReady() {
        activityRule.waitUntil(timeoutMillis = 10_000L) {
            runCatching {
                    activityRule.onAllNodesWithContentDescription("Close Guide").fetchSemanticsNodes().isNotEmpty() ||
                        activityRule
                            .onAllNodesWithContentDescription("Studio Configuration")
                            .fetchSemanticsNodes()
                            .isNotEmpty()
                }
                .getOrDefault(false)
        }
        activityRule.waitForIdle()
    }

    @Test
    fun mainNavigation_setupGuideAndSettingsExposeKiloAndFreeServicesSafely() {
        waitForComposeReady()
        // Dismiss initial Setup Guide if shown so both guide & main studio screen are checked cleanly
        if (activityRule.onAllNodesWithContentDescription("Close Guide").fetchSemanticsNodes().isNotEmpty()) {
            activityRule.onRoot().tryPerformAccessibilityChecks()
            activityRule.onNodeWithContentDescription("Close Guide").performClick()
            activityRule.waitForIdle()
        }
        // Verify primary composer and navigation tabs render without accessibility errors
        activityRule.onRoot().tryPerformAccessibilityChecks()
        activityRule.onAllNodes(hasSetTextAction()).onFirst().assertIsDisplayed()

        // Navigate primary tabs safely (without mutating persisted user data)
        activityRule.onNodeWithText("Code & Git").performClick()
        activityRule.onNodeWithText("Artifacts").performClick()
        activityRule.onNodeWithText("Browser").performClick()
        activityRule.onNodeWithText("Mission").performClick()

        // Open Settings -> check Kilo Gateway keyless & free-tier presets are selectable in UI
        activityRule.onNodeWithContentDescription("Studio Configuration").performClick()
        activityRule.onNodeWithText("Antigravity Studio Settings").assertIsDisplayed()
        activityRule.onAllNodesWithText("Kilo Gateway", substring = true).onFirst().assertIsDisplayed()
        activityRule.onAllNodesWithText("SambaNova", substring = true).onFirst().performClick()
        activityRule.onAllNodesWithText("Z.AI Free", substring = true).onFirst().performClick()
        activityRule.onAllNodesWithText("Kilo Gateway", substring = true).onFirst().performClick()
        activityRule.onNodeWithContentDescription("Close Settings").performClick()

        // Open Setup Guide -> step to AI Model -> confirm Kilo guide & keyless instructions render
        activityRule.onNodeWithContentDescription("Setup & Beginner Guide").performClick()
        activityRule.onAllNodesWithText("3. AI", substring = true).onFirst().performClick()
        activityRule.onAllNodesWithText("Kilo Gateway", substring = true).onFirst().assertIsDisplayed()
        activityRule.onNodeWithContentDescription("Close Guide").performClick()
    }

    @Test
    fun desktopAgentHud_checkpoints_slashCommands_and_settingsInspectorsWorkCleanly() {
        waitForComposeReady()
        if (activityRule.onAllNodesWithContentDescription("Close Guide").fetchSemanticsNodes().isNotEmpty()) {
            activityRule.onNodeWithContentDescription("Close Guide").performClick()
            activityRule.waitForIdle()
        }

        // Context HUD pill opens Context, Cache & Environment dialog
        activityRule.onAllNodesWithText("Ctx ", substring = true).onFirst().performClick()
        activityRule.onNodeWithText("Context, Cache & Environment").assertIsDisplayed()
        activityRule.onRoot().tryPerformAccessibilityChecks()
        activityRule.onNodeWithText("Close").performClick()

        // Snapshots badge opens Workspace Snapshots dialog
        activityRule.onAllNodesWithText("Snapshots (", substring = true).onFirst().performClick()
        activityRule.onAllNodesWithText("Workspace Snapshots", substring = true).onFirst().assertIsDisplayed()
        activityRule.onRoot().tryPerformAccessibilityChecks()
        activityRule.onNodeWithText("Close").performClick()

        // Composer `/` opens workflows & built-in commands with single leading slash (never `//plan`)
        val composer = activityRule.onAllNodes(hasSetTextAction()).onFirst()
        composer.performClick()
        composer.performTextInput("/")
        activityRule.onAllNodesWithText("/plan —", substring = true).onFirst().assertIsDisplayed()
        assert(activityRule.onAllNodesWithText("//plan", substring = true).fetchSemanticsNodes().isEmpty()) {
            "Slash menu must never render double slashes like //plan"
        }
        composer.performTextReplacement("/ver")
        activityRule.onAllNodesWithText("/verify —", substring = true).onFirst().assertIsDisplayed()
        composer.performTextClearance()

        // Settings -> Agent & Workspace expose Fast Summarizer, Native Execution Rules, Simulator, Hooks & REM UI
        activityRule.onNodeWithContentDescription("Studio Configuration").performClick()
        activityRule.onNodeWithText("Agent").performClick()
        activityRule.onNodeWithText("Fast Compaction / Summarizer Model").performScrollTo().assertIsDisplayed()
        activityRule
            .onNodeWithText("Native Execution Rules (.agent/rules/default.rules)")
            .performScrollTo()
            .assertIsDisplayed()
        activityRule.onNodeWithText("Command Policy Simulator (live draft)").performScrollTo().assertIsDisplayed()
        activityRule.onRoot().tryPerformAccessibilityChecks()

        activityRule.onNodeWithText("Workspace").performClick()
        activityRule
            .onAllNodesWithText("Lifecycle Hooks (.agent/hooks.json", substring = true)
            .onFirst()
            .performScrollTo()
            .assertIsDisplayed()
        activityRule
            .onAllNodesWithText("REM Episodic Experience Memory", substring = true)
            .onFirst()
            .performScrollTo()
            .assertIsDisplayed()
        activityRule.onRoot().tryPerformAccessibilityChecks()

        activityRule.onNodeWithText("System").performClick()
        activityRule.onNodeWithText("Color Palette").performScrollTo().assertIsDisplayed()
        activityRule.onNodeWithText("Graphite Iris").performScrollTo().assertIsDisplayed()
        activityRule.onNodeWithText("Aurora Jade").performScrollTo().assertIsDisplayed()
        activityRule.onNodeWithText("Research Browser & Search Engines").performScrollTo().assertIsDisplayed()
        activityRule.onRoot().tryPerformAccessibilityChecks()
        activityRule.onNodeWithContentDescription("Close Settings").performClick()

        // Code & Git tab exposes native nucleo Fuzzy Files & ripgrep Grep Content search modes + modular editor
        activityRule.onNodeWithText("Code & Git").performClick()
        activityRule.onNodeWithText("Fuzzy Files").assertIsDisplayed()
        activityRule.onNodeWithText("Grep Content").assertIsDisplayed()
        activityRule.onRoot().tryPerformAccessibilityChecks()

        // Browser tab exposes Search Engine strip, Omnibox, Reader View, and Research Home
        activityRule.onNodeWithText("Browser").performClick()
        activityRule.onNodeWithText("All (RRF)").assertIsDisplayed()
        activityRule.onNodeWithText("DuckDuckGo").assertIsDisplayed()
        activityRule.onNodeWithText("Agent Research Browser").assertIsDisplayed()
        activityRule.onRoot().tryPerformAccessibilityChecks()
        activityRule.onNodeWithText("Mission").performClick()
    }
}
