package dev.algospider.agent.kernel.tools

import dev.algospider.agent.kernel.ArtifactKind
import dev.algospider.agent.kernel.ArtifactRecord
import dev.algospider.agent.kernel.TaskItem
import dev.algospider.agent.kernel.TaskState
import dev.algospider.agent.kernel.confirmation.ConfirmationUiDetails
import dev.algospider.agent.kernel.confirmation.QuestionOption
import dev.algospider.agent.kernel.confirmation.QuestionSpec
import dev.algospider.agent.kernel.policy.ApprovalMode
import dev.algospider.agent.kernel.policy.PolicyEvaluationRequest
import dev.algospider.agent.kernel.policy.ToolKind
import dev.algospider.agent.kernel.services.TrackerStatus
import dev.algospider.agent.kernel.services.TrackerType
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.boolVal
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.intVal
import dev.algospider.agent.kernel.tools.ToolRegistry.Companion.str
import dev.algospider.agent.llm.models.InputSchema
import dev.algospider.agent.workspace.WorkspaceDiscovery
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

class EnterPlanModeTool : DeclarativeTool {
    override val name = "enter_plan_mode"
    override val displayName = "Enter Plan Mode"
    override val kind = ToolKind.THINK
    override val description =
        "Switches to read-only Plan Mode to research, design, and write a markdown implementation plan before editing code."

    override fun schema(): InputSchema = schemaObj {
        strProp("reason", "Short reason explaining why entering Plan Mode.")
    }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val reason = args.str("reason").orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@EnterPlanModeTool.displayName
            override val kind = this@EnterPlanModeTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = "Enter Plan Mode"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                context.plansDir.mkdirs()
                context.policyEngine.enterPlanMode()
                return ToolExecutionResult(
                    "Switched to Plan Mode (${reason.ifBlank { "read-only planning" }}). " +
                        "Write your markdown plan inside `${context.plansDir.absolutePath}/<plan>.md` and call `exit_plan_mode` when ready for approval."
                )
            }
        }
    }
}

class ExitPlanModeTool : DeclarativeTool {
    override val name = "exit_plan_mode"
    override val displayName = "Exit Plan Mode"
    override val kind = ToolKind.COMMUNICATE
    override val description =
        "Presents the finalized markdown plan file from plans directory for user approval and transitions out of Plan Mode to implementation."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("plan_filename")) {
            strProp("plan_filename", "Filename of the finalized plan inside plans directory (e.g. 'feature-x.md').")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val filename = args.str("plan_filename").orEmpty().trim()
        val planFile = File(context.plansDir, File(filename).name)
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@ExitPlanModeTool.displayName
            override val kind = this@ExitPlanModeTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = "Approve Plan: $filename"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override fun buildConfirmationDetails(correlationId: String): ConfirmationUiDetails {
                val content =
                    if (planFile.exists() && planFile.isFile) planFile.readText()
                    else "Plan file `$filename` not found at ${planFile.absolutePath}."
                return ConfirmationUiDetails.PlanApproval(
                    correlationId = correlationId,
                    toolName = name,
                    title = "Review Implementation Plan",
                    subtitle = filename,
                    planFilePath = planFile.absolutePath,
                    planMarkdown = content,
                )
            }

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                if (!planFile.exists() || !planFile.isFile || planFile.readText().isBlank()) {
                    return ToolExecutionResult(
                        "Error: Plan file '${planFile.absolutePath}' does not exist or is empty. Write it with `write_file` before calling `exit_plan_mode`.",
                        isError = true,
                    )
                }
                val content = planFile.readText()
                val nextMode = context.policyEngine.exitPlanMode(targetApprovalMode ?: ApprovalMode.AUTO_EDIT)
                context.onArtifactPublished(
                    ArtifactRecord(
                        id = "plan_${planFile.nameWithoutExtension}",
                        kind = ArtifactKind.IMPLEMENTATION_PLAN,
                        title = "Implementation Plan: ${planFile.name}",
                        markdown = content,
                    )
                )
                context.onPlanApproved(planFile.absolutePath, nextMode)
                return ToolExecutionResult(
                    "Plan approved! Transitioned to ${nextMode.name} mode. Implement the approved plan at `${planFile.absolutePath}`."
                )
            }
        }
    }
}

class WriteTodosTool : DeclarativeTool {
    override val name = "write_todos"
    override val displayName = "Update Todos"
    override val kind = ToolKind.THINK
    override val description =
        "Replaces the structured checklist of current engineering subtasks (`pending`, `in_progress`, `completed`, `cancelled`, `blocked`)."

    override fun schema(): InputSchema =
        InputSchema.Obj(
            properties =
                buildJsonObject {
                    putJsonObject("todos") {
                        put("type", "array")
                        put("description", "Full list of todo subtasks.")
                        putJsonObject("items") {
                            put("type", "object")
                            putJsonObject("properties") {
                                putJsonObject("description") { put("type", "string") }
                                putJsonObject("status") {
                                    put("type", "string")
                                    putJsonArray("enum") {
                                        add(JsonPrimitive("pending"))
                                        add(JsonPrimitive("in_progress"))
                                        add(JsonPrimitive("completed"))
                                        add(JsonPrimitive("cancelled"))
                                        add(JsonPrimitive("blocked"))
                                    }
                                }
                            }
                            putJsonArray("required") {
                                add(JsonPrimitive("description"))
                                add(JsonPrimitive("status"))
                            }
                        }
                    }
                },
            required = listOf("todos"),
        )

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val rawList = (args["todos"] as? JsonArray).orEmpty()
        val parsed =
            rawList.mapIndexedNotNull { idx, elem ->
                val obj = elem as? JsonObject ?: return@mapIndexedNotNull null
                val desc = obj.str("description") ?: obj.str("title") ?: return@mapIndexedNotNull null
                val stateStr = (obj.str("status") ?: obj.str("state") ?: "pending").lowercase()
                val state =
                    when (stateStr) {
                        "in_progress",
                        "active" -> TaskState.IN_PROGRESS
                        "completed",
                        "done" -> TaskState.COMPLETED
                        "blocked",
                        "cancelled" -> TaskState.FAILED
                        else -> TaskState.PENDING
                    }
                TaskItem(id = obj.str("id") ?: "todo_${idx + 1}", title = desc, state = state)
            }

        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@WriteTodosTool.displayName
            override val kind = this@WriteTodosTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Update ${parsed.size} todos"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                context.onTodosChanged(parsed)
                if (parsed.isEmpty()) return ToolExecutionResult("Cleared todo list.")
                val summary =
                    parsed
                        .mapIndexed { idx, item -> "${idx + 1}. [${item.state.name.lowercase()}] ${item.title}" }
                        .joinToString("\n")
                return ToolExecutionResult("Updated todo list:\n$summary")
            }
        }
    }
}

class UpdateTopicTool : DeclarativeTool {
    override val name = "update_topic"
    override val displayName = "Update Topic"
    override val kind = ToolKind.THINK
    override val description =
        "Tracks narrative chapters (`title`, `summary`, `strategic_intent`) cleanly across multi-phase work."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("strategic_intent")) {
            strProp("title", "Optional title when entering a new logical chapter.")
            strProp("summary", "Optional summary of prior chapter work when shifting topics.")
            strProp("strategic_intent", "Required one-sentence statement of immediate tactical goal.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val title = args.str("title")
        val summary = args.str("summary")
        val intent = args.str("strategic_intent").orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@UpdateTopicTool.displayName
            override val kind = this@UpdateTopicTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = false

            override fun getDisplayTitle() = title?.let { "Topic: $it" } ?: "Intent: ${intent.take(48)}"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val (isNew, entry) = context.topicState.update(title, summary, intent)
                context.onTopicChanged(entry)
                val llmMsg =
                    if (isNew) {
                        "Current topic: \"${entry.title}\"\nSummary: ${entry.summary}\nStrategic Intent: ${entry.strategicIntent}"
                    } else {
                        "Strategic Intent: ${entry.strategicIntent}"
                    }
                return ToolExecutionResult(llmMsg)
            }
        }
    }
}

class UpdateFocusTool : DeclarativeTool {
    override val name = "update_focus"
    override val displayName = "Update Focus"
    override val kind = ToolKind.THINK
    override val isParallelizable = true
    override val description =
        "Updates the concise live status label (3-8 words in present participle, e.g. 'Inspecting provider URL normalization' or 'Running module unit tests')."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("focus")) {
            strProp("focus", "Concise present-participle status phrase (3-8 words).")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val focus = args.str("focus")?.trim().orEmpty().take(72)
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@UpdateFocusTool.displayName
            override val kind = this@UpdateFocusTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = focus.ifBlank { "Update focus" }

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                if (focus.isNotBlank()) {
                    context.onFocusChanged(focus)
                }
                return ToolExecutionResult("Focus updated: ${focus.ifBlank { "(empty)" }}")
            }
        }
    }
}

class AskUserTool : DeclarativeTool {
    override val name = "ask_user"
    override val displayName = "Ask User"
    override val kind = ToolKind.COMMUNICATE
    override val description =
        "Presents structured clarifying questions (`choice` with 2-4 options, `text`, or `yesno`) cleanly to the user."

    override fun schema(): InputSchema =
        InputSchema.Obj(
            properties =
                buildJsonObject {
                    putJsonObject("questions") {
                        put("type", "array")
                        put("description", "1-4 questions to present to the user.")
                        putJsonObject("items") {
                            put("type", "object")
                            putJsonObject("properties") {
                                putJsonObject("question") { put("type", "string") }
                                putJsonObject("header") { put("type", "string") }
                                putJsonObject("type") { put("type", "string") }
                                putJsonObject("multiSelect") { put("type", "boolean") }
                                putJsonObject("placeholder") { put("type", "string") }
                                putJsonObject("options") {
                                    put("type", "array")
                                    putJsonObject("items") {
                                        put("type", "object")
                                        putJsonObject("properties") {
                                            putJsonObject("label") { put("type", "string") }
                                            putJsonObject("description") { put("type", "string") }
                                        }
                                    }
                                }
                            }
                            putJsonArray("required") {
                                add(JsonPrimitive("question"))
                                add(JsonPrimitive("header"))
                            }
                        }
                    }
                    strProp("question", "Optional single shorthand question when `questions` is omitted.")
                }
        )

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val rawQuestions = (args["questions"] as? JsonArray).orEmpty()
        val parsedQuestions =
            if (rawQuestions.isNotEmpty()) {
                rawQuestions.mapNotNull { elem ->
                    val o = elem as? JsonObject ?: return@mapNotNull null
                    val opts =
                        (o["options"] as? JsonArray)
                            ?.mapNotNull { opt ->
                                val opObj = opt as? JsonObject ?: return@mapNotNull null
                                QuestionOption(
                                    label = opObj.str("label").orEmpty(),
                                    description = opObj.str("description").orEmpty(),
                                )
                            }
                            .orEmpty()
                    QuestionSpec(
                        question = o.str("question").orEmpty(),
                        header = o.str("header") ?: "Question",
                        type = o.str("type") ?: if (opts.isNotEmpty()) "choice" else "text",
                        options = opts,
                        multiSelect = o.boolVal("multiSelect") ?: false,
                        placeholder = o.str("placeholder"),
                    )
                }
            } else {
                val single = args.str("question").orEmpty().ifBlank { "Please provide your decision." }
                listOf(QuestionSpec(question = single, header = "Clarify", type = "text"))
            }

        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@AskUserTool.displayName
            override val kind = this@AskUserTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = true

            override fun getDisplayTitle() = parsedQuestions.firstOrNull()?.header ?: "Ask user"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override fun buildConfirmationDetails(correlationId: String) =
                ConfirmationUiDetails.AskUser(
                    correlationId = correlationId,
                    toolName = name,
                    title = parsedQuestions.firstOrNull()?.header ?: "Question for you",
                    subtitle = parsedQuestions.firstOrNull()?.question.orEmpty(),
                    questions = parsedQuestions,
                )

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val answer = modifiedPayload?.trim().orEmpty()
                if (answer.isBlank()) {
                    return ToolExecutionResult("User dismissed the prompt without an answer.", isError = true)
                }
                return ToolExecutionResult("User answered:\n$answer")
            }
        }
    }
}

class SaveMemoryTool : DeclarativeTool {
    override val name = "save_memory"
    override val displayName = "Save Memory"
    override val kind = ToolKind.EDIT
    override val description =
        "Persists a durable user preference (`global`), repo convention (`project`), local note (`private`), or structured REM verified experience card (`problem` + `root_cause` + `verified_solution`)."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("fact")) {
            strProp("fact", "Clear, durable fact, preference, or short problem summary to save.")
            strProp("scope", "Tier: 'global', 'project', 'private', or 'experience' (default 'global').")
            strProp("title", "Optional short title for an experience card.")
            strProp("root_cause", "Optional verified root cause (for REM experience card).")
            strProp("verified_solution", "Optional verified fix recipe (for REM experience card).")
            strProp("tags", "Optional comma-separated keywords/tags.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val fact = args.str("fact").orEmpty()
        val scope = args.str("scope") ?: "global"
        val title = args.str("title").orEmpty()
        val rootCause = args.str("root_cause").orEmpty()
        val solution = args.str("verified_solution").orEmpty()
        val tags = args.str("tags")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@SaveMemoryTool.displayName
            override val kind = this@SaveMemoryTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = false

            override fun getDisplayTitle() =
                if (scope.equals("experience", true) || solution.isNotBlank()) "Save experience card"
                else "Save $scope memory"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                if (scope.equals("experience", true) || solution.isNotBlank() || rootCause.isNotBlank()) {
                    val card =
                        context.memoryManager.saveExperienceCard(
                            dev.algospider.agent.kernel.context.ExperienceCard(
                                title = title.ifBlank { fact.take(64) },
                                problem = fact,
                                rootCause = rootCause.ifBlank { "Captured from verified mission execution." },
                                verifiedSolution = solution.ifBlank { fact },
                                tags = tags,
                                verified = true,
                            )
                        )
                    return ToolExecutionResult(
                        "Saved verified experience card `#${card.id}` (**${card.title}**) to experience store."
                    )
                }
                val file = context.memoryManager.saveMemoryFact(fact, scope)
                return ToolExecutionResult("Saved memory to `${file.absolutePath}`.")
            }
        }
    }
}

class ActivateSkillTool : DeclarativeTool {
    override val name = "activate_skill"
    override val displayName = "Activate Skill"
    override val kind = ToolKind.READ
    override val description = "Activates a specialized skill by name and injects its full workflow instructions."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("name")) { strProp("name", "Exact skill name from <available_skills>.") }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val skillName = args.str("name").orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@ActivateSkillTool.displayName
            override val kind = this@ActivateSkillTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Activate skill '$skillName'"

            override fun getPolicyRequest(tainted: Boolean): PolicyEvaluationRequest {
                val skill = context.skillManager.getSkill(skillName)
                val effectiveKind = if (skill?.isBuiltin == true) ToolKind.READ else ToolKind.OTHER
                return PolicyEvaluationRequest(name, effectiveKind)
            }

            override fun buildConfirmationDetails(correlationId: String): ConfirmationUiDetails? {
                val skill = context.skillManager.getSkill(skillName) ?: return null
                if (skill.isBuiltin) return null
                return ConfirmationUiDetails.Info(
                    correlationId = correlationId,
                    toolName = name,
                    title = "Activate Skill: ${skill.name}",
                    subtitle = skill.location,
                    promptMarkdown = "**${skill.name}**\n\n${skill.description}",
                )
            }

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val skill =
                    context.skillManager.getSkill(skillName)
                        ?: return ToolExecutionResult("Unknown skill '$skillName'.", isError = true)
                context.skillManager.markActivated(skill.name)
                val treeNote =
                    if (!skill.isBuiltin) {
                        val dir = File(skill.location).parentFile
                        if (dir != null)
                            "\n\nSkill directory tree:\n${WorkspaceDiscovery.renderFolderStructure(dir, 40)}"
                        else ""
                    } else ""
                return ToolExecutionResult(
                    "<activated_skill name=\"${skill.name}\">\n<instructions>\n${skill.body}\n</instructions>$treeNote\n</activated_skill>"
                )
            }
        }
    }
}

class ReadEarlierTool : DeclarativeTool {
    override val name = "read_earlier"
    override val displayName = "Read Earlier Archive"
    override val kind = ToolKind.READ
    override val description =
        "Retrieves verbatim earlier turns from the mission archive after history compression or pruning."

    override fun schema(): InputSchema = schemaObj {
        strProp("query", "Optional keyword or topic substring to search archived turns.")
        intProp("from_index", "Optional 0-based archived turn index to start from.")
        intProp("limit", "Number of archived entries to return (default 6).")
    }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val query = args.str("query")
        val fromIdx = args.intVal("from_index")
        val limit = args.intVal("limit") ?: 6
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@ReadEarlierTool.displayName
            override val kind = this@ReadEarlierTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Recall earlier turns"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult = ToolExecutionResult(context.contextArchive.readEarlier(query, fromIdx, limit))
        }
    }
}

class TrackerCreateTaskTool : DeclarativeTool {
    override val name = "tracker_create_task"
    override val displayName = "Create Tracker Task"
    override val kind = ToolKind.THINK
    override val description =
        "Creates a persistent dependency-tracked task or epic for complex multi-session workflows."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("title")) {
            strProp("title", "Short task title.")
            strProp("description", "Detailed task scope and verification criteria.")
            strProp("type", "Task type: task, epic, or bug (default task).")
            strProp("parent_id", "Optional parent task id.")
            strArrayProp("dependencies", "Optional blocker task ids.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val title = args.str("title").orEmpty()
        val desc = args.str("description").orEmpty()
        val type =
            when (args.str("type")?.lowercase()) {
                "epic" -> TrackerType.EPIC
                "bug" -> TrackerType.BUG
                else -> TrackerType.TASK
            }
        val parentId = args.str("parent_id")
        val deps = (args["dependencies"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@TrackerCreateTaskTool.displayName
            override val kind = this@TrackerCreateTaskTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Create task: $title"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult =
                runCatching {
                        val created = context.trackerService.createTask(title, desc, type, parentId, deps)
                        ToolExecutionResult("Created tracker task ${created.id}: ${created.title} [${created.status}]")
                    }
                    .getOrElse { ToolExecutionResult("Error: ${it.message}", isError = true) }
        }
    }
}

class TrackerUpdateTaskTool : DeclarativeTool {
    override val name = "tracker_update_task"
    override val displayName = "Update Tracker Task"
    override val kind = ToolKind.THINK
    override val description = "Updates status or details of an existing persistent tracker task."

    override fun schema(): InputSchema =
        schemaObj(required = listOf("task_id")) {
            strProp("task_id", "6-char task id.")
            strProp("status", "pending, in_progress, blocked, completed, or cancelled.")
            strProp("description", "Optional updated description.")
        }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val taskId = args.str("task_id").orEmpty()
        val status = args.str("status")?.let { raw -> TrackerStatus.entries.firstOrNull { it.name.equals(raw, true) } }
        val desc = args.str("description")
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@TrackerUpdateTaskTool.displayName
            override val kind = this@TrackerUpdateTaskTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = false
            override val waitForPrevious = false

            override fun getDisplayTitle() = "Update task $taskId"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult =
                runCatching {
                        val updated = context.trackerService.updateTask(taskId, status = status, description = desc)
                        ToolExecutionResult("Updated task ${updated.id} -> ${updated.status}")
                    }
                    .getOrElse { ToolExecutionResult("Error: ${it.message}", isError = true) }
        }
    }
}

class TrackerListTasksTool : DeclarativeTool {
    override val name = "tracker_list_tasks"
    override val displayName = "List Tracker Tasks"
    override val kind = ToolKind.READ
    override val description = "Lists persistent tracker tasks optionally filtered by status."

    override fun schema(): InputSchema = schemaObj {
        strProp("status", "Optional filter: pending, in_progress, blocked, completed, cancelled.")
    }

    override fun createInvocation(args: JsonObject, context: ToolExecutionContext): ToolInvocation {
        val status = args.str("status")?.let { raw -> TrackerStatus.entries.firstOrNull { it.name.equals(raw, true) } }
        return object : ToolInvocation {
            override val toolName = name
            override val displayName = this@TrackerListTasksTool.displayName
            override val kind = this@TrackerListTasksTool.kind
            override val argsJson = args.toString()
            override val isParallelizable = true
            override val waitForPrevious = false

            override fun getDisplayTitle() = "List tracker tasks"

            override fun getPolicyRequest(tainted: Boolean) = PolicyEvaluationRequest(name, kind)

            override suspend fun execute(
                modifiedPayload: String?,
                targetApprovalMode: ApprovalMode?,
                onLiveOutput: suspend (String) -> Unit,
            ): ToolExecutionResult {
                val items = context.trackerService.listTasks(statusFilter = status)
                if (items.isEmpty()) return ToolExecutionResult("No tracker tasks recorded.")
                return ToolExecutionResult(
                    items.joinToString("\n") {
                        val deps =
                            if (it.dependencies.isNotEmpty()) " (deps=${it.dependencies.joinToString(",")})" else ""
                        "- ${it.id} [${it.status.name.lowercase()}] (${it.type.name.lowercase()}) ${it.title}$deps"
                    }
                )
            }
        }
    }
}
