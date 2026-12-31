package dev.algospider.agent.kernel.policy

import dev.algospider.agent.workspace.NativeWorkspaceBridge
import java.io.File

/**
 * Portable budget-bounded shell AST scanner. Parses single/double/ANSI-C quotes, escapes, pipelines, command
 * substitutions (`$()`, `` `...` ``, `<()`), redirections, external path targets, and fails closed (`isOpaque = true`)
 * on unclosed quotes or scanner budget exhaustion.
 */
object ShellAstScanner {

    const val MAX_INPUT_LENGTH = 64 * 1024
    const val MAX_SUBSTITUTION_DEPTH = 32
    private const val MAX_WORK_BUDGET = MAX_INPUT_LENGTH * 4

    /** Multi-word command prefixes used when saving permanent approval rules. */
    private val TWO_WORD_ROOTS =
        setOf(
            "git",
            "docker",
            "kubectl",
            "helm",
            "terraform",
            "npm",
            "pnpm",
            "yarn",
            "bun",
            "cargo",
            "go",
            "pip",
            "pip3",
            "apt",
            "apt-get",
            "adb",
            "gradle",
            "gradlew",
            "./gradlew",
        )

    private val THREE_WORD_SUBCOMMANDS =
        setOf(
            "git remote",
            "git submodule",
            "git worktree",
            "docker compose",
            "kubectl rollout",
            "npm run",
            "pnpm run",
            "yarn run",
        )

    data class ScanOutcome(
        val segments: List<String>,
        val hasRedirection: Boolean,
        val hasCommandSubstitution: Boolean,
        val hasUnclosedQuote: Boolean,
        val exceedsBudget: Boolean,
        val hasSyntaxError: Boolean = false,
    ) {
        /** True when static analysis could not verify all boundaries cleanly (fail closed for auto-allowlists). */
        val isOpaque: Boolean
            get() = hasUnclosedQuote || exceedsBudget || hasCommandSubstitution || hasSyntaxError
    }

    fun scan(rawCommand: String): ScanOutcome {
        if (rawCommand.length > MAX_INPUT_LENGTH) {
            return ScanOutcome(
                segments = listOf(rawCommand.take(512)),
                hasRedirection = false,
                hasCommandSubstitution = true,
                hasUnclosedQuote = false,
                exceedsBudget = true,
            )
        }
        val native = NativeWorkspaceBridge.analyzeShell(rawCommand)
        if (native != null) {
            return ScanOutcome(
                segments = native.segments,
                hasRedirection = native.hasRedirection,
                hasCommandSubstitution = native.hasCommandSubstitution,
                hasUnclosedQuote = native.hasUnclosedQuote,
                exceedsBudget = false,
                hasSyntaxError = !native.parsedOk,
            )
        }
        val segments = mutableListOf<String>()
        val cur = StringBuilder()
        var inSingle = false
        var inDouble = false
        var escaped = false
        var hasSubst = false
        var hasRedir = false
        var parenDepth = 0
        var work = 0
        var budgetExceeded = false

        var i = 0
        while (i < rawCommand.length) {
            if (++work > MAX_WORK_BUDGET) {
                budgetExceeded = true
                break
            }
            val c = rawCommand[i]
            val next = if (i + 1 < rawCommand.length) rawCommand[i + 1] else '\u0000'

            if (escaped) {
                cur.append(c)
                escaped = false
                i++
                continue
            }
            if (c == '\\' && !inSingle) {
                cur.append(c)
                escaped = true
                i++
                continue
            }
            if (!inSingle && !inDouble && c == '$' && next == '\'') {
                // ANSI-C $'...' string
                cur.append("$'")
                i += 2
                var closed = false
                while (i < rawCommand.length) {
                    val sc = rawCommand[i]
                    cur.append(sc)
                    if (sc == '\\' && i + 1 < rawCommand.length) {
                        i++
                        cur.append(rawCommand[i])
                    } else if (sc == '\'') {
                        closed = true
                        i++
                        break
                    }
                    i++
                }
                if (!closed) {
                    inSingle = true
                }
                continue
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle
                cur.append(c)
                i++
                continue
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble
                cur.append(c)
                i++
                continue
            }
            if (!inSingle) {
                if (c == '`') {
                    hasSubst = true
                } else if (c == '$' && next == '(') {
                    hasSubst = true
                    parenDepth++
                    if (parenDepth > MAX_SUBSTITUTION_DEPTH) {
                        budgetExceeded = true
                        break
                    }
                } else if ((c == '<' || c == '>') && next == '(') {
                    hasSubst = true
                    parenDepth++
                } else if (c == ')' && parenDepth > 0) {
                    parenDepth--
                }
            }
            if (!inSingle && !inDouble) {
                if (c == '#' && (cur.isEmpty() || cur.last().isWhitespace())) {
                    // Comment until newline
                    while (i < rawCommand.length && rawCommand[i] != '\n') i++
                    continue
                }
                if (c == '>' || c == '<') {
                    hasRedir = true
                }
                if (parenDepth == 0) {
                    if ((c == '&' && next == '&') || (c == '|' && next == '|')) {
                        val s = cur.toString().trim()
                        if (s.isNotEmpty()) segments.add(s)
                        cur.setLength(0)
                        i += 2
                        continue
                    }
                    if (c == ';' || c == '|' || c == '\n') {
                        val s = cur.toString().trim()
                        if (s.isNotEmpty()) segments.add(s)
                        cur.setLength(0)
                        i++
                        continue
                    }
                }
            }
            cur.append(c)
            i++
        }

        val tail = cur.toString().trim()
        if (tail.isNotEmpty()) segments.add(tail)

        return ScanOutcome(
            segments = segments,
            hasRedirection = hasRedir,
            hasCommandSubstitution = hasSubst,
            hasUnclosedQuote = inSingle || inDouble || escaped || parenDepth > 0,
            exceedsBudget = budgetExceeded,
        )
    }

    /** Computes a safe 1–3 token prefix for rule saving; returns null if compound, templated, or opaque. */
    fun safePrefix(
        command: String,
        scan: ScanOutcome,
        extractRoot: (String) -> String?,
        tokenize: (String) -> List<String>,
    ): String? {
        if (scan.isOpaque || scan.hasRedirection || scan.segments.size != 1) return null
        val seg = scan.segments.first()
        val tokens = tokenize(seg).map { it.trim('"', '\'') }
        val rawFirst = extractRoot(seg)?.substringAfterLast('/')?.trim().orEmpty()
        if (rawFirst.isEmpty()) return null
        val firstTokenIdx = tokens.indexOfFirst { it.substringAfterLast('/') == rawFirst }
        if (firstTokenIdx < 0) return rawFirst
        val headToken = tokens[firstTokenIdx].let { tok -> if (tok.startsWith("./")) tok else rawFirst }
        val args = tokens.drop(firstTokenIdx + 1)
        val sub = args.firstOrNull { !it.startsWith("-") && !it.contains('/') && !it.contains('=') }
        if ((rawFirst !in TWO_WORD_ROOTS && headToken !in TWO_WORD_ROOTS) || sub == null) return headToken
        val twoWord = "$headToken $sub"
        if (twoWord in THREE_WORD_SUBCOMMANDS || "$rawFirst $sub" in THREE_WORD_SUBCOMMANDS) {
            val third = args.drop(1).firstOrNull { !it.startsWith("-") && !it.contains('/') && !it.contains('=') }
            if (third != null) return "$twoWord $third"
        }
        return twoWord
    }

    /** Detects likely filesystem paths referenced outside [workspaceRoot] for external-directory checks. */
    fun findExternalPathArguments(
        segments: List<String>,
        workspaceRoot: File,
        tokenize: (String) -> List<String>,
    ): List<String> {
        val wsCanonical = runCatching { workspaceRoot.canonicalPath }.getOrElse { workspaceRoot.absolutePath }
        val out = linkedSetOf<String>()
        segments.forEach { seg ->
            val tokens = tokenize(seg)
            tokens.drop(1).forEach { raw ->
                val clean = raw.trim('"', '\'')
                if (
                    clean.startsWith("/") &&
                        !clean.startsWith("//") &&
                        !clean.startsWith("/dev/") &&
                        !clean.startsWith("/proc/") &&
                        !clean.startsWith("/tmp") &&
                        !clean.startsWith("/usr/") &&
                        !clean.startsWith("/bin/") &&
                        !clean.startsWith("/system/")
                ) {
                    val norm = runCatching { File(clean).canonicalPath }.getOrElse { clean }
                    if (norm != wsCanonical && !norm.startsWith("$wsCanonical/")) {
                        out.add(norm)
                    }
                }
            }
        }
        return out.toList()
    }
}
