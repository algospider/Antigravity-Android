package dev.antigravity.mobile.terminal.runtime

/** Cleans ANSI escape sequences from PTY transcripts and detects running localhost URLs/ports. */
object TerminalTelemetry {

    private val ANSI_REGEX = Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]|\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)""")
    private val CONTROL_REGEX = Regex("""[\u0000-\u0008\u000B-\u001F\u007F]""")

    private val EXPLICIT_URL_REGEX =
        Regex(
            """https?://(?:127\.0\.0\.1|localhost|0\.0\.0\.0|\[::1\]):(\d{2,5})([^\s"'<>]*)""",
            RegexOption.IGNORE_CASE,
        )
    private val PYTHON_HTTP_REGEX =
        Regex("""Serving HTTP on (?:0\.0\.0\.0|127\.0\.0\.1|::) port (\d{2,5})""", RegexOption.IGNORE_CASE)
    private val GENERIC_LISTEN_REGEX =
        Regex(
            """(?:listening on|running on|started on|port)\s+(?:https?://)?(?:0\.0\.0\.0|127\.0\.0\.1|localhost)?:?(\d{2,5})\b""",
            RegexOption.IGNORE_CASE,
        )

    fun stripAnsi(raw: String): String =
        raw.replace(ANSI_REGEX, "").replace("\r\n", "\n").replace('\r', '\n').replace(CONTROL_REGEX, "")

    fun detectLocalhostUrls(text: String): List<String> {
        val clean = stripAnsi(text)
        val urls = linkedSetOf<String>()

        EXPLICIT_URL_REGEX.findAll(clean).forEach { match ->
            val port = match.groupValues[1].toIntOrNull() ?: return@forEach
            if (port in 80..65535) {
                val path = match.groupValues[2].trimEnd('.', ',', ';', ')')
                urls.add("http://127.0.0.1:$port$path")
            }
        }
        PYTHON_HTTP_REGEX.findAll(clean).forEach { match ->
            val port = match.groupValues[1].toIntOrNull() ?: return@forEach
            if (port in 80..65535) {
                urls.add("http://127.0.0.1:$port/")
            }
        }
        GENERIC_LISTEN_REGEX.findAll(clean).forEach { match ->
            val port = match.groupValues[1].toIntOrNull() ?: return@forEach
            if (port in 1024..65535) {
                urls.add("http://127.0.0.1:$port/")
            }
        }
        return urls.toList()
    }
}
