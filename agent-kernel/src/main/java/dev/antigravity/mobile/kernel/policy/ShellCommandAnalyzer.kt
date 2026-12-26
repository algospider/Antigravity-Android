package dev.antigravity.mobile.kernel.policy

/**
 * Port of gemini-cli `shell-utils.ts` + Andee `RiskClassifier.kt` / `ShellPolicy.kt`: tokenizes chained shell commands,
 * unwraps wrappers (`bash -c`, `sudo`, `env`, etc.), detects command substitutions and output redirections, and
 * classifies operational risk.
 */
object ShellCommandAnalyzer {
    enum class RiskTier {
        SAFE,
        LOW,
        MEDIUM,
        HIGH,
        CRITICAL,
    }

    data class CommandAnalysis(
        val rawCommand: String,
        val segments: List<String>,
        val commandRoots: List<String>,
        val hasRedirection: Boolean,
        val hasCommandSubstitution: Boolean,
        val hasDangerousFlags: Boolean,
        val isRemoteOperation: Boolean,
        val isBuildOrTest: Boolean,
        val isInteractiveGemini: Boolean,
        val riskTier: RiskTier,
        val summaryReason: String,
    ) {
        val isPureReadOnly: Boolean
            get() =
                riskTier == RiskTier.SAFE &&
                    !hasRedirection &&
                    !hasCommandSubstitution &&
                    !hasDangerousFlags &&
                    !isRemoteOperation
    }

    private val READ_ONLY_ROOTS =
        setOf(
            "ls",
            "pwd",
            "cat",
            "head",
            "tail",
            "wc",
            "sort",
            "uniq",
            "cut",
            "tr",
            "grep",
            "egrep",
            "fgrep",
            "rg",
            "which",
            "whereis",
            "type",
            "file",
            "stat",
            "du",
            "df",
            "date",
            "echo",
            "printf",
            "env",
            "printenv",
            "uname",
            "whoami",
            "id",
            "ps",
            "jq",
            "diff",
            "cmp",
            "basename",
            "dirname",
            "realpath",
            "readlink",
            "nl",
            "od",
            "xxd",
            "md5",
            "md5sum",
            "sha256sum",
            "shasum",
            "true",
            "false",
            "test",
            "[",
            "tree",
            "strings",
            "hexdump",
            "base64",
            "uname",
            "getprop",
        )

    private val GIT_READ_SUBCOMMANDS =
        setOf(
            "status",
            "log",
            "diff",
            "show",
            "branch",
            "remote",
            "rev-parse",
            "describe",
            "blame",
            "ls-files",
            "ls-tree",
            "shortlog",
            "reflog",
            "tag",
            "grep",
            "cat-file",
        )

    private val WRAPPER_ROOTS =
        setOf("sudo", "doas", "su", "env", "time", "timeout", "nice", "nohup", "command", "exec", "stdbuf")

    private val SHELL_WRAPPER_ROOTS = setOf("sh", "bash", "zsh", "dash", "ash")

    private val BUILD_TEST_ROOTS =
        setOf(
            "gradle",
            "gradlew",
            "./gradlew",
            "mvn",
            "mvnw",
            "npm",
            "npx",
            "yarn",
            "pnpm",
            "bun",
            "cargo",
            "go",
            "pytest",
            "python",
            "python3",
            "make",
            "cmake",
            "ninja",
            "bazel",
            "clang",
            "gcc",
            "g++",
            "javac",
            "kotlinc",
            "adb",
        )

    private val CRITICAL_PATTERNS =
        listOf(
            Regex(
                """\brm\s+(-[a-z]*r[a-z]*f|-[a-z]*f[a-z]*r|-rf|-fr|--recursive\s+--force)\s+(/|~|\${'$'}HOME|/\*|~/\*|\.\.?/?\s*$)"""
            ),
            Regex("""\bmkfs(\.\w+)?\b"""),
            Regex("""\bdd\b.*\bof=/dev/"""),
            Regex("""\bgit\s+reset\s+--hard\b"""),
            Regex("""\bgit\s+clean\s+-[a-zA-Z]*[fdxX]"""),
            Regex("""\bgit\s+push\b.*(\s-f\b|--force\b).*\b(main|master|release|production)\b"""),
            Regex("""DROP\s+(DATABASE|TABLE)\b""", RegexOption.IGNORE_CASE),
            Regex("""\bTRUNCATE\s+TABLE\b""", RegexOption.IGNORE_CASE),
            Regex(""":\(\)\s*\{\s*:\|:&\s*\};:"""),
        )

    private val HIGH_PATTERNS =
        listOf(
            Regex("""(?:^|\s)(sudo|su|doas)\b"""),
            Regex("""\brm\s+(-[a-zA-Z]*[rR]|--recursive)"""),
            Regex("""\bfind\b.*\s(-delete|-exec\s+rm)\b"""),
            Regex("""\bchmod\s+(-R\s+)?777\b"""),
            Regex("""\bchown\s+-R\b"""),
            Regex("""\bgit\s+push\b.*(--force|-f|--force-with-lease|--delete)\b"""),
            Regex("""\bgit\s+branch\s+-D\b"""),
            Regex("""\bkill\s+-9\b|\bkillall\b|\bpkill\b"""),
            Regex("""\b(curl|wget)\b.*\|\s*(sh|bash|zsh)\b"""),
        )

    private val REMOTE_PATTERNS =
        listOf(
            Regex("""\bgit\s+(push|clone|fetch|pull)\b"""),
            Regex("""\b(npm|pnpm|yarn|cargo)\s+publish\b"""),
            Regex("""\bssh\b|\bscp\b|\brsync\b"""),
            Regex(
                """\bcurl\b.*\s(-X\s*(POST|PUT|PATCH|DELETE)|--request\s+(POST|PUT|PATCH|DELETE)|-d\b|--data|-F\b|--form|-T\b)""",
                RegexOption.IGNORE_CASE,
            ),
            Regex("""\bgh\s+(pr|issue|release|repo)\s+(create|merge|close|delete|edit|comment)\b"""),
        )

    private val MEDIUM_PATTERNS =
        listOf(
            Regex("""\brm\b|\bunlink\b|\brmdir\b"""),
            Regex("""\bgit\s+(commit|merge|rebase|reset|checkout|restore|stash|rm)\b"""),
            Regex("""\b(mv|cp|mkdir|touch|chmod|chown|sed\s+-i|tee)\b"""),
            Regex("""\b(npm|pnpm|yarn|pip3?|apt|apt-get|apk)\s+(install|uninstall|remove|upgrade|add|rm)\b"""),
        )

    private val DANGEROUS_FLAGS = Regex("""(^|\s)(--force|-f|--hard|-rf|-fr|--no-verify|--delete|-D)(\s|$)""")

    fun analyze(command: String): CommandAnalysis {
        val strippedHeredoc = stripHeredocBodies(command)
        val hasSubst = detectCommandSubstitution(strippedHeredoc)
        val hasRedir = detectRedirection(strippedHeredoc)
        val segments = splitChainedSegments(strippedHeredoc)
        val roots = segments.mapNotNull { extractRoot(it) }
        val hasDanger = DANGEROUS_FLAGS.containsMatchIn(strippedHeredoc)
        val isRemote = REMOTE_PATTERNS.any { it.containsMatchIn(strippedHeredoc) }
        val isBuild = roots.any { it.substringAfterLast('/') in BUILD_TEST_ROOTS }
        val isInteractiveGemini =
            segments.any { seg ->
                val root = extractRoot(seg)
                root == "gemini" || root == "antigravity"
            }

        var highestTier = RiskTier.SAFE
        var reason = "read-only command"

        fun bump(tier: RiskTier, because: String) {
            if (tier.ordinal > highestTier.ordinal) {
                highestTier = tier
                reason = because
            }
        }

        if (CRITICAL_PATTERNS.any { it.containsMatchIn(strippedHeredoc) }) {
            bump(RiskTier.CRITICAL, "destructive system/git operation")
        }
        if (HIGH_PATTERNS.any { it.containsMatchIn(strippedHeredoc) }) {
            bump(RiskTier.HIGH, "high-impact or privilege-escalating command")
        }
        if (hasSubst) {
            bump(RiskTier.MEDIUM, "contains shell command substitution")
        }
        if (isRemote) {
            bump(RiskTier.MEDIUM, "performs remote network transfer or mutation")
        }
        if (hasRedir) {
            bump(RiskTier.LOW, "redirects output or modifies file streams")
        }
        if (MEDIUM_PATTERNS.any { it.containsMatchIn(strippedHeredoc) }) {
            bump(RiskTier.MEDIUM, "mutates files, git history, or packages")
        }

        for (seg in segments) {
            val segRoot = extractRoot(seg)?.substringAfterLast('/').orEmpty()
            if (segRoot.isEmpty()) continue
            val isSafeSeg =
                when {
                    segRoot == "git" -> {
                        val tokens = tokenizeWhitespaceRespectingQuotes(seg)
                        val sub = tokens.drop(1).firstOrNull { !it.startsWith("-") }
                        sub != null && sub in GIT_READ_SUBCOMMANDS
                    }
                    segRoot == "find" -> !Regex("""\s(-delete|-exec|-execdir)\b""").containsMatchIn(seg)
                    segRoot == "sed" -> !Regex("""\s-i\b""").containsMatchIn(seg)
                    segRoot in READ_ONLY_ROOTS -> true
                    else -> false
                }
            if (!isSafeSeg && highestTier == RiskTier.SAFE) {
                bump(RiskTier.LOW, "executes non-allowlisted command '$segRoot'")
            }
        }

        return CommandAnalysis(
            rawCommand = command,
            segments = segments,
            commandRoots = roots,
            hasRedirection = hasRedir,
            hasCommandSubstitution = hasSubst,
            hasDangerousFlags = hasDanger,
            isRemoteOperation = isRemote,
            isBuildOrTest = isBuild,
            isInteractiveGemini = isInteractiveGemini,
            riskTier = highestTier,
            summaryReason = reason,
        )
    }

    /**
     * Command prefix helper for `ProceedAlwaysAndSave` (`git status`, `npm test`, etc.), returns null if compound or
     * dangerous.
     */
    fun safePrefixForAllowlist(command: String): String? {
        val a = analyze(command)
        if (a.segments.size != 1 || a.hasCommandSubstitution || a.hasRedirection || a.hasDangerousFlags) {
            return null
        }
        val tokens = tokenizeWhitespaceRespectingQuotes(a.segments.first())
        val prog = tokens.firstOrNull()?.substringAfterLast('/')?.trim().orEmpty()
        if (prog.isEmpty()) return null
        val sub = tokens.drop(1).firstOrNull { !it.startsWith("-") && !it.contains('/') && !it.contains('.') }
        return if (sub != null) "$prog $sub" else prog
    }

    fun splitChainedSegments(command: String): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        var inSingle = false
        var inDouble = false
        var escaped = false
        var i = 0
        while (i < command.length) {
            val c = command[i]
            if (escaped) {
                sb.append(c)
                escaped = false
                i++
                continue
            }
            if (c == '\\' && !inSingle) {
                sb.append(c)
                escaped = true
                i++
                continue
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle
                sb.append(c)
                i++
                continue
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble
                sb.append(c)
                i++
                continue
            }
            if (!inSingle && !inDouble) {
                val two = if (i + 1 < command.length) command.substring(i, i + 2) else ""
                if (two == "&&" || two == "||") {
                    val seg = sb.toString().trim()
                    if (seg.isNotEmpty()) out.add(seg)
                    sb.clear()
                    i += 2
                    continue
                }
                if (c == ';' || c == '|' || c == '\n') {
                    val seg = sb.toString().trim()
                    if (seg.isNotEmpty()) out.add(seg)
                    sb.clear()
                    i++
                    continue
                }
            }
            sb.append(c)
            i++
        }
        val tail = sb.toString().trim()
        if (tail.isNotEmpty()) out.add(tail)
        return out
    }

    fun detectCommandSubstitution(command: String): Boolean {
        var inSingle = false
        var escaped = false
        var i = 0
        while (i < command.length) {
            val c = command[i]
            if (escaped) {
                escaped = false
                i++
                continue
            }
            if (c == '\\' && !inSingle) {
                escaped = true
                i++
                continue
            }
            if (c == '\'') {
                inSingle = !inSingle
                i++
                continue
            }
            if (!inSingle) {
                if (c == '`') return true
                if (c == '$' && i + 1 < command.length && command[i + 1] == '(') return true
                if ((c == '<' || c == '>') && i + 1 < command.length && command[i + 1] == '(') return true
            }
            i++
        }
        return false
    }

    fun detectRedirection(command: String): Boolean {
        var inSingle = false
        var inDouble = false
        var escaped = false
        var i = 0
        while (i < command.length) {
            val c = command[i]
            if (escaped) {
                escaped = false
                i++
                continue
            }
            if (c == '\\' && !inSingle) {
                escaped = true
                i++
                continue
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle
                i++
                continue
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble
                i++
                continue
            }
            if (!inSingle && !inDouble && (c == '>' || c == '<')) {
                return true
            }
            i++
        }
        return false
    }

    internal fun extractRoot(segment: String): String? {
        val tokens = tokenizeWhitespaceRespectingQuotes(segment)
        var idx = 0
        while (idx < tokens.size) {
            val tok = tokens[idx]
            if (tok.contains('=') && !tok.startsWith("-") && !tok.startsWith("./") && !tok.startsWith("/")) {
                idx++
                continue
            }
            val clean = tok.substringAfterLast('/')
            if (clean in WRAPPER_ROOTS) {
                idx++
                while (idx < tokens.size && tokens[idx].startsWith("-")) idx++
                continue
            }
            if (clean in SHELL_WRAPPER_ROOTS) {
                val cIdx = tokens.drop(idx + 1).indexOfFirst { it == "-c" || it == "-lc" }
                if (cIdx >= 0 && idx + 1 + cIdx + 1 < tokens.size) {
                    return extractRoot(tokens[idx + 1 + cIdx + 1])
                }
            }
            return clean
        }
        return null
    }

    private fun tokenizeWhitespaceRespectingQuotes(segment: String): List<String> {
        val tokens = mutableListOf<String>()
        val cur = StringBuilder()
        var inSingle = false
        var inDouble = false
        var escaped = false
        for (c in segment) {
            if (escaped) {
                cur.append(c)
                escaped = false
                continue
            }
            if (c == '\\' && !inSingle) {
                escaped = true
                continue
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle
                continue
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble
                continue
            }
            if (!inSingle && !inDouble && c.isWhitespace()) {
                if (cur.isNotEmpty()) {
                    tokens.add(cur.toString())
                    cur.clear()
                }
            } else {
                cur.append(c)
            }
        }
        if (cur.isNotEmpty()) tokens.add(cur.toString())
        return tokens
    }

    private fun stripHeredocBodies(command: String): String {
        val markerRegex = Regex("""<<-?\s*['"]?([A-Za-z_][A-Za-z0-9_]*)['"]?""")
        val lines = command.lines()
        val out = mutableListOf<String>()
        var delimiter: String? = null
        for (line in lines) {
            if (delimiter != null) {
                if (line.trim() == delimiter) {
                    delimiter = null
                }
                continue
            }
            out.add(line)
            delimiter = markerRegex.find(line)?.groupValues?.getOrNull(1)
        }
        return out.joinToString("\n")
    }
}
