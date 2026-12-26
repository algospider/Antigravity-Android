package dev.antigravity.mobile.kernel.skills

import dev.antigravity.mobile.workspace.WorkspaceDiscovery
import java.io.File

data class SkillDefinition(
    val name: String,
    val description: String,
    val location: String,
    val body: String,
    val isBuiltin: Boolean = false,
)

/**
 * Port of gemini-cli `SkillManager`: Discovers built-in Android engineering skills + user/project `.agent/skills` and
 * `.gemini/skills` SKILL.md definitions, tracks activated skills per mission, and renders `<available_skills>`.
 */
class SkillManager(private val workspaceRootProvider: () -> File, private val globalConfigDir: File? = null) {
    private val builtinSkills =
        listOf(
            SkillDefinition(
                name = "systematic-debugging",
                description =
                    "4-phase root-cause debugging before proposing fixes: inspect failures, reproduce minimally, form a falsifiable hypothesis, verify after fix.",
                location = "builtin://systematic-debugging",
                body =
                    """
                    # Systematic Debugging Protocol
                    1. Reproduce & capture the exact error message, stack trace, or failing test before touching code.
                    2. Trace backwards from the failing symptom to the root invariant. Never apply speculative band-aid catches.
                    3. Add or run a focused regression check that fails before the fix and passes after.
                    """
                        .trimIndent(),
                isBuiltin = true,
            ),
            SkillDefinition(
                name = "verification-before-completion",
                description =
                    "Mandatory verification gate before claiming completion: run build, lint, format, and unit tests after final edits and report exact observed results.",
                location = "builtin://verification-before-completion",
                body =
                    """
                    # Verification Before Completion
                    - Never declare a fix complete without running the relevant build/test/lint command AFTER your final edit.
                    - Inspect the real stdout/exit code and report only directly observed file paths, symbols, and command results.
                    """
                        .trimIndent(),
                isBuiltin = true,
            ),
            SkillDefinition(
                name = "android-mobile-engineering",
                description =
                    "Guidelines for Kotlin, Jetpack Compose, Gradle multi-module Android builds, PRoot/bionic terminal execution, and WebView verification in Antigravity Mobile.",
                location = "builtin://android-mobile-engineering",
                body =
                    """
                    # Android & Mobile Studio Engineering
                    - Respect Android storage and path safety (`PathSafety`) when reading or writing workspace files.
                    - Use `./gradlew` with `--no-daemon` or quiet flags when verifying builds on-device or in workspace.
                    - For web/UI deliverables, prefer self-contained responsive HTML/CSS or Jetpack Compose using project theme tokens.
                    """
                        .trimIndent(),
                isBuiltin = true,
            ),
            SkillDefinition(
                name = "brainstorming-and-planning",
                description =
                    "Phase 0 discovery & architecture alignment before coding non-trivial features: uncover constraints, compare 2+ approaches, and lock verification criteria.",
                location = "builtin://brainstorming-and-planning",
                body =
                    """
                    # Brainstorming & Architecture Planning
                    1. Before editing files, inspect callers, conventions, tests, and config using parallel `glob`/`grep_search`/`read_file`.
                    2. Clarify 3-5 concrete success criteria, non-obvious edge cases, and failure modes.
                    3. Weigh at least 2 implementation options internally; pick the cleanest modular design avoiding duplication.
                    4. Initialize a concise `write_todos` plan (3-7 steps) and enter execution cleanly.
                    """
                        .trimIndent(),
                isBuiltin = true,
            ),
            SkillDefinition(
                name = "frontend-ui-craft",
                description =
                    "High-craft UI/web design & browser QA workflow: distinctive typography/palette, responsive layouts, zero boilerplate aesthetics, and mandatory live DOM+console verification.",
                location = "builtin://frontend-ui-craft",
                body =
                    """
                    # Frontend UI Craft & Verification
                    - Commit to an intentional visual system: distinctive font hierarchy, balanced palette contrast (>= 4.5:1 AA), clear visual focal points, and responsive mobile + desktop spacing.
                    - Style every interactive state (`:hover`, `:focus-visible`, disabled, loading, empty, error) and respect `prefers-reduced-motion`.
                    - Use compositor-friendly animations (`transform`, `opacity`).
                    - Mandatory QA: serve/open with `browser_open`, inspect layout with `browser_inspect`, run assertions via `browser_eval`, and confirm zero errors via `browser_console_logs`.
                    """
                        .trimIndent(),
                isBuiltin = true,
            ),
            SkillDefinition(
                name = "code-review",
                description =
                    "Senior code-quality & security review: audit diffs and connected callers for correctness bugs, edge cases, trust boundaries, duplication, and missing tests.",
                location = "builtin://code-review",
                body =
                    """
                    # Senior Code Review Checklist
                    1. Inspect changed files AND callers/callees/tests via `git_diff`, `grep_search`, and `read_file`.
                    2. Check correctness edge cases, null/bounds safety, coroutine/cancellation safety, and security trust boundaries.
                    3. Flag duplicated logic, unnecessary wrappers/abstractions, dead code, and untested branches.
                    4. Prioritize findings by severity (Critical / Major / Minor) with exact file paths, line numbers, and concrete fixes.
                    """
                        .trimIndent(),
                isBuiltin = true,
            ),
        )

    private var discovered: Map<String, SkillDefinition> = emptyMap()
    private val activeSkillNames = LinkedHashSet<String>()

    @Synchronized
    fun discoverSkills(): List<SkillDefinition> {
        val map = LinkedHashMap<String, SkillDefinition>()
        builtinSkills.forEach { map[it.name] = it }
        WorkspaceDiscovery.discoverSkills(workspaceRootProvider(), globalConfigDir).forEach { ext ->
            map[ext.name] =
                SkillDefinition(
                    name = ext.name,
                    description = ext.description,
                    location = ext.location,
                    body = ext.body,
                    isBuiltin = false,
                )
        }
        discovered = map
        return discovered.values.toList()
    }

    @Synchronized
    fun getSkill(name: String): SkillDefinition? {
        if (discovered.isEmpty()) discoverSkills()
        return discovered[name]
    }

    @Synchronized
    fun getAllSkills(): List<SkillDefinition> {
        if (discovered.isEmpty()) discoverSkills()
        return discovered.values.toList()
    }

    @Synchronized
    fun markActivated(name: String) {
        activeSkillNames.add(name)
    }

    @Synchronized fun getActiveSkillNames(): Set<String> = activeSkillNames.toSet()

    @Synchronized
    fun renderAvailableSkillsXml(): String {
        val all = getAllSkills()
        if (all.isEmpty()) return ""
        return buildString {
            append("<available_skills>\n")
            for (skill in all) {
                append("  <skill>\n")
                append("    <name>").append(skill.name).append("</name>\n")
                append("    <description>").append(skill.description).append("</description>\n")
                append("    <location>").append(skill.location).append("</location>\n")
                append("  </skill>\n")
            }
            append("</available_skills>")
        }
    }
}
