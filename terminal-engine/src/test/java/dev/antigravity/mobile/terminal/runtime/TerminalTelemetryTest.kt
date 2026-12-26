package dev.antigravity.mobile.terminal.runtime

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class TerminalTelemetryTest {

    @Test
    fun stripAnsi_removesEscapeAndControlSequences() {
        val raw = "\u001B[32mPASS\u001B[0m \u001B]0;title\u0007\r\nDone\u0007!"
        assertThat(TerminalTelemetry.stripAnsi(raw)).isEqualTo("PASS \nDone!")
    }

    @Test
    fun detectLocalhostUrls_extractsExplicitAndServerOutputs() {
        val transcript =
            """
            ${'\u001B'}[1mVITE v6.1.0${'\u001B'}[0m  ready in 220 ms
              ➜  Local:   http://localhost:5173/dashboard
            Serving HTTP on 0.0.0.0 port 8080 (http://0.0.0.0:8080/) ...
            API listening on 127.0.0.1:9001
            """
                .trimIndent()

        val detected = TerminalTelemetry.detectLocalhostUrls(transcript)
        assertThat(detected)
            .containsExactly("http://127.0.0.1:5173/dashboard", "http://127.0.0.1:8080/", "http://127.0.0.1:9001/")
    }
}
