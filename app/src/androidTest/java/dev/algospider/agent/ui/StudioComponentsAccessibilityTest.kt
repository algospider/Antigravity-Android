package dev.algospider.agent.ui

import android.graphics.Rect
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckResult.AccessibilityCheckResultType
import com.google.android.apps.common.testing.accessibility.framework.integrations.espresso.AccessibilityValidator
import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.DockPanel
import dev.algospider.agent.StudioDestination
import dev.algospider.agent.config.StudioThemeMode
import dev.algospider.agent.kernel.AgentMode
import dev.algospider.agent.kernel.TimelineEntry
import dev.algospider.agent.kernel.ToolStepStatus
import dev.algospider.agent.ui.components.StudioTopBar
import dev.algospider.agent.ui.mission.ActivityRunGroupCard
import dev.algospider.agent.ui.mission.TimelineBlockItem
import dev.algospider.agent.ui.mission.groupTimelineEntries
import dev.algospider.agent.ui.theme.AntigravityTheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 34)
class StudioComponentsAccessibilityTest {
    @get:Rule val composeRule = createComposeRule()

    @Before
    fun configureAccessibilityValidator() {
        val validator =
            AccessibilityValidator()
                .setRunChecksFromRootView(true)
                .setThrowExceptionFor(AccessibilityCheckResultType.ERROR)
        composeRule.enableAccessibilityChecks(validator)
    }

    @Test
    fun topBar_mobileWithBadges_passesAccessibilityChecksAndCallbacks() {
        var openedControl = false
        var openedGuide = false
        var openedSettings = false
        var selectedDest: StudioDestination? = null

        var rootView: View? = null

        composeRule.setContent {
            rootView = LocalView.current
            AntigravityTheme(themeMode = StudioThemeMode.DARK) {
                Box(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
                    StudioTopBar(
                        workspaceName = "antigravity-studio",
                        missionTitle = "Kilo Keyless Audit",
                        missionStatus = "Ready",
                        isRunning = false,
                        needsYouCount = 1,
                        terminalTabCount = 1,
                        artifactCount = 2,
                        changesCount = 3,
                        browserIsAgentActive = false,
                        isDesktopLayout = false,
                        activeDestination = StudioDestination.MISSION,
                        desktopDockPanel = DockPanel.CODE_AND_GIT,
                        showDesktopDock = true,
                        runningMissionsCount = 1,
                        onOpenMissionControl = { openedControl = true },
                        onSelectDestination = { selectedDest = it },
                        onSelectDesktopDock = {},
                        onToggleDesktopDock = {},
                        onOpenSetupGuide = { openedGuide = true },
                        onOpenSettings = { openedSettings = true },
                    )
                }
            }
        }

        // Wait for any OS window reveal transition scale to settle before accessibility bounds check.
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.runOnUiThread {
                val view = rootView ?: return@runOnUiThread false
                if (!view.hasWindowFocus() || view.width <= 0) return@runOnUiThread false
                val rect = Rect()
                view.createAccessibilityNodeInfo().getBoundsInScreen(rect)
                rect.left <= 0 && rect.width() >= view.width
            }
        }

        composeRule.onNodeWithText("antigravity-studio").assertIsDisplayed()
        composeRule.onNodeWithText("1 running").assertIsDisplayed()
        composeRule.onNodeWithText("1 Needs you").assertIsDisplayed()
        composeRule.onRoot().tryPerformAccessibilityChecks()

        composeRule.onNodeWithContentDescription("Mission Control").performClick()
        composeRule.onNodeWithContentDescription("Setup & Beginner Guide").performClick()
        composeRule.onNodeWithContentDescription("Studio Configuration").performClick()
        composeRule.onNodeWithText("Terminal").performClick()

        assertThat(openedControl).isTrue()
        assertThat(openedGuide).isTrue()
        assertThat(openedSettings).isTrue()
        assertThat(selectedDest).isEqualTo(StudioDestination.TERMINAL)
    }

    @Test
    fun timelineBlocks_collapseThinkingAndToolOutputsByDefault_andExpandOnTapWithA11y() {
        val grouped =
            groupTimelineEntries(
                listOf(
                    TimelineEntry.PromptEntry(
                        id = "p1",
                        turnIndex = 0,
                        mode = AgentMode.AUTONOMOUS,
                        text = "Inspect layout and run tests",
                    ),
                    TimelineEntry.ReasoningEntry(
                        id = "r1",
                        text = "Hidden internal chain of thought line",
                        isStreaming = true,
                        elapsedMs = 420L,
                    ),
                    TimelineEntry.ToolStepEntry(
                        id = "t1",
                        toolCallId = "c1",
                        toolName = "read_file",
                        category = "read",
                        summary = "Read App.kt",
                        inputJson = """{"file_path":"App.kt"}""",
                        status = ToolStepStatus.COMPLETED,
                        outputText = "line 1 secret body\nline 2 secret body\nline 3 secret body",
                        durationMs = 80L,
                    ),
                    TimelineEntry.NarrativeEntry(id = "n1", markdown = "Completed the inspection cleanly."),
                )
            )
        assertThat(grouped).hasSize(3)
        val activityGroup = grouped[1] as dev.algospider.agent.ui.mission.TimelineDisplayItem.ActivityGroup

        var rootView: View? = null
        composeRule.setContent {
            rootView = LocalView.current
            AntigravityTheme(themeMode = StudioThemeMode.DARK) {
                androidx.compose.foundation.layout.Column(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
                    TimelineBlockItem(
                        entry = (grouped[0] as dev.algospider.agent.ui.mission.TimelineDisplayItem.Single).entry,
                        workspaceRootPath = "",
                        onRunInTerminal = {},
                        onOpenFileInEditor = {},
                        onOpenArtifact = {},
                        onExecuteArtifact = {},
                    )
                    ActivityRunGroupCard(
                        group = activityGroup,
                        workspaceRootPath = "",
                        onRunInTerminal = {},
                        onOpenFileInEditor = {},
                        onOpenArtifact = {},
                        onExecuteArtifact = {},
                        onOpenRewindFork = {},
                        onOpenGitWorkbench = {},
                    )
                    TimelineBlockItem(
                        entry = (grouped[2] as dev.algospider.agent.ui.mission.TimelineDisplayItem.Single).entry,
                        workspaceRootPath = "",
                        onRunInTerminal = {},
                        onOpenFileInEditor = {},
                        onOpenArtifact = {},
                        onExecuteArtifact = {},
                    )
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.runOnUiThread {
                val view = rootView ?: return@runOnUiThread false
                view.hasWindowFocus() && view.width > 0
            }
        }

        // Neither internal thought body nor tool output body is expanded by default!
        composeRule.onNodeWithText("Hidden internal chain of thought line").assertDoesNotExist()
        composeRule.onNodeWithText("line 1 secret body", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Completed the inspection cleanly.").assertIsDisplayed()
        composeRule.onRoot().tryPerformAccessibilityChecks()

        // Tap group to expand step list — individual child thoughts & tool outputs STILL remain collapsed until tapped!
        composeRule.onNodeWithText("Working · 1 tool · 1 thought", substring = true).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Hidden internal chain of thought line").assertDoesNotExist()
        composeRule.onNodeWithText("line 1 secret body", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Read App.kt").assertIsDisplayed()

        // Tap individual tool step to reveal its output
        composeRule.onNodeWithText("Read App.kt").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("line 1 secret body", substring = true).assertIsDisplayed()
        composeRule.onRoot().tryPerformAccessibilityChecks()
    }
}
