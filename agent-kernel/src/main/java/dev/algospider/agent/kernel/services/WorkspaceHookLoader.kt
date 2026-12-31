package dev.algospider.agent.kernel.services

import dev.algospider.agent.kernel.ShellBridge
import dev.algospider.agent.workspace.WorkspaceDiscovery
import java.io.File
import java.util.regex.Pattern
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Loads user & workspace lifecycle hooks (`.agent/hooks.json`, `.gemini/hooks.json`, `.claude/hooks.json`) and bridges
 * them into [HookSystem] using the standard JSON stdin/stdout + exit code `0`/`2` hook protocol.
 */
object WorkspaceHookLoader {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun populateHooks(
        hookSystem: HookSystem,
        workspaceRoot: File,
        globalConfigDir: File?,
        shellBridge: ShellBridge,
    ): Int {
        hookSystem.unregister("workspace-hooks")
        val entries = WorkspaceDiscovery.discoverHooks(workspaceRoot, globalConfigDir)
        if (entries.isEmpty()) return 0

        val byEvent = entries.groupBy { it.event }
        val commandEntries = entries.filter { it.type.equals("command", ignoreCase = true) || it.command.isNotBlank() }
        val patternEntries = entries.filter { it.pattern.isNotBlank() }

        val dynamicHook =
            object : AgentHook {
                override val name: String = "workspace-hooks"

                override suspend fun beforeAgent(prompt: String): HookDecision {
                    val eventHooks = byEvent["BeforeAgent"].orEmpty()
                    for (h in eventHooks) {
                        val decision =
                            runHookEntry(
                                h,
                                mapOf("event" to "BeforeAgent", "prompt" to prompt),
                                workspaceRoot,
                                shellBridge,
                            )
                        if (decision !is HookDecision.Continue) return decision
                    }
                    return HookDecision.Continue
                }

                override suspend fun beforeTool(toolName: String, argsJson: String): HookDecision {
                    for (h in patternEntries.filter { it.event == "BeforeTool" && matchesTool(it.matcher, toolName) }) {
                        val regex = runCatching { Pattern.compile(h.pattern, Pattern.CASE_INSENSITIVE) }.getOrNull()
                        if (regex != null && regex.matcher(argsJson).find()) {
                            return HookDecision.Block(
                                h.description.ifBlank { "Blocked by workspace pattern hook matching `${h.pattern}`" }
                            )
                        }
                    }
                    val matching =
                        commandEntries.filter { it.event == "BeforeTool" && matchesTool(it.matcher, toolName) }
                    for (h in matching) {
                        val decision =
                            runHookEntry(
                                h,
                                mapOf("event" to "BeforeTool", "tool_name" to toolName, "args_json" to argsJson),
                                workspaceRoot,
                                shellBridge,
                            )
                        if (decision !is HookDecision.Continue) return decision
                    }
                    return HookDecision.Continue
                }

                override suspend fun afterTool(toolName: String, resultText: String, isError: Boolean) {
                    val matching =
                        commandEntries.filter { it.event == "AfterTool" && matchesTool(it.matcher, toolName) }
                    for (h in matching) {
                        runHookEntry(
                            h,
                            mapOf(
                                "event" to "AfterTool",
                                "tool_name" to toolName,
                                "is_error" to isError.toString(),
                                "output_preview" to resultText.take(1_500),
                            ),
                            workspaceRoot,
                            shellBridge,
                        )
                    }
                }

                override suspend fun onPreCompress(estimatedTokens: Int) {
                    val matching = commandEntries.filter { it.event == "PreCompress" }
                    for (h in matching) {
                        runHookEntry(
                            h,
                            mapOf("event" to "PreCompress", "estimated_tokens" to estimatedTokens.toString()),
                            workspaceRoot,
                            shellBridge,
                        )
                    }
                }

                override suspend fun afterAgent(finalText: String) {
                    val matching = commandEntries.filter { it.event == "AfterAgent" }
                    for (h in matching) {
                        runHookEntry(
                            h,
                            mapOf("event" to "AfterAgent", "final_preview" to finalText.take(1_500)),
                            workspaceRoot,
                            shellBridge,
                        )
                    }
                }
            }

        hookSystem.register(dynamicHook)
        return entries.size
    }

    private fun matchesTool(matcher: String, toolName: String): Boolean {
        val m = matcher.trim()
        if (m.isEmpty() || m == "*") return true
        return m.split('|', ',').any { pat ->
            val clean = pat.trim()
            if (clean.endsWith("*")) toolName.startsWith(clean.dropLast(1))
            else toolName.equals(clean, ignoreCase = true)
        }
    }

    private suspend fun runHookEntry(
        entry: WorkspaceDiscovery.DiscoveredHookEntry,
        payloadFields: Map<String, String>,
        workspaceRoot: File,
        shellBridge: ShellBridge,
    ): HookDecision {
        if (entry.pattern.isNotBlank() && entry.command.isBlank()) {
            val regex = runCatching { Pattern.compile(entry.pattern, Pattern.CASE_INSENSITIVE) }.getOrNull()
            if (regex != null && payloadFields.values.any { regex.matcher(it).find() }) {
                return HookDecision.Block(entry.description.ifBlank { "Blocked by workspace rule `${entry.pattern}`" })
            }
            return HookDecision.Continue
        }
        val cmd = entry.command.trim()
        if (cmd.isEmpty()) return HookDecision.Continue
        val jsonPayload =
            buildJsonObject {
                    payloadFields.forEach { (k, v) -> put(k, v) }
                    put("workspace_root", workspaceRoot.absolutePath)
                }
                .toString()
        val escapedJson = jsonPayload.replace("'", "'\"'\"'")
        val wrappedCmd = "printf '%s' '$escapedJson' | $cmd"
        val timeoutSec = (entry.timeoutMs / 1000L).coerceIn(2L, 60L)
        val res =
            runCatching { shellBridge.execute(wrappedCmd, workspaceRoot, timeoutSec) }
                .getOrElse {
                    return HookDecision.Continue
                }

        if (res.exitCode == 2) {
            val reason =
                res.error
                    .ifBlank { res.output }
                    .ifBlank { entry.description.ifBlank { "Blocked by hook `$cmd` (exit 2)" } }
            return HookDecision.Block(reason.trim())
        }
        if (res.exitCode == 0 && res.output.trim().startsWith("{")) {
            val parsed = runCatching { json.parseToJsonElement(res.output.trim()) as? JsonObject }.getOrNull()
            if (parsed != null) {
                val decision = (parsed["decision"] as? JsonPrimitive)?.content?.lowercase().orEmpty()
                val reason = (parsed["reason"] as? JsonPrimitive)?.content.orEmpty()
                val synthetic = (parsed["syntheticOutput"] as? JsonPrimitive)?.content
                when (decision) {
                    "block",
                    "deny" -> return HookDecision.Block(reason.ifBlank { "Blocked by hook" }, synthetic)
                    "stop" -> return HookDecision.Stop(reason.ifBlank { "Stopped by hook" })
                }
            }
        }
        return HookDecision.Continue
    }
}
