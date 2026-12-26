package dev.antigravity.mobile.browser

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
}
