package dev.algospider.agent.terminal.runtime

/**
 * Environment sanitization, secret redaction, and non-interactive command defaults for host and sandbox execution.
 */
object EnvironmentSanitizer {

    /** Environment variables that alter dynamic linker or runtime code injection on host execution. */
    val BLOCKED_EXECUTION_ENVS: Set<String> =
        setOf(
            "LD_PRELOAD",
            "LD_LIBRARY_PATH",
            "DYLD_INSERT_LIBRARIES",
            "DYLD_LIBRARY_PATH",
            "NODE_OPTIONS",
            "PYTHONPATH",
            "PYTHONSTARTUP",
            "PERL5OPT",
            "RUBYOPT",
            "BASH_ENV",
            "ENV",
            "CDPATH",
            "IFS",
            "JAVA_TOOL_OPTIONS",
            "_JAVA_OPTIONS",
            "DOTNET_STARTUP_HOOKS",
            "GIT_EXTERNAL_DIFF",
            "GIT_EXEC_PATH",
        )

    private val SENSITIVE_NAME_PATTERNS: List<Regex> =
        listOf(
            Regex(
                """(?:^|_)(?:API_KEY|SECRET|TOKEN|PASSWORD|PASSWD|PRIVATE_KEY|CREDENTIAL|AUTH)$""",
                RegexOption.IGNORE_CASE,
            ),
            Regex(
                """^(?:AWS_SECRET_ACCESS_KEY|AWS_SESSION_TOKEN|GITHUB_TOKEN|GH_TOKEN|OPENAI_API_KEY|ANTHROPIC_API_KEY|GEMINI_API_KEY)$""",
                RegexOption.IGNORE_CASE,
            ),
        )

    private val SECRET_VALUE_PATTERNS: List<Regex> =
        listOf(
            Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----"""),
            Regex("""\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9_]{16,}\b"""),
            Regex("""\bgithub_pat_[A-Za-z0-9_]{20,}\b"""),
            Regex("""\bAIzaSy[A-Za-z0-9_-]{20,}\b"""),
            Regex("""\bAKIA[0-9A-Z]{16}\b"""),
            Regex("""\bsk-[A-Za-z0-9_-]{20,}\b"""),
            Regex("""\bsk_(?:live|test)_[A-Za-z0-9]{16,}\b"""),
            Regex("""\bxox[abpr]-[A-Za-z0-9-]{12,}\b"""),
            Regex("""eyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{8,}"""),
            Regex("""(https?://[^:\s/@]+:)[^@\s/]+(@)"""),
        )

    /** Non-interactive defaults for automated headless shell commands (prevents interactive pagers). */
    val NON_INTERACTIVE_ENV: Map<String, String> =
        linkedMapOf(
            "TERM" to "dumb",
            "NO_COLOR" to "1",
            "COLORTERM" to "",
            "PAGER" to "cat",
            "GIT_PAGER" to "cat",
            "GH_PAGER" to "cat",
            "SYSTEMD_PAGER" to "cat",
            "GIT_TERMINAL_PROMPT" to "0",
            "GIT_EDITOR" to "false",
            "GIT_SEQUENCE_EDITOR" to "false",
            "DEBIAN_FRONTEND" to "noninteractive",
            "APT_LISTCHANGES_FRONTEND" to "none",
            "CARGO_TERM_PROGRESS_WHEN" to "never",
            "PIP_NO_INPUT" to "1",
            "PIP_PROGRESS_BAR" to "off",
            "CI" to "true",
        )

    fun isSensitiveEnvName(name: String): Boolean = SENSITIVE_NAME_PATTERNS.any { it.containsMatchIn(name) }

    fun isSensitiveEnvValue(value: String): Boolean = SECRET_VALUE_PATTERNS.any { it.containsMatchIn(value) }

    /** Replaces known secret patterns inside diagnostics, logs, or UI command previews. */
    fun redactSecrets(text: String): String {
        if (text.isEmpty()) return text
        var out = text
        SECRET_VALUE_PATTERNS.forEachIndexed { idx, pattern ->
            out =
                if (idx == SECRET_VALUE_PATTERNS.lastIndex) {
                    pattern.replace(out, "$1<REDACTED>$2")
                } else {
                    pattern.replace(out, "<REDACTED>")
                }
        }
        return out
    }

    /**
     * Scrubs unsafe injection variables and leaked credential variables from a host [ProcessBuilder.environment] map,
     * keeping [preserveKeys] explicitly requested by the caller and optionally applying [NON_INTERACTIVE_ENV].
     */
    fun scrubHostProcessEnv(
        env: MutableMap<String, String>,
        preserveKeys: Set<String> = emptySet(),
        applyNonInteractive: Boolean = true,
    ) {
        val iterator = env.entries.iterator()
        while (iterator.hasNext()) {
            val (key, value) = iterator.next()
            if (key in preserveKeys) continue
            if (key in BLOCKED_EXECUTION_ENVS || isSensitiveEnvName(key) || isSensitiveEnvValue(value)) {
                iterator.remove()
            }
        }
        if (applyNonInteractive) {
            NON_INTERACTIVE_ENV.forEach { (k, v) -> env[k] = v }
        }
    }
}
