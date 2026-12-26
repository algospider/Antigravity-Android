package dev.algospider.agent.browser

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class BrowserUrlPolicyTest {

    @Test
    fun normalizeUserInput_handlesLocalhostExternalAndBlank() {
        assertThat(BrowserUrlPolicy.normalizeUserInput("")).isEqualTo("about:blank")
        assertThat(BrowserUrlPolicy.normalizeUserInput("  about:blank ")).isEqualTo("about:blank")
        assertThat(BrowserUrlPolicy.normalizeUserInput("localhost:3000")).isEqualTo("http://localhost:3000")
        assertThat(BrowserUrlPolicy.normalizeUserInput("127.0.0.1:8080/app")).isEqualTo("http://127.0.0.1:8080/app")
        assertThat(BrowserUrlPolicy.normalizeUserInput("example.com/docs")).isEqualTo("https://example.com/docs")
    }

    @Test
    fun isAllowedNavigation_blocksUnsafeSchemes() {
        assertThat(BrowserUrlPolicy.isAllowedNavigation("http://127.0.0.1:8080/")).isTrue()
        assertThat(BrowserUrlPolicy.isAllowedNavigation("https://developer.android.com")).isTrue()
        assertThat(BrowserUrlPolicy.isAllowedNavigation("about:blank")).isTrue()

        assertThat(BrowserUrlPolicy.isAllowedNavigation("javascript:alert(1)")).isFalse()
        assertThat(BrowserUrlPolicy.isAllowedNavigation("file:///etc/passwd")).isFalse()
        assertThat(BrowserUrlPolicy.isAllowedNavigation("content://settings/secure")).isFalse()
        assertThat(BrowserUrlPolicy.isAllowedNavigation("data:text/html,<h1>x</h1>")).isFalse()
    }

    @Test
    fun workspacePreviewServer_servesFilesAndDarkStyled404Html() {
        val dir = java.nio.file.Files.createTempDirectory("preview_srv_test").toFile()
        val server = WorkspacePreviewServer { dir }
        try {
            java.io.File(dir, "hello.html").writeText("<h1>hi</h1>")
            val url = server.ensureStarted()

            val okConn = java.net.URL("${url}hello.html").openConnection() as java.net.HttpURLConnection
            assertThat(okConn.responseCode).isEqualTo(200)
            assertThat(okConn.inputStream.bufferedReader().readText()).contains("<h1>hi</h1>")
            okConn.disconnect()

            val missingConn = java.net.URL("${url}index.html").openConnection() as java.net.HttpURLConnection
            assertThat(missingConn.responseCode).isEqualTo(404)
            val errHtml = missingConn.errorStream.bufferedReader().readText()
            assertThat(errHtml).contains("#0e1117")
            assertThat(errHtml).contains("404 Not Found: index.html")
            missingConn.disconnect()
        } finally {
            server.stop()
            dir.deleteRecursively()
        }
    }
}
