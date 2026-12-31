@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel.services

import dev.algospider.agent.kernel.context.HistoryPart
import dev.algospider.agent.kernel.context.HistoryTurn
import dev.algospider.agent.llm.core.BaseLlmClient
import dev.algospider.agent.llm.core.MessageRole
import dev.algospider.agent.llm.models.UIMessage
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.llm.providers.Model
import dev.algospider.agent.llm.providers.ProviderSetting
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Three-layer autonomous loop detection and recovery service:
 * 1. Tool-call cycle detection (exact period cycles k=1..5 repeated >= 5 times, plus repeated identical errors >= 3).
 * 2. Streaming text chunk hashing outside markdown code fences, tables, lists, and blockquotes.
 * 3. LLM loop evaluator after 30 turns with iterative recovery prompt injection before hard halt.
 */
class LoopDetectionService(
    private val baseLlmClient: BaseLlmClient? = null,
    private val toolCycleWindow: Int = 5,
    private val maxCycleLength: Int = 5,
    private val contentChunkSize: Int = 50,
    private val contentRepeatThreshold: Int = 10,
    private val llmCheckAfterTurns: Int = 30,
) {
    enum class LoopType {
        TOOL_CALL_LOOP,
        REPEATED_TOOL_ERROR,
        CHANTING_CONTENT_LOOP,
        LLM_COGNITIVE_LOOP,
    }

    data class LoopDetectionResult(
        val detected: Boolean,
        val loopType: LoopType? = null,
        val reason: String = "",
        val recoverable: Boolean = true,
    )

    private val toolSignatureHistory = mutableListOf<String>()
    private val recentToolErrorSignatures = mutableListOf<String>()
    private val recentNonErrorOutputSignatures = mutableListOf<String>()
    private val contentHashCounts = LinkedHashMap<String, MutableList<Int>>()
    private var streamBuffer = StringBuilder()
    private var inMarkdownCodeFence = false
    private var turnsSinceReset = 0
    private var nextLlmCheckTurn = llmCheckAfterTurns
    private var recoveryPromptsIssued = 0
    private var lastConsecutiveSignature = ""
    private var consecutiveSameCount = 0

    private val restartChainOnSuccessTools = setOf("read_terminal", "browser_get_state", "browser_console_logs")

    private val transparentBookkeepingTools =
        setOf(
            "write_todos",
            "update_focus",
            "update_topic",
            "tracker_create_task",
            "tracker_update_task",
            "tracker_list_tasks",
            "checkpoint_save",
        )

    fun resetForNewUserTurn() {
        toolSignatureHistory.clear()
        recentToolErrorSignatures.clear()
        recentNonErrorOutputSignatures.clear()
        resetContentTracking()
        turnsSinceReset = 0
        nextLlmCheckTurn = llmCheckAfterTurns
        recoveryPromptsIssued = 0
        lastConsecutiveSignature = ""
        consecutiveSameCount = 0
    }

    fun resetContentTracking() {
        contentHashCounts.clear()
        streamBuffer.clear()
        inMarkdownCodeFence = false
    }

    fun recordToolCallAndCheck(
        toolName: String,
        canonicalArgsJson: String,
        isError: Boolean = false,
        errorSnippet: String = "",
        outputSnippet: String = errorSnippet,
    ): LoopDetectionResult {
        val canonicalName =
            when (toolName) {
                "update_task_board",
                "update_steps",
                "update_todos" -> "write_todos"
                else -> toolName
            }
        if (!isError && canonicalName in restartChainOnSuccessTools) {
            lastConsecutiveSignature = ""
            consecutiveSameCount = 0
            recentToolErrorSignatures.clear()
            return LoopDetectionResult(detected = false)
        }
        if (!isError && canonicalName in transparentBookkeepingTools) {
            // Interleaved planning/status updates must neither count as loops nor mask genuine consecutive repeats.
            return LoopDetectionResult(detected = false)
        }

        val sortedArgs = canonicalizeJson(canonicalArgsJson)
        val signature = sha256("$canonicalName::$sortedArgs")
        if (signature == lastConsecutiveSignature) {
            consecutiveSameCount++
        } else {
            lastConsecutiveSignature = signature
            consecutiveSameCount = 1
        }
        toolSignatureHistory.add(signature)
        if (toolSignatureHistory.size > 60) {
            toolSignatureHistory.removeAt(0)
        }

        // Layer 1a: Identical repeated tool failure 3 consecutive times -> 1 recovery warning, 4th halts.
        if (isError) {
            recentNonErrorOutputSignatures.clear()
            val errSig = sha256("$toolName::ERR::${errorSnippet.take(160)}")
            recentToolErrorSignatures.add(errSig)
            if (recentToolErrorSignatures.size > 10) recentToolErrorSignatures.removeAt(0)
            if (recentToolErrorSignatures.size >= 3 && recentToolErrorSignatures.takeLast(3).distinct().size == 1) {
                return LoopDetectionResult(
                    detected = true,
                    loopType = LoopType.REPEATED_TOOL_ERROR,
                    reason = "Tool '$toolName' failed 3 times with the exact same error.",
                    recoverable = recoveryPromptsIssued < 1,
                )
            }
        } else {
            recentToolErrorSignatures.clear()
            // Zero-novelty output streak: detect identical stagnant responses on repeated calls.
            if (outputSnippet.isNotBlank()) {
                val outSig = sha256("$canonicalName::OUT::${outputSnippet.trim().take(240)}")
                recentNonErrorOutputSignatures.add(outSig)
                if (recentNonErrorOutputSignatures.size > 10) recentNonErrorOutputSignatures.removeAt(0)
                if (
                    recentNonErrorOutputSignatures.size >= 4 &&
                        recentNonErrorOutputSignatures.takeLast(4).distinct().size == 1
                ) {
                    return LoopDetectionResult(
                        detected = true,
                        loopType = LoopType.TOOL_CALL_LOOP,
                        reason = "Tool '$toolName' returned identical stagnant output 4 consecutive times.",
                        recoverable = recoveryPromptsIssued < 1,
                    )
                }
            }
        }

        // Layer 1b (DSH repeat-tool-reminder): consecutive identical canonical calls (3 = gentle warning, 4th+ = halt).
        if (consecutiveSameCount >= 3) {
            val preview =
                if (sortedArgs.length <= 500) sortedArgs
                else "${sortedArgs.take(500)}… (+${sortedArgs.length - 500} chars)"
            return LoopDetectionResult(
                detected = true,
                loopType = LoopType.TOOL_CALL_LOOP,
                reason =
                    "Repeated identical call to `$toolName` $consecutiveSameCount times in a row (args: $preview).",
                recoverable = consecutiveSameCount < 5 && recoveryPromptsIssued < 1,
            )
        }

        // Layer 1c: Exact periodic tool-call cycle detection k = 2..5 repeated >= 5 times.
        for (k in 1..maxCycleLength) {
            val needed = k * toolCycleWindow
            if (toolSignatureHistory.size < needed) continue
            val tailStart = toolSignatureHistory.size - needed
            var matchesAll = true
            for (rep in 1 until toolCycleWindow) {
                for (offset in 0 until k) {
                    if (
                        toolSignatureHistory[tailStart + offset] != toolSignatureHistory[tailStart + rep * k + offset]
                    ) {
                        matchesAll = false
                        break
                    }
                }
                if (!matchesAll) break
            }
            if (matchesAll) {
                return LoopDetectionResult(
                    detected = true,
                    loopType = LoopType.TOOL_CALL_LOOP,
                    reason =
                        "Detected identical $k-step tool-call cycle repeated $toolCycleWindow times (latest: $toolName).",
                    recoverable = recoveryPromptsIssued < 1,
                )
            }
        }

        return LoopDetectionResult(detected = false)
    }

    /** Layer 2: Incremental streaming chunk hashing excluding structured markdown blocks. */
    fun recordStreamTextDeltaAndCheck(delta: String): LoopDetectionResult {
        if (delta.isEmpty()) return LoopDetectionResult(detected = false)
        streamBuffer.append(delta)
        val text = streamBuffer.toString()

        // Track triple-backtick code fences line-by-line cleanly without misclassifying code repetition.
        val lines = text.lines()
        val eligibleText = buildString {
            var insideFence = false
            for (line in lines) {
                val trimmed = line.trimStart()
                if (trimmed.startsWith("```")) {
                    insideFence = !insideFence
                    continue
                }
                if (insideFence) continue
                val isMarkdownStructure =
                    trimmed.startsWith("|") ||
                        trimmed.startsWith(">") ||
                        trimmed.startsWith("- ") ||
                        trimmed.startsWith("* ") ||
                        trimmed.matches(Regex("""^\d+\.\s+.*""")) ||
                        trimmed.startsWith("#")
                if (!isMarkdownStructure && trimmed.length >= 12) {
                    append(line).append('\n')
                }
            }
        }

        contentHashCounts.clear()
        if (eligibleText.length < contentChunkSize * 2) {
            return LoopDetectionResult(detected = false)
        }

        var idx = 0
        while (idx + contentChunkSize <= eligibleText.length) {
            val chunk = eligibleText.substring(idx, idx + contentChunkSize)
            val hash = sha256(chunk)
            val positions = contentHashCounts.getOrPut(hash) { mutableListOf() }
            if (positions.isEmpty() || idx - positions.last() >= contentChunkSize / 2) {
                positions.add(idx)
                if (
                    positions.size >= contentRepeatThreshold &&
                        (positions.last() - positions.first()) <= contentChunkSize * contentRepeatThreshold * 3
                ) {
                    return LoopDetectionResult(
                        detected = true,
                        loopType = LoopType.CHANTING_CONTENT_LOOP,
                        reason =
                            "Detected repetitive streaming text pattern (${positions.size} repeated 50-char chunks).",
                        recoverable = recoveryPromptsIssued < 1,
                    )
                }
            }
            idx += contentChunkSize / 2
        }
        return LoopDetectionResult(detected = false)
    }

    /** Layer 3: Periodic LLM cognitive loop detector after >= 30 turns. */
    suspend fun onTurnCompletedAndCheckLlm(
        history: List<HistoryTurn>,
        providerSetting: ProviderSetting?,
        model: Model?,
    ): LoopDetectionResult {
        turnsSinceReset++
        if (baseLlmClient == null || providerSetting == null || model == null) {
            return LoopDetectionResult(detected = false)
        }
        if (turnsSinceReset < llmCheckAfterTurns || turnsSinceReset < nextLlmCheckTurn) {
            return LoopDetectionResult(detected = false)
        }

        val recentTranscript = formatRecentTurnsForLoopCheck(history.takeLast(12))
        val prompt =
            """
            Analyze the last several agent turns below and decide whether the agent is stuck in an unproductive cognitive loop (repeating the same hypothesis, failing edit, or circular checks without real forward progress).
            Return strict JSON ONLY:
            {"unproductive_loop_confidence": 0.0, "diagnosis": "short reason"}
            Transcript:
            $recentTranscript
            """
                .trimIndent()

        return try {
            val json =
                baseLlmClient.generateJsonObject(
                    providerSetting = providerSetting,
                    model = model,
                    messages = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(prompt)))),
                    temperature = 0.0f,
                    maxAttempts = 2,
                )
            val confidence = json["unproductive_loop_confidence"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            val diagnosis = json["diagnosis"]?.jsonPrimitive?.content.orEmpty()
            nextLlmCheckTurn =
                turnsSinceReset +
                    when {
                        confidence >= 0.7 -> 3
                        confidence >= 0.4 -> 7
                        else -> 12
                    }
            if (confidence >= 0.9) {
                LoopDetectionResult(
                    detected = true,
                    loopType = LoopType.LLM_COGNITIVE_LOOP,
                    reason = diagnosis.ifBlank { "Cognitive loop detected with confidence $confidence" },
                    recoverable = recoveryPromptsIssued < 1,
                )
            } else {
                LoopDetectionResult(detected = false)
            }
        } catch (_: Throwable) {
            nextLlmCheckTurn = turnsSinceReset + 8
            LoopDetectionResult(detected = false)
        }
    }

    fun consumeRecoveryPrompt(reason: String): String {
        recoveryPromptsIssued++
        return """
            [SYSTEM LOOP RECOVERY NOTICE]
            A potential execution loop was detected: $reason
            Do NOT repeat the exact same tool call, command, or text pattern again.
            Pause, inspect what failed or didn't change, try a materially different strategy, or use `ask_user` / summarize the blocker clearly if you cannot make progress.
            """
            .trimIndent()
    }

    private fun formatRecentTurnsForLoopCheck(turns: List<HistoryTurn>): String = buildString {
        turns.forEachIndexed { idx, t ->
            append('[').append(idx + 1).append(' ').append(t.role.name).append("] ")
            t.parts.forEach { p ->
                when (p) {
                    is HistoryPart.Text -> if (!p.thought) append(p.text.take(260)).append(' ')
                    is HistoryPart.FunctionCall ->
                        append("CALL ").append(p.name).append('(').append(p.argsJson.take(120)).append(") ")
                    is HistoryPart.FunctionResponse ->
                        append("RES ").append(p.name).append(": ").append(p.responseText.take(160)).append(' ')
                    else -> Unit
                }
            }
            append('\n')
        }
    }

    private fun canonicalizeJson(rawJson: String): String {
        val parsed = runCatching { canonicalJsonParser.parseToJsonElement(rawJson.trim()) }.getOrNull()
        return parsed?.let { sortElementKeys(it).toString() } ?: rawJson.trim()
    }

    private fun sortElementKeys(el: JsonElement): JsonElement =
        when (el) {
            is JsonObject -> {
                val sorted = linkedMapOf<String, JsonElement>()
                for (k in el.keys.sorted()) {
                    sorted[k] = sortElementKeys(el.getValue(k))
                }
                JsonObject(sorted)
            }
            is JsonArray -> JsonArray(el.map(::sortElementKeys))
            else -> el
        }

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private val canonicalJsonParser = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
    }
}
