package dev.algospider.agent.kernel.scheduler

import dev.algospider.agent.kernel.ToolStepStatus
import dev.algospider.agent.kernel.confirmation.ConfirmationDecision
import dev.algospider.agent.kernel.confirmation.ConfirmationOutcome
import dev.algospider.agent.kernel.policy.ToolKind
import dev.algospider.agent.kernel.services.HookDecision
import dev.algospider.agent.kernel.services.HookSystem
import dev.algospider.agent.kernel.tools.ToolExecutionContext
import dev.algospider.agent.kernel.tools.ToolExecutionResult
import dev.algospider.agent.kernel.tools.ToolInvocation
import dev.algospider.agent.kernel.tools.ToolRegistry
import dev.algospider.agent.kernel.tools.truncateWithNotice
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonObject

data class PendingToolCall(
    val callId: String,
    val toolName: String,
    val argsJson: String,
    val parsedArgs: JsonObject,
    val thoughtSignature: String? = null,
    val parseError: String? = null,
)

enum class SchedulerCallStatus {
    VALIDATING,
    AWAITING_APPROVAL,
    EXECUTING,
    SUCCESS,
    ERROR,
    CANCELLED,
}

data class ScheduledToolOutcome(
    val callId: String,
    val toolName: String,
    val displayTitle: String,
    val argsJson: String,
    val status: SchedulerCallStatus,
    val result: ToolExecutionResult,
    val durationMs: Long,
    val thoughtSignature: String? = null,
)

sealed interface SchedulerEvent {
    data class StatusUpdate(
        val callId: String,
        val toolName: String,
        val displayTitle: String,
        val status: ToolStepStatus,
        val summary: String,
        val outputText: String = "",
        val diffPreview: String? = null,
        val durationMs: Long = 0L,
        val isBackground: Boolean = false,
        val argsJson: String = "",
    ) : SchedulerEvent

    data class LiveOutput(val callId: String, val toolName: String, val chunk: String) : SchedulerEvent
}

/**
 * Tool execution scheduler:
 * 1. Resolves each requested tool call into a validated [ToolInvocation].
 * 2. Batches contiguous parallelizable invocations (`isParallelizable && !waitForPrevious`) together while preserving
 *    sequential ordering for edits, shell runs, or explicit `wait_for_previous`.
 * 3. Evaluates policy & user confirmation via [MessageBus], supports payload modification & Plan Mode switch.
 * 4. Runs `BeforeTool` / `AfterTool` hooks and streams live progress updates cleanly.
 */
class Scheduler(
    private val toolRegistry: ToolRegistry,
    private val hookSystem: HookSystem = HookSystem(),
    private val onConfirmationWaitChanged: (Boolean) -> Unit = {},
) {
    private data class PreparedCall(
        val request: PendingToolCall,
        val invocation: ToolInvocation?,
        val validationError: String? = null,
        val repairNote: String? = null,
    )

    suspend fun scheduleAll(
        calls: List<PendingToolCall>,
        context: ToolExecutionContext,
        untrustedTainted: Boolean,
        onEvent: suspend (SchedulerEvent) -> Unit,
    ): List<ScheduledToolOutcome> {
        if (calls.isEmpty()) return emptyList()

        val prepared =
            calls.map { rawReq ->
                val repaired = ToolInputRepairer.repair(rawReq, toolRegistry)
                val req = repaired.call
                val decl = repaired.resolvedTool
                when {
                    decl == null ->
                        PreparedCall(
                            req,
                            null,
                            "Unknown tool '${rawReq.toolName}'. Check declared tool names.",
                            repaired.note,
                        )
                    req.parseError != null ->
                        PreparedCall(
                            req,
                            null,
                            "Invalid arguments for '${req.toolName}': ${req.parseError}",
                            repaired.note,
                        )
                    else -> {
                        val reqErr = ToolRegistry.validateRequiredArgs(decl, req.parsedArgs)
                        if (reqErr != null) {
                            PreparedCall(req, null, reqErr, repaired.note)
                        } else {
                            val inv = runCatching { decl.createInvocation(req.parsedArgs, context) }
                            inv.fold(
                                onSuccess = { PreparedCall(req, it, null, repaired.note) },
                                onFailure = {
                                    PreparedCall(
                                        req,
                                        null,
                                        "Invalid arguments for '${req.toolName}': ${it.message}",
                                        repaired.note,
                                    )
                                },
                            )
                        }
                    }
                }
            }

        // Group contiguous parallelizable calls (stopping batch boundary before non-parallelizable or
        // wait_for_previous=true).
        val batches = mutableListOf<MutableList<PreparedCall>>()
        for (item in prepared) {
            val inv = item.invocation
            val canRunInBatch = inv != null && inv.isParallelizable && !inv.waitForPrevious
            val prevBatch = batches.lastOrNull()
            val prevCanBatch =
                prevBatch?.lastOrNull()?.invocation?.let { it.isParallelizable && !it.waitForPrevious } == true
            if (canRunInBatch && prevBatch != null && prevCanBatch) {
                prevBatch.add(item)
            } else {
                batches.add(mutableListOf(item))
            }
        }

        val outcomes = mutableListOf<ScheduledToolOutcome>()
        for (batch in batches) {
            if (batch.size == 1) {
                outcomes.add(executeSingle(batch.first(), context, untrustedTainted, onEvent))
            } else {
                val parallelResults = coroutineScope {
                    batch.map { item -> async { executeSingle(item, context, untrustedTainted, onEvent) } }.awaitAll()
                }
                outcomes.addAll(parallelResults)
            }
        }
        return outcomes
    }

    private suspend fun executeSingle(
        item: PreparedCall,
        context: ToolExecutionContext,
        untrustedTainted: Boolean,
        onEvent: suspend (SchedulerEvent) -> Unit,
    ): ScheduledToolOutcome {
        val startedAt = System.currentTimeMillis()
        val req = item.request
        val inv = item.invocation
        if (inv == null) {
            val errMsg = item.validationError ?: "Validation failed"
            onEvent(
                SchedulerEvent.StatusUpdate(
                    callId = req.callId,
                    toolName = req.toolName,
                    displayTitle = req.toolName,
                    status = ToolStepStatus.ERROR,
                    summary = errMsg,
                    argsJson = req.argsJson,
                )
            )
            return ScheduledToolOutcome(
                callId = req.callId,
                toolName = req.toolName,
                displayTitle = req.toolName,
                argsJson = req.argsJson,
                status = SchedulerCallStatus.ERROR,
                result = ToolExecutionResult(errMsg, isError = true),
                durationMs = System.currentTimeMillis() - startedAt,
                thoughtSignature = req.thoughtSignature,
            )
        }

        val title = inv.getDisplayTitle()
        val beforeHook = hookSystem.fireBeforeTool(req.toolName, req.argsJson)
        when (beforeHook) {
            is HookDecision.Block -> {
                val text = beforeHook.syntheticOutput ?: "Blocked by hook: ${beforeHook.reason}"
                onEvent(
                    SchedulerEvent.StatusUpdate(
                        callId = req.callId,
                        toolName = req.toolName,
                        displayTitle = title,
                        status = ToolStepStatus.DENIED,
                        summary = text,
                        argsJson = req.argsJson,
                    )
                )
                return ScheduledToolOutcome(
                    callId = req.callId,
                    toolName = req.toolName,
                    displayTitle = title,
                    argsJson = req.argsJson,
                    status = SchedulerCallStatus.CANCELLED,
                    result = ToolExecutionResult(text, isError = beforeHook.syntheticOutput == null),
                    durationMs = System.currentTimeMillis() - startedAt,
                    thoughtSignature = req.thoughtSignature,
                )
            }
            is HookDecision.Stop -> {
                val msg = "Execution stopped by hook: ${beforeHook.reason}"
                onEvent(
                    SchedulerEvent.StatusUpdate(
                        callId = req.callId,
                        toolName = req.toolName,
                        displayTitle = title,
                        status = ToolStepStatus.DENIED,
                        summary = msg,
                        argsJson = req.argsJson,
                    )
                )
                return ScheduledToolOutcome(
                    callId = req.callId,
                    toolName = req.toolName,
                    displayTitle = title,
                    argsJson = req.argsJson,
                    status = SchedulerCallStatus.CANCELLED,
                    result = ToolExecutionResult(msg, isError = true),
                    durationMs = System.currentTimeMillis() - startedAt,
                    thoughtSignature = req.thoughtSignature,
                )
            }
            HookDecision.Continue -> Unit
        }

        onEvent(
            SchedulerEvent.StatusUpdate(
                callId = req.callId,
                toolName = req.toolName,
                displayTitle = title,
                status = ToolStepStatus.AWAITING_APPROVAL,
                summary = "Checking policy...",
                argsJson = req.argsJson,
            )
        )

        val policyRequest = inv.getPolicyRequest(tainted = untrustedTainted)
        onConfirmationWaitChanged(true)
        val decision: ConfirmationDecision =
            try {
                context.messageBus.requestConfirmation(policyRequest) { corrId ->
                    inv.buildConfirmationDetails(corrId)
                        ?: dev.algospider.agent.kernel.confirmation.ConfirmationUiDetails.Info(
                            correlationId = corrId,
                            toolName = req.toolName,
                            title = title,
                            subtitle = policyRequest.argsSummary.take(120),
                            promptMarkdown = "Approve `${req.toolName}`?",
                        )
                }
            } finally {
                onConfirmationWaitChanged(false)
            }

        if (decision.outcome == ConfirmationOutcome.CANCEL) {
            val cancelReason =
                decision.reason?.takeIf { it.isNotBlank() } ?: "User declined or cancelled tool execution."
            onEvent(
                SchedulerEvent.StatusUpdate(
                    callId = req.callId,
                    toolName = req.toolName,
                    displayTitle = title,
                    status = ToolStepStatus.DENIED,
                    summary = cancelReason,
                    argsJson = req.argsJson,
                )
            )
            hookSystem.fireAfterTool(req.toolName, cancelReason, isError = true)
            return ScheduledToolOutcome(
                callId = req.callId,
                toolName = req.toolName,
                displayTitle = title,
                argsJson = req.argsJson,
                status = SchedulerCallStatus.CANCELLED,
                result = ToolExecutionResult("Tool '${req.toolName}' denied/cancelled: $cancelReason", isError = true),
                durationMs = System.currentTimeMillis() - startedAt,
                thoughtSignature = req.thoughtSignature,
            )
        }

        onEvent(
            SchedulerEvent.StatusUpdate(
                callId = req.callId,
                toolName = req.toolName,
                displayTitle = title,
                status = ToolStepStatus.RUNNING,
                summary = "Running $title...",
                argsJson = req.argsJson,
            )
        )

        if (
            (inv.kind == ToolKind.EDIT || inv.kind == ToolKind.DELETE) &&
                policyRequest.filePaths.isNotEmpty() &&
                req.toolName != "checkpoint_restore"
        ) {
            context.checkpointService?.captureAutoBeforeEdit(req.toolName, policyRequest.filePaths, title)
        }

        val execResult =
            runCatching {
                    inv.execute(
                        modifiedPayload = decision.modifiedPayload,
                        targetApprovalMode = decision.targetApprovalMode,
                        onLiveOutput = { chunk -> onEvent(SchedulerEvent.LiveOutput(req.callId, req.toolName, chunk)) },
                    )
                }
                .getOrElse { t ->
                    ToolExecutionResult("Tool execution exception in '${req.toolName}': ${t.message}", isError = true)
                }

        if (!execResult.isError && execResult.modifiedFiles.isNotEmpty()) {
            context.repoMapService?.invalidate()
        }

        val elapsedMs = System.currentTimeMillis() - startedAt
        val finalStatus = if (execResult.isError) SchedulerCallStatus.ERROR else SchedulerCallStatus.SUCCESS
        val uiStatus = if (execResult.isError) ToolStepStatus.ERROR else ToolStepStatus.COMPLETED
        val rawOutput = execResult.llmContent.ifBlank { execResult.displayMarkdown }
        val spillOutcome = context.spillService?.maybeSpill(req.callId, req.toolName, rawOutput)
        val baseModelText = spillOutcome?.modelText ?: rawOutput.truncateWithNotice(48_000)
        val note = item.repairNote?.takeIf { it.isNotBlank() }
        val finalModelText = if (note != null) "$note\n$baseModelText" else baseModelText
        val modelResult =
            if (finalModelText != execResult.llmContent) {
                execResult.copy(llmContent = finalModelText)
            } else {
                execResult
            }
        val diffBlock = execResult.displayMarkdown.takeIf { it != execResult.llmContent && it.isNotBlank() }
        val uiOutput = buildString {
            append(rawOutput.take(12_000))
            spillOutcome?.spilledFile?.let { file ->
                append("\n\n[Full lossless output saved to ").append(file.absolutePath).append("]")
            }
        }
        onEvent(
            SchedulerEvent.StatusUpdate(
                callId = req.callId,
                toolName = req.toolName,
                displayTitle = title,
                status = uiStatus,
                summary = buildToolSummary(title, rawOutput),
                outputText = uiOutput.take(12_000),
                diffPreview = diffBlock,
                durationMs = elapsedMs,
                argsJson = req.argsJson,
            )
        )
        hookSystem.fireAfterTool(req.toolName, modelResult.llmContent, modelResult.isError)

        return ScheduledToolOutcome(
            callId = req.callId,
            toolName = req.toolName,
            displayTitle = title,
            argsJson = req.argsJson,
            status = finalStatus,
            result = modelResult,
            durationMs = elapsedMs,
            thoughtSignature = req.thoughtSignature,
        )
    }

    internal companion object {
        internal fun buildToolSummary(title: String, rawOutput: String): String {
            val candidates =
                rawOutput
                    .lineSequence()
                    .map { it.trim() }
                    .filter { line ->
                        line.isNotEmpty() &&
                            line != "(empty)" &&
                            line != "Output:" &&
                            line != "Error:" &&
                            !line.startsWith("<untrusted_context") &&
                            !line.startsWith("</untrusted_context") &&
                            !line.startsWith("```")
                    }
                    .toList()
            val meaningful =
                candidates.firstOrNull { line ->
                    !line.startsWith("Exit Code:", ignoreCase = true) && !line.startsWith("Command:", ignoreCase = true)
                } ?: candidates.firstOrNull()
            return when {
                meaningful.isNullOrBlank() -> title
                title.isBlank() -> meaningful.take(140)
                meaningful.startsWith(title, ignoreCase = true) -> meaningful.take(140)
                else -> "$title · $meaningful".take(140)
            }
        }
    }
}
