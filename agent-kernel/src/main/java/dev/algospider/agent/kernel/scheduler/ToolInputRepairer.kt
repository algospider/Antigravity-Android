package dev.algospider.agent.kernel.scheduler

import dev.algospider.agent.kernel.tools.DeclarativeTool
import dev.algospider.agent.kernel.tools.ToolRegistry
import dev.algospider.agent.llm.models.InputSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Repairs common model argument & alias mistakes before validation so heterogeneous models don't waste turns on minor
 * schema slips, and emits a concise `<tool-repair>` teaching note on the response so the model self-corrects.
 */
object ToolInputRepairer {
    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val toolNameAliases: Map<String, String> =
        mapOf(
            "bash" to "run_shell_command",
            "shell" to "run_shell_command",
            "terminal" to "run_shell_command",
            "exec" to "run_shell_command",
            "run_command" to "run_shell_command",
            "read" to "read_file",
            "view_file" to "read_file",
            "cat" to "read_file",
            "edit" to "replace",
            "edit_file" to "replace",
            "str_replace" to "replace",
            "write" to "write_to_file",
            "create_file" to "write_to_file",
            "write_file" to "write_to_file",
            "patch_file" to "apply_patch",
            "grep" to "grep_search",
            "ripgrep" to "grep_search",
            "rg" to "grep_search",
            "glob_files" to "glob",
            "ls" to "list_directory",
            "list" to "list_directory",
            "fetch" to "web_fetch",
            "webfetch" to "web_fetch",
            "websearch" to "google_web_search",
            "research" to "web_research",
            "research_web" to "web_research",
            "browser_read" to "browser_read_article",
            "todo" to "write_todos",
            "todowrite" to "write_todos",
            "todo_write" to "write_todos",
            "update_todos" to "write_todos",
            "update_todo" to "write_todos",
            "manage_todos" to "write_todos",
            "question" to "ask_user",
            "ask" to "ask_user",
            "outline" to "file_outline",
            "references" to "find_references",
            "diagnostics" to "run_diagnostics",
        )

    private val keyAliasesByCanonical: Map<String, List<String>> =
        mapOf(
            "file_path" to listOf("path", "filePath", "filepath", "file", "filename", "target_file"),
            "dir_path" to listOf("path", "dirPath", "dir", "directory", "cwd", "workdir", "folder"),
            "old_string" to listOf("oldString", "old_text", "oldText", "search"),
            "new_string" to listOf("newString", "new_text", "newText", "replacement"),
            "allow_multiple" to listOf("replaceAll", "replace_all", "multiple"),
            "patch_text" to listOf("patchText", "patch", "diff"),
            "workdir" to listOf("cwd", "dir_path", "dir", "working_dir", "workingDirectory"),
            "timeout_seconds" to listOf("timeoutSeconds", "timeout_ms", "timeoutMs", "timeout"),
            "is_background" to listOf("background", "isBackground"),
            "start_line" to listOf("startLine", "offset", "from_line"),
            "end_line" to listOf("endLine", "to_line"),
            "query" to listOf("pattern", "regex", "search", "q"),
            "pattern" to listOf("query", "glob", "regex"),
            "todos" to listOf("items", "tasks", "list"),
            "content" to listOf("text", "contents", "body"),
            "agent_name" to listOf("role", "agent", "agentName"),
        )

    data class RepairedCall(
        val call: PendingToolCall,
        val resolvedTool: DeclarativeTool?,
        val toolAliased: Boolean,
        val note: String?,
    )

    fun repair(call: PendingToolCall, registry: ToolRegistry): RepairedCall {
        val rawName = call.toolName.trim()
        val directDecl = registry.getTool(rawName)
        val canonicalAlias = toolNameAliases[rawName.lowercase()]
        val resolvedDecl =
            directDecl ?: canonicalAlias?.let { registry.getTool(it) } ?: resolveNormalizedToolName(rawName, registry)

        val resolvedName = resolvedDecl?.name ?: rawName
        val toolAliased = resolvedDecl != null && resolvedName != rawName

        if (call.parseError != null || resolvedDecl == null) {
            val updated = call.copy(toolName = resolvedName)
            val note =
                if (toolAliased) {
                    "There is no \"$rawName\" tool; invoked as \"$resolvedName\". Call \"$resolvedName\" directly next time."
                } else {
                    null
                }
            return RepairedCall(updated, resolvedDecl, toolAliased, note)
        }

        val objSchema = resolvedDecl.schema() as? InputSchema.Obj
        if (objSchema == null) {
            val updated = call.copy(toolName = resolvedName)
            val note =
                if (toolAliased) {
                    "There is no \"$rawName\" tool; invoked as \"$resolvedName\". Call \"$resolvedName\" directly next time."
                } else {
                    null
                }
            return RepairedCall(updated, resolvedDecl, toolAliased, note)
        }

        val repairReasons = mutableListOf<String>()
        if (toolAliased) {
            repairReasons += "renamed tool \"$rawName\" -> \"$resolvedName\""
        }

        val working = call.parsedArgs.toMutableMap()

        // Drop explicit nulls on optional fields and normalize alias keys declared in schema.
        val schemaProps = objSchema.properties
        val requiredSet = objSchema.required.orEmpty().toSet()
        for (propName in schemaProps.keys) {
            val cur = working[propName]
            if (cur == null || cur is JsonNull) {
                if (cur is JsonNull && propName !in requiredSet) {
                    working.remove(propName)
                }
                val candidates = keyAliasesByCanonical[propName].orEmpty()
                for (aliasKey in candidates) {
                    val aliasVal = working[aliasKey]
                    if (aliasVal != null && aliasVal !is JsonNull) {
                        val coercedVal =
                            if (
                                propName == "timeout_seconds" && aliasKey in setOf("timeout", "timeoutMs", "timeout_ms")
                            ) {
                                convertTimeoutValue(aliasVal, aliasKey)
                            } else {
                                aliasVal
                            }
                        working[propName] = coercedVal
                        working.remove(aliasKey)
                        repairReasons += "mapped param \"$aliasKey\" -> \"$propName\""
                        break
                    }
                }
            }
        }

        // Map `offset` + `limit` pagination -> `end_line` for line-ranged reads.
        if ("end_line" in schemaProps && "end_line" !in working && working["limit"] != null) {
            val limit = parsePositiveInt(working["limit"])
            val start = parsePositiveInt(working["start_line"]) ?: 1
            if (limit != null && limit > 0) {
                working["end_line"] = JsonPrimitive(start + limit - 1)
                working.remove("limit")
                repairReasons += "mapped param \"limit\" -> \"end_line\""
            }
        }

        // Strip empty placeholder `{}` on optional non-object fields or coerce values to schema types.
        for ((key, propElement) in schemaProps) {
            val rawVal = working[key] ?: continue
            val propObj = propElement as? JsonObject ?: continue
            val expectedType = (propObj["type"] as? JsonPrimitive)?.content ?: continue
            val coerced = coerceValueToType(rawVal, expectedType)
            if (coerced !== rawVal) {
                working[key] = coerced
                repairReasons += "coerced \"$key\" to $expectedType"
            }
        }

        val repairedArgs = buildJsonObject { working.forEach { (k, v) -> put(k, v) } }
        val updatedCall =
            if (repairReasons.isNotEmpty()) {
                call.copy(toolName = resolvedName, parsedArgs = repairedArgs, argsJson = repairedArgs.toString())
            } else {
                call.copy(toolName = resolvedName)
            }

        val note =
            if (repairReasons.isNotEmpty()) {
                buildString {
                    append("<tool-repair>\n")
                    if (toolAliased) {
                        append("There is no \"").append(rawName).append("\" tool, so this ran as \"")
                        append(resolvedName).append("\". ")
                    }
                    append("Normalized inputs (").append(repairReasons.joinToString("; ")).append("). ")
                    append("Use canonical tool & parameter names next time.\n</tool-repair>")
                }
            } else {
                null
            }

        return RepairedCall(updatedCall, resolvedDecl, toolAliased, note)
    }

    private fun resolveNormalizedToolName(rawName: String, registry: ToolRegistry): DeclarativeTool? {
        val compact = rawName.lowercase().replace("-", "").replace("_", "")
        return registry
            .getAllToolNames()
            .firstOrNull { name -> name.lowercase().replace("-", "").replace("_", "") == compact }
            ?.let { registry.getTool(it) }
    }

    private fun convertTimeoutValue(value: JsonElement, sourceKey: String): JsonElement {
        val n = (value as? JsonPrimitive)?.content?.trim()?.toLongOrNull() ?: return value
        val isExplicitMs = sourceKey == "timeoutMs" || sourceKey == "timeout_ms"
        val seconds = if (isExplicitMs || n > 1000L) (n / 1000L).coerceAtLeast(1L) else n
        return JsonPrimitive(seconds)
    }

    private fun parsePositiveInt(element: JsonElement?): Int? =
        (element as? JsonPrimitive)?.content?.trim()?.toIntOrNull()

    private fun coerceValueToType(value: JsonElement, expectedType: String): JsonElement {
        if (value is JsonNull) return value
        return when (expectedType) {
            "integer" -> {
                val prim = value as? JsonPrimitive ?: return value
                if (!prim.isString) return value
                val parsed = prim.content.trim().toLongOrNull() ?: return value
                JsonPrimitive(parsed)
            }
            "number" -> {
                val prim = value as? JsonPrimitive ?: return value
                if (!prim.isString) return value
                val parsed = prim.content.trim().toDoubleOrNull() ?: return value
                JsonPrimitive(parsed)
            }
            "boolean" -> {
                val prim = value as? JsonPrimitive ?: return value
                if (!prim.isString) return value
                when (prim.content.trim().lowercase()) {
                    "true" -> JsonPrimitive(true)
                    "false" -> JsonPrimitive(false)
                    else -> value
                }
            }
            "array" -> {
                if (value is JsonArray) return value
                val prim = value as? JsonPrimitive ?: return value
                if (!prim.isString) return JsonArray(listOf(prim))
                val trimmed = prim.content.trim()
                if (trimmed.startsWith("[")) {
                    val parsed = runCatching { lenientJson.parseToJsonElement(trimmed) }.getOrNull()
                    if (parsed is JsonArray) return parsed
                }
                if (trimmed.isEmpty()) JsonArray(emptyList()) else JsonArray(listOf(JsonPrimitive(prim.content)))
            }
            "object" -> {
                if (value is JsonObject) return value
                val prim = value as? JsonPrimitive ?: return value
                if (!prim.isString) return value
                val trimmed = prim.content.trim()
                if (trimmed.startsWith("{")) {
                    val parsed = runCatching { lenientJson.parseToJsonElement(trimmed).jsonObject }.getOrNull()
                    if (parsed != null) return parsed
                }
                value
            }
            else -> value
        }
    }
}
