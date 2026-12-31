package dev.algospider.agent.kernel.policy

import dev.algospider.agent.workspace.NativeWorkspaceBridge
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Evaluates tool calls across ApprovalModes (DEFAULT, AUTO_EDIT, PLAN, YOLO), TurnOrigins (USER vs SUBAGENT vs UNTRUSTED
 * vs SILENT), Plan Mode markdown write allowlist, shell risk classification, MCP server wildcards (`mcp_<server>_*`),
 * and persistent user rules.
 */
class PolicyEngine(
    initialMode: ApprovalMode = ApprovalMode.DEFAULT,
    private val persistentRulesFile: File? = null,
    private val plansDirProvider: () -> File? = { null },
    initialRules: List<PolicyRule> = emptyList(),
    private val starlarkRulesProvider: () -> List<NativeWorkspaceBridge.StarlarkRuleFileInput> = { emptyList() },
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    @Volatile
    var approvalMode: ApprovalMode = initialMode
        private set

    @Volatile
    var prePlanMode: ApprovalMode = if (initialMode == ApprovalMode.PLAN) ApprovalMode.DEFAULT else initialMode
        private set

    private val rules = CopyOnWriteArrayList<PolicyRule>()
    private val sessionAllowSignatures = LinkedHashSet<String>()

    init {
        rules.addAll(loadPersistedRules())
        rules.addAll(initialRules)
    }

    fun setApprovalMode(mode: ApprovalMode) {
        if (mode == ApprovalMode.PLAN && approvalMode != ApprovalMode.PLAN) {
            prePlanMode = approvalMode
        }
        approvalMode = mode
    }

    fun enterPlanMode() {
        setApprovalMode(ApprovalMode.PLAN)
    }

    fun exitPlanMode(targetMode: ApprovalMode = prePlanMode): ApprovalMode {
        val next = if (targetMode == ApprovalMode.PLAN) ApprovalMode.AUTO_EDIT else targetMode
        approvalMode = next
        return next
    }

    @Synchronized
    fun addRule(rule: PolicyRule, persist: Boolean = false) {
        rules.removeAll { it.id == rule.id }
        rules.add(rule)
        if (persist && persistentRulesFile != null) {
            savePersistedRules()
        }
    }

    @Synchronized
    fun removeRule(ruleId: String): Boolean {
        val removed = rules.removeAll { it.id == ruleId }
        if (removed && persistentRulesFile != null) {
            savePersistedRules()
        }
        return removed
    }

    @Synchronized
    fun rememberSessionAllow(signature: String) {
        sessionAllowSignatures.add(signature)
    }

    fun listRules(): List<PolicyRule> = rules.sortedByDescending { it.priority }

    fun evaluate(request: PolicyEvaluationRequest, turnOrigin: TurnOrigin = TurnOrigin.USER): PolicyEvaluationResult {
        // 1. Origin guards: non-negotiable regardless of mode.
        if (turnOrigin == TurnOrigin.SILENT_REVIEW && request.kind in setOf(ToolKind.EXECUTE, ToolKind.DELETE)) {
            return PolicyEvaluationResult(
                decision = PolicyDecision.DENY,
                reason = "Silent review turns cannot execute shell commands or delete files.",
            )
        }
        if (
            turnOrigin == TurnOrigin.NOTIFICATION_UNTRUSTED &&
                (request.kind == ToolKind.EXECUTE || request.kind == ToolKind.DELETE)
        ) {
            return PolicyEvaluationResult(
                decision = PolicyDecision.DENY,
                reason = "Untrusted notification-triggered turns cannot run shell commands or delete files.",
            )
        }

        val currentMode = approvalMode

        // 2. Plan mode hard gate: allow non-mutating reads/searches/planning tools, and allow markdown writes ONLY
        // under plansDir.
        if (currentMode == ApprovalMode.PLAN) {
            val planResult = evaluatePlanMode(request)
            if (planResult != null) return planResult
        }

        // 3. Inspect shell commands early so dangerous or interactive commands never sneak past wildcards cleanly.
        val shellAnalysis =
            if (request.kind == ToolKind.EXECUTE && !request.command.isNullOrBlank()) {
                ShellCommandAnalyzer.analyze(request.command)
            } else {
                null
            }
        if (shellAnalysis?.isInteractiveGemini == true) {
            return PolicyEvaluationResult(
                decision = PolicyDecision.DENY,
                reason = "Do not invoke interactive agent CLI sessions via shell; use native kernel commands.",
                riskTier = shellAnalysis.riskTier,
            )
        }

        // 4. Starlark `.rules` execution policy evaluation (`.agent/rules/*.rules` + global rules).
        if (request.kind == ToolKind.EXECUTE && !request.command.isNullOrBlank()) {
            val starlarkFiles = starlarkRulesProvider()
            val starlarkEval = NativeWorkspaceBridge.evaluateStarlarkRules(starlarkFiles, request.command)
            if (starlarkEval != null && starlarkEval.ok && starlarkEval.matched) {
                val starlarkDecision =
                    when (starlarkEval.decision) {
                        "forbidden" -> PolicyDecision.DENY
                        "prompt" -> PolicyDecision.ASK_USER
                        "allow" ->
                            if (
                                currentMode != ApprovalMode.YOLO &&
                                    shellAnalysis != null &&
                                    (shellAnalysis.riskTier == ShellCommandAnalyzer.RiskTier.CRITICAL ||
                                        shellAnalysis.hasDangerousFlags)
                            ) {
                                PolicyDecision.ASK_USER
                            } else {
                                PolicyDecision.ALLOW
                            }
                        else -> null
                    }
                if (starlarkDecision != null) {
                    val matchedPrefixText = starlarkEval.matchedRules.joinToString("; ") { it.prefix.joinToString(" ") }
                    return PolicyEvaluationResult(
                        decision = starlarkDecision,
                        reason = starlarkEval.justification ?: "Matched Starlark execution rule ($matchedPrefixText)",
                        riskTier = shellAnalysis?.riskTier,
                    )
                }
            }
        }

        // 5. Explicit rule matching (highest priority first).
        val matchingRule =
            rules
                .asSequence()
                .filter { rule -> rule.modes.isEmpty() || currentMode in rule.modes }
                .filter { rule -> matchesRule(rule, request, shellAnalysis) }
                .sortedWith(
                    compareByDescending<PolicyRule> { it.priority }
                        .thenByDescending { if (it.commandPrefix != null) 3 else if (it.toolName != null) 2 else 1 }
                )
                .firstOrNull()

        if (matchingRule != null) {
            val guardedDecision =
                if (
                    currentMode != ApprovalMode.YOLO &&
                        matchingRule.decision == PolicyDecision.ALLOW &&
                        shellAnalysis != null &&
                        shellAnalysis.riskTier == ShellCommandAnalyzer.RiskTier.CRITICAL
                ) {
                    PolicyDecision.ASK_USER
                } else {
                    matchingRule.decision
                }
            return PolicyEvaluationResult(
                decision = guardedDecision,
                reason = matchingRule.description ?: "Matched policy rule '${matchingRule.id}'",
                matchedRule = matchingRule,
                riskTier = shellAnalysis?.riskTier,
            )
        }

        // 5. Session-scoped approvals (`Always allow in this mission`).
        val signature = buildSignature(request, shellAnalysis)
        synchronized(this) {
            if (signature != null && signature in sessionAllowSignatures) {
                if (
                    shellAnalysis == null ||
                        (!shellAnalysis.hasDangerousFlags &&
                            shellAnalysis.riskTier != ShellCommandAnalyzer.RiskTier.CRITICAL)
                ) {
                    return PolicyEvaluationResult(
                        decision = PolicyDecision.ALLOW,
                        reason = "Approved for this session",
                        riskTier = shellAnalysis?.riskTier,
                    )
                }
            }
        }

        // 6. Subagent default handling: untrusted or write escalation asks parent rather than silent YOLO bypass unless
        // YOLO active.
        if (
            currentMode != ApprovalMode.YOLO &&
                request.untrustedContextTainted &&
                request.kind == ToolKind.EDIT &&
                request.filePaths.any { isSensitiveBuildOrConfigPath(it) }
        ) {
            return PolicyEvaluationResult(
                decision = PolicyDecision.ASK_USER,
                reason = "Untrusted external context tainted this turn before modifying build/config file.",
            )
        }

        // 7. Mode defaults.
        return when (currentMode) {
            ApprovalMode.YOLO ->
                PolicyEvaluationResult(
                    decision = PolicyDecision.ALLOW,
                    reason = "Auto-approved by Autonomous / YOLO mode",
                    riskTier = shellAnalysis?.riskTier,
                )

            ApprovalMode.AUTO_EDIT -> evaluateAutoEditDefault(request, shellAnalysis)

            ApprovalMode.DEFAULT,
            ApprovalMode.PLAN -> evaluateDefaultMode(request, shellAnalysis)
        }
    }

    private fun evaluatePlanMode(request: PolicyEvaluationRequest): PolicyEvaluationResult? {
        if (
            request.toolName == "enter_plan_mode" ||
                request.toolName == "update_topic" ||
                request.toolName == "write_todos" ||
                request.toolName == "ask_user" ||
                request.toolName == "exit_plan_mode" ||
                request.toolName == "activate_skill" ||
                request.toolName == "read_earlier"
        ) {
            return PolicyEvaluationResult(
                decision =
                    if (request.toolName == "ask_user" || request.toolName == "exit_plan_mode") PolicyDecision.ASK_USER
                    else PolicyDecision.ALLOW,
                reason = "Permitted planning/communication tool in Plan Mode",
            )
        }
        if (request.kind in setOf(ToolKind.READ, ToolKind.SEARCH, ToolKind.THINK, ToolKind.FETCH, ToolKind.AGENT)) {
            return PolicyEvaluationResult(PolicyDecision.ALLOW, "Read-only research permitted in Plan Mode")
        }
        if (
            request.kind == ToolKind.EDIT &&
                (request.toolName == "write_file" || request.toolName == "replace" || request.toolName == "apply_patch")
        ) {
            val plansDir = plansDirProvider()
            val allInPlansDir =
                plansDir != null &&
                    request.filePaths.isNotEmpty() &&
                    request.filePaths.all { raw ->
                        val f = runCatching { File(raw).canonicalFile }.getOrNull() ?: return@all false
                        val p = runCatching { plansDir.canonicalFile }.getOrNull() ?: return@all false
                        f.path.startsWith(p.path + File.separator) && f.extension.equals("md", ignoreCase = true)
                    }
            if (allInPlansDir) {
                return PolicyEvaluationResult(PolicyDecision.ALLOW, "Plan markdown edit allowed in plans directory")
            }
            return PolicyEvaluationResult(
                decision = PolicyDecision.DENY,
                reason =
                    "Plan Mode strictly forbids modifying project files outside the plans markdown directory. Finish research and call exit_plan_mode first.",
            )
        }
        if (request.kind == ToolKind.EXECUTE && !request.command.isNullOrBlank()) {
            val analysis = ShellCommandAnalyzer.analyze(request.command)
            if (analysis.isPureReadOnly) {
                return PolicyEvaluationResult(
                    decision = PolicyDecision.ASK_USER,
                    reason = "Read-only shell command requested during Plan Mode",
                    riskTier = analysis.riskTier,
                )
            }
            return PolicyEvaluationResult(
                decision = PolicyDecision.DENY,
                reason = "Plan Mode forbids mutating shell commands (${analysis.summaryReason}). Exit Plan Mode first.",
                riskTier = analysis.riskTier,
            )
        }
        return PolicyEvaluationResult(
            decision = PolicyDecision.DENY,
            reason = "Tool '${request.toolName}' (${request.kind}) is disabled in read-only Plan Mode.",
        )
    }

    private fun evaluateAutoEditDefault(
        request: PolicyEvaluationRequest,
        shellAnalysis: ShellCommandAnalyzer.CommandAnalysis?,
    ): PolicyEvaluationResult {
        return when (request.kind) {
            ToolKind.READ,
            ToolKind.SEARCH,
            ToolKind.THINK,
            ToolKind.AGENT,
            ToolKind.EDIT -> PolicyEvaluationResult(PolicyDecision.ALLOW, "Allowed automatically in Auto-Edit mode")
            ToolKind.EXECUTE -> evaluateShellDefault(shellAnalysis)
            else ->
                PolicyEvaluationResult(
                    decision = PolicyDecision.ASK_USER,
                    reason = "Confirmation required for ${request.toolName}",
                    riskTier = shellAnalysis?.riskTier,
                )
        }
    }

    private fun evaluateDefaultMode(
        request: PolicyEvaluationRequest,
        shellAnalysis: ShellCommandAnalyzer.CommandAnalysis?,
    ): PolicyEvaluationResult {
        if (
            request.toolName in
                setOf(
                    "write_todos",
                    "update_topic",
                    "enter_plan_mode",
                    "read_earlier",
                    "tracker_create_task",
                    "tracker_update_task",
                    "tracker_list_tasks",
                    "save_memory",
                    "complete_task",
                )
        ) {
            return PolicyEvaluationResult(PolicyDecision.ALLOW, "Core bookkeeping tool")
        }
        return when (request.kind) {
            ToolKind.READ,
            ToolKind.SEARCH,
            ToolKind.THINK,
            ToolKind.AGENT -> PolicyEvaluationResult(PolicyDecision.ALLOW, "Read/search/delegation allowed by default")
            ToolKind.EXECUTE -> evaluateShellDefault(shellAnalysis)
            ToolKind.FETCH -> PolicyEvaluationResult(PolicyDecision.ALLOW, "Web fetch/search allowed by default")
            else ->
                PolicyEvaluationResult(
                    decision = PolicyDecision.ASK_USER,
                    reason = "User confirmation required for ${request.toolName}",
                    riskTier = shellAnalysis?.riskTier,
                )
        }
    }

    private fun evaluateShellDefault(analysis: ShellCommandAnalyzer.CommandAnalysis?): PolicyEvaluationResult {
        if (analysis == null) {
            return PolicyEvaluationResult(PolicyDecision.ASK_USER, "Shell execution requires confirmation")
        }
        if (analysis.isPureReadOnly) {
            return PolicyEvaluationResult(
                decision = PolicyDecision.ALLOW,
                reason = "Pure read-only shell command",
                riskTier = analysis.riskTier,
            )
        }
        return PolicyEvaluationResult(
            decision = PolicyDecision.ASK_USER,
            reason = "Shell command requires approval (${analysis.riskTier}: ${analysis.summaryReason})",
            riskTier = analysis.riskTier,
        )
    }

    private fun matchesRule(
        rule: PolicyRule,
        request: PolicyEvaluationRequest,
        shellAnalysis: ShellCommandAnalyzer.CommandAnalysis?,
    ): Boolean {
        if (rule.mcpServerName != null) {
            if (request.mcpServerName != rule.mcpServerName) return false
            if (rule.toolName == null || rule.toolName == "*" || rule.toolName == "${rule.mcpServerName}__*") {
                return true
            }
        }
        if (rule.toolName != null && rule.toolName != "*") {
            val pattern = rule.toolName
            val matchesName =
                if (pattern.endsWith("*")) {
                    request.toolName.startsWith(pattern.dropLast(1))
                } else {
                    request.toolName == pattern
                }
            if (!matchesName) return false
        }
        if (rule.commandPrefix != null) {
            val cmd = request.command?.trim().orEmpty()
            val prefix = rule.commandPrefix.trim()
            val safeCmdPrefix = ShellCommandAnalyzer.safePrefixForAllowlist(cmd)
            val roots = shellAnalysis?.commandRoots.orEmpty()
            val prefixMatches =
                cmd.startsWith("$prefix ") ||
                    cmd == prefix ||
                    safeCmdPrefix == prefix ||
                    safeCmdPrefix?.startsWith("$prefix ") == true ||
                    roots.singleOrNull() == prefix
            if (!prefixMatches) return false
            if (shellAnalysis != null && (shellAnalysis.segments.size > 1 || shellAnalysis.hasDangerousFlags)) {
                return false
            }
        }
        if (rule.argsPattern != null) {
            val regex = runCatching { Regex(rule.argsPattern) }.getOrNull() ?: return false
            if (!regex.containsMatchIn(request.argsSummary)) return false
        }
        return true
    }

    private fun buildSignature(
        request: PolicyEvaluationRequest,
        shellAnalysis: ShellCommandAnalyzer.CommandAnalysis?,
    ): String? {
        if (request.kind == ToolKind.EXECUTE && !request.command.isNullOrBlank()) {
            val prefix = ShellCommandAnalyzer.safePrefixForAllowlist(request.command)
            if (prefix != null) return "shell:$prefix"
            val canonical = shellAnalysis?.canonicalApprovalKey?.takeIf { it.isNotBlank() } ?: return null
            if (!shellAnalysis.hasDangerousFlags && !shellAnalysis.isOpaque && shellAnalysis.segments.size <= 1) {
                return "shell:$canonical"
            }
            return null
        }
        if (request.mcpServerName != null) {
            return "mcp:${request.mcpServerName}:${request.toolName}"
        }
        return "tool:${request.toolName}"
    }

    private fun isSensitiveBuildOrConfigPath(path: String): Boolean {
        val lower = path.lowercase()
        return lower.endsWith("build.gradle") ||
            lower.endsWith("build.gradle.kts") ||
            lower.endsWith("settings.gradle.kts") ||
            lower.endsWith("package.json") ||
            lower.endsWith("makefile") ||
            lower.endsWith(".bashrc") ||
            lower.endsWith(".zshrc")
    }

    private fun loadPersistedRules(): List<PolicyRule> {
        val file = persistentRulesFile ?: return emptyList()
        if (!file.exists() || !file.isFile) return emptyList()
        return runCatching { json.decodeFromString<List<PolicyRule>>(file.readText()) }.getOrDefault(emptyList())
    }

    private fun savePersistedRules() {
        val file = persistentRulesFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val persisted = rules.filter { it.source == PolicyRuleSource.USER_SAVED }
            file.writeText(json.encodeToString(persisted))
        }
    }
}
