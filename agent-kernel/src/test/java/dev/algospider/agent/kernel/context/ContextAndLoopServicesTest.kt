package dev.algospider.agent.kernel.context

import com.google.common.truth.Truth.assertThat
import dev.algospider.agent.kernel.fs.FileObservationTracker
import dev.algospider.agent.kernel.services.LoopDetectionService
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ContextAndLoopServicesTest {
    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun `history hardening repairs dangling tool calls and enforces role alternation`() {
        val raw =
            listOf(
                HistoryTurn(
                    role = TurnRole.MODEL,
                    parts = listOf(HistoryPart.FunctionCall("c1", "read_file", """{"file_path":"a.kt"}""")),
                )
            )
        val repaired = HistoryHardening.repairInterruptedHistory(raw)
        val hardened = HistoryHardening.hardenHistory(repaired)
        assertThat(hardened.first().role).isEqualTo(TurnRole.USER)
        assertThat(
                hardened.any {
                    it.parts.any { p -> p is HistoryPart.FunctionCall && !p.thoughtSignature.isNullOrBlank() }
                }
            )
            .isTrue()
        assertThat(hardened.any { it.parts.any { p -> p is HistoryPart.FunctionResponse && p.id == "c1" } }).isTrue()
    }

    @Test
    fun `tool output masking offloads huge older responses while sparing read_file and recent turns`() {
        val maskDir = tempFolder.newFolder("masked")
        val service = ToolOutputMaskingService(maskDir, minCharThresholdToMask = 200, protectRecentUserTurns = 1)
        val hugeShell = (1..80).joinToString("\n") { "log line $it with verbose payload text" }
        val turns =
            listOf(
                HistoryTurn(
                    role = TurnRole.USER,
                    parts = listOf(HistoryPart.Text("step 1")),
                    isUserTurnBoundary = true,
                ),
                HistoryTurn(
                    role = TurnRole.MODEL,
                    parts = listOf(HistoryPart.FunctionCall("s1", "run_shell_command", "{}")),
                ),
                HistoryTurn(
                    role = TurnRole.USER,
                    parts = listOf(HistoryPart.FunctionResponse("s1", "run_shell_command", hugeShell)),
                ),
                HistoryTurn(
                    role = TurnRole.USER,
                    parts = listOf(HistoryPart.Text("step 2")),
                    isUserTurnBoundary = true,
                ),
                HistoryTurn(
                    role = TurnRole.MODEL,
                    parts = listOf(HistoryPart.FunctionCall("s2", "run_shell_command", "{}")),
                ),
                HistoryTurn(
                    role = TurnRole.USER,
                    parts = listOf(HistoryPart.FunctionResponse("s2", "run_shell_command", hugeShell)),
                ),
            )

        val masked = service.maskIfNeeded(turns, modelId = "gemini-2.5-pro")
        assertThat(masked.maskedCount).isEqualTo(1)
        val firstResp = masked.turns[2].parts.first() as HistoryPart.FunctionResponse
        assertThat(firstResp.maskedOutputPath).isNotNull()
        assertThat(File(firstResp.maskedOutputPath!!).exists()).isTrue()
        val recentResp = masked.turns[5].parts.first() as HistoryPart.FunctionResponse
        assertThat(recentResp.maskedOutputPath).isNull()
    }

    @Test
    fun `context archive stores and retrieves dropped earlier turns`() {
        val archiveFile = File(tempFolder.newFolder("arch"), "session.jsonl")
        val archive = ContextArchive(archiveFile)
        archive.appendTurns(
            listOf(
                HistoryTurn(
                    role = TurnRole.USER,
                    parts = listOf(HistoryPart.Text("Implement OAuth PKCE flow")),
                    topicTitle = "OAuth",
                ),
                HistoryTurn(
                    role = TurnRole.MODEL,
                    parts = listOf(HistoryPart.Text("Created AuthClient.kt")),
                    topicTitle = "OAuth",
                ),
            )
        )
        val found = archive.readEarlier(query = "OAuth")
        assertThat(found).contains("AuthClient.kt")
        assertThat(found).contains("PKCE")
    }

    @Test
    fun `loop detection catches 2-step tool cycles and repeated identical errors and repetitive prose while ignoring fenced code`() {
        val loopService = LoopDetectionService()
        repeat(4) {
            assertThat(loopService.recordToolCallAndCheck("grep_search", """{"pattern":"x"}""").detected).isFalse()
            assertThat(loopService.recordToolCallAndCheck("read_file", """{"file_path":"A.kt"}""").detected).isFalse()
        }
        assertThat(loopService.recordToolCallAndCheck("grep_search", """{"pattern":"x"}""").detected).isFalse()
        val hit = loopService.recordToolCallAndCheck("read_file", """{"file_path":"A.kt"}""")
        assertThat(hit.detected).isTrue()
        assertThat(hit.loopType).isEqualTo(LoopDetectionService.LoopType.TOOL_CALL_LOOP)

        loopService.resetForNewUserTurn()
        val codeBlock = "```\n" + "val x = 1\n".repeat(40) + "```\n"
        assertThat(loopService.recordStreamTextDeltaAndCheck(codeBlock).detected).isFalse()

        val proseChant = "I am going to retry fixing the configuration now. ".repeat(14)
        assertThat(loopService.recordStreamTextDeltaAndCheck(proseChant).detected).isTrue()
    }

    @Test
    fun `canonical loop detection catches reordered JSON keys while exempting successful polling and transparent bookkeeping`() {
        val loopService = LoopDetectionService()
        assertThat(loopService.recordToolCallAndCheck("grep_search", """{"a":1,"b":2}""").detected).isFalse()
        // Bookkeeping tools interleaved between identical calls must not reset consecutive repeat detection
        assertThat(loopService.recordToolCallAndCheck("write_todos", """{"todos":[]}""").detected).isFalse()
        assertThat(loopService.recordToolCallAndCheck("grep_search", """{"b":2,"a":1}""").detected).isFalse()
        assertThat(loopService.recordToolCallAndCheck("update_focus", """{"focus":"searching"}""").detected).isFalse()
        val third = loopService.recordToolCallAndCheck("grep_search", """{"a":1, "b":2}""")
        assertThat(third.detected).isTrue()
        assertThat(third.recoverable).isTrue()

        // read_terminal success resets the consecutive chain cleanly
        assertThat(loopService.recordToolCallAndCheck("read_terminal", """{"lines":50}""", isError = false).detected)
            .isFalse()
        assertThat(loopService.recordToolCallAndCheck("grep_search", """{"a":1,"b":2}""").detected).isFalse()
    }

    @Test
    fun `file observation tracker blocks unseen edits and stale external writes`() {
        val ws = tempFolder.newFolder("obs_ws")
        val target = File(ws, "Main.kt").apply { writeText("val x = 1\n") }
        val tracker = FileObservationTracker()

        assertThat(tracker.verifyCanEdit(target)).contains("read_file")
        assertThat(tracker.verifyCanWrite(target)).contains("read it first")

        tracker.recordObserved(target)
        assertThat(tracker.verifyCanEdit(target)).isNull()

        target.writeText("val x = 2 // external change\n")
        assertThat(tracker.verifyCanEdit(target)).contains("Stale file conflict")
    }

    @Test
    fun `tool output spill service writes lossless spill file and builds bounded excerpt`() {
        val spillDir = tempFolder.newFolder("spills")
        val service = ToolOutputSpillService(spillDir, thresholdChars = 120, headChars = 40, tailChars = 30)
        val payload = (1..20).joinToString("\n") { "line-$it-abcdef" }
        val res = service.maybeSpill("call_1", "run_shell_command", payload)

        val spilled = res.spilledFile
        assertThat(spilled).isNotNull()
        assertThat(spilled!!.exists()).isTrue()
        assertThat(spilled.readText()).isEqualTo(payload)
        assertThat(res.modelText).contains("Full lossless output saved to")
        assertThat(res.modelText).startsWith(payload.take(40))
        assertThat(res.modelText).endsWith(payload.takeLast(30))
    }
}
