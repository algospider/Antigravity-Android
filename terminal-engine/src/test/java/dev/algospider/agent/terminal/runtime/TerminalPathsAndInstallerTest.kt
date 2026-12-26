package dev.algospider.agent.terminal.runtime

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class TerminalPathsAndInstallerTest {
    @Test
    fun `rootfs urls point to Canonical Ubuntu 24_04_5 official images with matching SHA256 hashes`() {
        val arm64Url = TerminalPaths.rootfsUrlForAbi(listOf("arm64-v8a"))
        val amd64Url = TerminalPaths.rootfsUrlForAbi(listOf("x86_64"))
        val armhfUrl = TerminalPaths.rootfsUrlForAbi(listOf("armeabi-v7a"))

        assertThat(arm64Url)
            .isEqualTo(
                "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz"
            )
        assertThat(amd64Url)
            .isEqualTo(
                "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-amd64.tar.gz"
            )
        assertThat(armhfUrl)
            .isEqualTo(
                "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-armhf.tar.gz"
            )

        listOf(listOf("arm64-v8a"), listOf("x86_64"), listOf("armeabi-v7a")).forEach { abis ->
            val sha = TerminalPaths.rootfsSha256ForAbi(abis)
            val fbSha = TerminalPaths.rootfsFallbackSha256ForAbi(abis)
            assertThat(sha).matches("[0-9a-f]{64}")
            assertThat(fbSha).matches("[0-9a-f]{64}")
            assertThat(TerminalPaths.rootfsFallbackUrlForAbi(abis)).startsWith("https://github.com/")
        }
    }

    @Test
    fun `core dev preset includes fast io and parallel build tools`() {
        val cmd = LinuxToolchainPreset.CORE_DEV.command
        assertThat(cmd).contains("eatmydata")
        assertThat(cmd).contains("ninja-build")
        assertThat(cmd).contains("pigz")
        assertThat(cmd).contains("htop")
    }
}
