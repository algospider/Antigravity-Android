@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package dev.algospider.agent.kernel.tools

import dev.algospider.agent.kernel.ArtifactRecord
import dev.algospider.agent.kernel.BrowserBridge
import dev.algospider.agent.kernel.McpBridge
import dev.algospider.agent.kernel.ShellBridge
import dev.algospider.agent.kernel.TaskItem
import dev.algospider.agent.kernel.agents.BackgroundSubagentService
import dev.algospider.agent.kernel.bus.AgentEventBus
import dev.algospider.agent.kernel.confirmation.ConfirmationUiDetails
import dev.algospider.agent.kernel.confirmation.MessageBus
import dev.algospider.agent.kernel.context.ContextArchive
import dev.algospider.agent.kernel.context.HistoryPart
import dev.algospider.agent.kernel.context.MemoryContextManager
import dev.algospider.agent.kernel.context.RepoMapService
import dev.algospider.agent.kernel.context.ToolOutputSpillService
import dev.algospider.agent.kernel.fs.CheckpointService
import dev.algospider.agent.kernel.fs.FileObservationTracker
import dev.algospider.agent.kernel.fs.TurnDiffTracker
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyEngine
import dev.algospider.agent.kernel.policy.PolicyEvaluationRequest
import dev.algospider.agent.kernel.policy.ToolKind
import dev.algospider.agent.kernel.services.HookSystem
import dev.algospider.agent.kernel.services.InjectionService
import dev.algospider.agent.kernel.services.TopicState
import dev.algospider.agent.kernel.services.TopicTransition
import dev.algospider.agent.kernel.services.TrackerService
import dev.algospider.agent.kernel.skills.SkillManager
import dev.algospider.agent.llm.models.InputSchema
import dev.algospider.agent.llm.models.Tool
import dev.algospider.agent.llm.models.UIMessagePart
import dev.algospider.agent.workspace.GitEngine
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

data class ToolExecutionResult(
    val llmContent: String,
    val displayMarkdown: String = llmContent,
    val mediaParts: List<HistoryPart.InlineMedia> = emptyList(),
    val isError: Boolean = false,
    val modifiedFiles: List<String> = emptyList(),
    val metadata: Map<String, String> = emptyMap(),
)

data class ToolExecutionContext(
    val missionId: String,
    val workspaceRootProvider: () -> File,
    val plansDir: File,
    val globalConfigDir: File?,
    val shellBridge: ShellBridge,
    val browserBridge: BrowserBridge,
    val gitEngine: GitEngine,
    val mcpBridge: McpBridge,
    val memoryManager: MemoryContextManager,
    val contextArchive: ContextArchive,
    val topicState: TopicState,
    val trackerService: TrackerService,
    val skillManager: SkillManager,
    val policyEngine: PolicyEngine,
    val messageBus: MessageBus,
    val injectionService: InjectionService,
    val hookSystem: HookSystem = HookSystem(),
    val eventBus: AgentEventBus? = null,
    val fileObservationTracker: FileObservationTracker = FileObservationTracker(),
    val spillService: ToolOutputSpillService? = null,
    val repoMapService: RepoMapService? = null,
    val checkpointService: CheckpointService? = null,
    val isSubagent: Boolean = false,
    val worktreesDirProvider: () -> File = { File(plansDir.parentFile, "worktrees/$missionId") },
    val onWorktreeCreated: (dev.algospider.agent.kernel.MissionWorktreeRecord) -> Unit = {},
    val untrustedContextTainted: Boolean = false,
    val onToolOutputChunk: suspend (String) -> Unit = {},
    val onFocusChanged: (String) -> Unit = {},
    val onTodosChanged: (List<TaskItem>) -> Unit = {},
    val onTopicChanged: (TopicTransition) -> Unit = {},
    val onArtifactPublished: (ArtifactRecord) -> Unit = {},
    val onPlanApproved: (String, ApprovalMode) -> Unit = { _, _ -> },
    val onSubagentEvent: suspend (SubagentLiveEvent) -> Unit = {},
    val backgroundSubagentService: BackgroundSubagentService? = null,
    val turnDiffTracker: TurnDiffTracker? = null,
) {
    val modifiedBuildFiles: MutableSet<String> = CopyOnWriteArraySet()
    val untrustedFlags: MutableSet<String> = CopyOnWriteArraySet()
}

data class SubagentLiveEvent(
    val agentName: String,
    val statusText: String,
    val detailText: String = "",
    val isTerminal: Boolean = false,
    val instanceId: String = agentName,
)

interface ToolInvocation {
    val toolName: String
    val displayName: String
    val kind: ToolKind
    val argsJson: String
    val isParallelizable: Boolean
    val waitForPrevious: Boolean

    fun getDisplayTitle(): String

    fun getPolicyRequest(tainted: Boolean = false): PolicyEvaluationRequest

    fun buildConfirmationDetails(correlationId: String): ConfirmationUiDetails? = null

    suspend fun execute(
        modifiedPayload: String? = null,
        targetApprovalMode: ApprovalMode? = null,
        onLiveOutput: suspend (String) -> Unit = {},
    ): ToolExecutionResult
}

interface DeclarativeTool {
    val name: String
    val displayName: String
    val description: String
    val kind: ToolKind
    val isParallelizable: Boolean
        get() = kind in setOf(ToolKind.READ, ToolKind.SEARCH, ToolKind.FETCH, ToolKind.THINK)

    fun schema(): InputSchema?

    fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation
}

/**
 * Maintains registered tools (built-in, dynamic MCP, skill/agent tools), resolves schemas with optional
 * `wait_for_previous` ordering parameter, and prevents subagents from spawning nested subagents cleanly.
 */
class ToolRegistry {
    private val tools = CopyOnWriteArrayList<DeclarativeTool>()
    private val aliases = mutableMapOf<String, String>()

    fun register(tool: DeclarativeTool) {
        tools.removeAll { it.name == tool.name }
        tools.add(tool)
    }

    fun registerAlias(alias: String, canonicalName: String) {
        aliases[alias] = canonicalName
    }

    fun unregister(name: String) {
        tools.removeAll { it.name == name }
    }

    fun getTool(name: String): DeclarativeTool? {
        val canonical = aliases[name] ?: name
        return tools.firstOrNull { it.name == canonical }
    }

    fun getAllToolNames(): List<String> = tools.map { it.name }

    fun getToolsForModel(
        approvalMode: ApprovalMode,
        includeSubagentTool: Boolean = true,
        excludedTools: Set<String> = emptySet(),
    ): List<DeclarativeTool> {
        return tools.filter { tool ->
            if (!includeSubagentTool && tool.name == "delegate_to_agent") return@filter false
            if (tool.name in excludedTools) return@filter false
            if (approvalMode == ApprovalMode.PLAN && tool.name == "enter_plan_mode") return@filter false
            if (approvalMode != ApprovalMode.PLAN && tool.name == "exit_plan_mode") return@filter false
            true
        }
    }

    fun toProviderTools(
        approvalMode: ApprovalMode,
        includeSubagentTool: Boolean = true,
        excludedTools: Set<String> = emptySet(),
    ): List<Tool> {
        return getToolsForModel(approvalMode, includeSubagentTool, excludedTools).map { decl ->
            val baseSchema = decl.schema()
            Tool(
                name = decl.name,
                description = decl.description,
                parameters = { baseSchema },
                needsApproval = false,
                execute = { _: com.google.gson.JsonElement ->
                    listOf(UIMessagePart.Text("Managed by Botix Scheduler"))
                },
            )
        }
    }

    private fun augmentWithWaitForPrevious(schema: InputSchema?): InputSchema? {
        val obj = schema as? InputSchema.Obj ?: return schema
        if ("wait_for_previous" in obj.properties) return obj
        val nextProps = buildJsonObject {
            obj.properties.forEach { (k, v) -> put(k, v) }
            putJsonObject("wait_for_previous") {
                put("type", "boolean")
                put(
                    "description",
                    "Optional: set true to wait for earlier tool calls in the same turn to finish before executing this tool.",
                )
            }
        }
        return obj.copy(properties = nextProps)
    }

    companion object {
        data class ArgsParseResult(val args: JsonObject, val parseError: String? = null)

        private val nonBlankRequiredKeys =
            setOf(
                "command",
                "file_path",
                "path",
                "pattern",
                "query",
                "old_string",
                "patch_text",
                "name",
                "url",
                "plan_filename",
            )

        val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        fun parseArgsObject(rawJson: String): JsonObject = parseArgsResult(rawJson).args

        fun parseArgsResult(rawJson: String): ArgsParseResult {
            val trimmed = rawJson.trim()
            if (trimmed.isBlank()) return ArgsParseResult(buildJsonObject {})
            runCatching {
                return ArgsParseResult(json.parseToJsonElement(trimmed).jsonObject)
            }
            val unfenced = trimmed.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            runCatching {
                return ArgsParseResult(json.parseToJsonElement(unfenced).jsonObject)
            }
            val start = unfenced.indexOf('{')
            val end = unfenced.lastIndexOf('}')
            if (start >= 0 && end > start) {
                runCatching {
                    return ArgsParseResult(json.parseToJsonElement(unfenced.substring(start, end + 1)).jsonObject)
                }
            }
            val errDetail =
                runCatching { json.parseToJsonElement(trimmed).jsonObject }.exceptionOrNull()?.message
                    ?: "Malformed JSON"
            return ArgsParseResult(
                args = buildJsonObject {},
                parseError = "Malformed JSON arguments ($errDetail). Received: ${trimmed.take(240)}",
            )
        }

        fun validateRequiredArgs(tool: DeclarativeTool, args: JsonObject): String? {
            val objSchema = tool.schema() as? InputSchema.Obj ?: return null
            val required = objSchema.required.orEmpty()
            if (required.isEmpty()) return null
            val missing = mutableListOf<String>()
            for (key in required) {
                // Accept common legacy path aliases (`path` for `file_path`/`dir_path`, `query` for `pattern`/`symbol`,
                // etc.)
                val value =
                    args[key]
                        ?: when (key) {
                            "file_path",
                            "dir_path" -> args["path"]
                            "pattern",
                            "symbol" -> args["query"]
                            "prompt" -> args["url"] ?: args["task"]
                            "agent_name" -> args["role"]
                            "patch_text" -> args["patchText"]
                            else -> null
                        }
                if (value == null || value is kotlinx.serialization.json.JsonNull) {
                    missing.add(key)
                } else if (
                    key in nonBlankRequiredKeys && value is JsonPrimitive && value.isString && value.content.isBlank()
                ) {
                    missing.add("$key (must not be blank)")
                }
            }
            if (missing.isEmpty()) return null
            val expectedSummary =
                objSchema.properties.entries.take(8).joinToString(", ") { (k, el) ->
                    val t = (el as? JsonObject)?.get("type")?.let { (it as? JsonPrimitive)?.content } ?: "any"
                    val mark = if (k in required) "*" else ""
                    "$k$mark:$t"
                }
            return buildString {
                append("Invalid arguments for tool '${tool.name}':\n")
                missing.forEach { field -> append("- ").append(field).append(": required and missing\n") }
                if (expectedSummary.isNotBlank()) {
                    append("\nExpected parameters: ").append(expectedSummary).append('\n')
                }
                append("\nArguments provided:\n").append(args.toString().take(300))
                append("\n\nUpdate the arguments and call the tool again.")
            }
        }

        fun JsonObject.str(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

        fun JsonObject.intVal(key: String): Int? = (get(key) as? JsonPrimitive)?.content?.toIntOrNull()

        fun JsonObject.boolVal(key: String): Boolean? = (get(key) as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
    }
}
