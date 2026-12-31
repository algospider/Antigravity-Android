package dev.algospider.agent.kernel.tools

/**
 * Selects the edit tool surface that matches the active model family and hides tools that cannot run in the current
 * environment/mode, keeping the model-facing tool list focused.
 */
data class ModelToolSurface(val hidden: Set<String> = emptySet(), val direct: Set<String> = emptySet())

object ModelToolPolicy {
    private val FULL_CODE_MODE_HIDDEN = setOf("glob", "grep_search")
    private val PATCH_MODEL_EDIT_TOOLS = setOf("write_file", "replace")
    private val NON_PATCH_MODEL_TOOLS = setOf("apply_patch")

    /**
     * GPT-5+ edits with `apply_patch`; other models edit with `replace`/`write_file`. Matches `gpt-` model ids while
     * excluding `gpt-4` and OSS variants.
     */
    fun usesPatch(modelId: String): Boolean {
        val id = modelId.lowercase()
        return id.contains("gpt-") && !id.contains("oss") && !id.contains("gpt-4")
    }

    fun surfaceFor(
        modelId: String,
        webSearchAvailable: Boolean = true,
        fullCodeMode: Boolean = false,
        sideThread: Boolean = false,
    ): ModelToolSurface {
        val hidden = linkedSetOf<String>()
        if (!sideThread) hidden.add("handoff")
        if (!webSearchAvailable) hidden.add("google_web_search")
        if (fullCodeMode) hidden.addAll(FULL_CODE_MODE_HIDDEN)
        if (modelId.isNotBlank()) {
            if (usesPatch(modelId)) {
                hidden.addAll(PATCH_MODEL_EDIT_TOOLS)
            } else {
                hidden.addAll(NON_PATCH_MODEL_TOOLS)
            }
        }
        return ModelToolSurface(hidden = hidden)
    }
}
