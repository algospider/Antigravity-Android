package dev.algospider.agent.kernel.tools

import dev.algospider.agent.llm.models.InputSchema
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal fun schemaObj(required: List<String> = emptyList(), block: JsonObjectBuilder.() -> Unit): InputSchema.Obj =
    InputSchema.Obj(properties = buildJsonObject(block), required = required.ifEmpty { null })

internal fun JsonObjectBuilder.strProp(name: String, description: String) {
    putJsonObject(name) {
        put("type", "string")
        put("description", description)
    }
}

internal fun JsonObjectBuilder.intProp(name: String, description: String) {
    putJsonObject(name) {
        put("type", "integer")
        put("description", description)
    }
}

internal fun JsonObjectBuilder.boolProp(name: String, description: String) {
    putJsonObject(name) {
        put("type", "boolean")
        put("description", description)
    }
}

internal fun JsonObjectBuilder.strArrayProp(name: String, description: String) {
    putJsonObject(name) {
        put("type", "array")
        put("description", description)
        putJsonObject("items") { put("type", "string") }
    }
}

internal fun String.truncateWithNotice(maxChars: Int = 40_000): String {
    if (length <= maxChars) return this
    val halfBudget = (maxChars / 2).coerceAtLeast(1)
    var head = take(halfBudget)
    val headNl = head.lastIndexOf('\n')
    if (headNl > halfBudget / 2) head = head.substring(0, headNl)
    var tail = takeLast(halfBudget)
    val tailNl = tail.indexOf('\n')
    if (tailNl in 0 until (halfBudget / 2)) tail = tail.substring(tailNl + 1)
    val omittedChars = (length - head.length - tail.length).coerceAtLeast(0)
    return "$head\n\n... [$omittedChars chars truncated] ...\n\n$tail"
}

internal fun isBuildFileName(path: String): Boolean {
    val name = path.substringAfterLast('/').lowercase()
    return name in
        setOf(
            "build.gradle",
            "build.gradle.kts",
            "settings.gradle.kts",
            "package.json",
            "pom.xml",
            "cargo.toml",
            "cmakelists.txt",
            "makefile",
            "pyproject.toml",
        )
}
