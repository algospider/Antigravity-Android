package dev.algospider.agent.terminal.runtime

import com.google.common.truth.Truth.assertThat
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Base64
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
    fun `core dev and gpu compute presets include high performance allocators and vulkan packages`() {
        val coreCmd = LinuxToolchainPreset.CORE_DEV.command
        assertThat(coreCmd).contains("eatmydata")
        assertThat(coreCmd).contains("ninja-build")
        assertThat(coreCmd).contains("pigz")
        assertThat(coreCmd).contains("libjemalloc2")
        assertThat(coreCmd).contains("ccache")
        assertThat(coreCmd).contains("zstd")

        val gpuCmd = LinuxToolchainPreset.GPU_COMPUTE.command
        assertThat(gpuCmd).contains("vulkan-tools")
        assertThat(gpuCmd).contains("mesa-vulkan-drivers")
        assertThat(gpuCmd).contains("mesa-opencl-icd")
        assertThat(gpuCmd).contains("pocl-opencl-icd")
        assertThat(gpuCmd).contains("clinfo")
    }

    @Test
    fun `warm worker protocol encodes dispatch lines, parses completions, and validates path coverage`() {
        val line = WarmWorkerProtocol.formatDispatchLine("r7", "/tmp/work dir", "echo 'hi'\nls -la")
        assertThat(line.count { it == '\n' }).isEqualTo(1)
        val parts = line.trimEnd('\n').split(' ')
        assertThat(parts).hasSize(3)
        assertThat(parts[0]).isEqualTo("r7")
        assertThat(String(Base64.getDecoder().decode(parts[1]), StandardCharsets.UTF_8)).isEqualTo("/tmp/work dir")
        assertThat(String(Base64.getDecoder().decode(parts[2]), StandardCharsets.UTF_8)).isEqualTo("echo 'hi'\nls -la")

        assertThat(WarmWorkerProtocol.parseDoneLine("__AG_DONE__ r7 0")).isEqualTo("r7" to 0)
        assertThat(WarmWorkerProtocol.parseDoneLine("__AG_DONE__ r9 127")).isEqualTo("r9" to 127)
        assertThat(WarmWorkerProtocol.parseDoneLine("random output")).isNull()

        val privateDir = File("/tmp/app_private")
        assertThat(
                WarmWorkerProtocol.coversPath(
                    File("/tmp/app_private/workspaces/demo/sub"),
                    "/tmp/ws",
                    privateDir,
                    storageAllowed = false,
                )
            )
            .isTrue()
        assertThat(
                WarmWorkerProtocol.coversPath(
                    File("/sdcard/Projects/demo"),
                    "/tmp/ws",
                    privateDir,
                    storageAllowed = false,
                )
            )
            .isFalse()
        assertThat(
                WarmWorkerProtocol.coversPath(
                    File("/sdcard/Projects/demo"),
                    "/tmp/ws",
                    privateDir,
                    storageAllowed = true,
                )
            )
            .isTrue()

        val script = WarmWorkerProtocol.buildWorkerScript("/tmp/o'hare/worker")
        assertThat(script).contains(WarmWorkerProtocol.READY_MARKER)
        assertThat(script).contains("kill_tree")
        assertThat(script).contains("/tmp/o'\"'\"'hare/worker")

        val okDiag =
            ShellDiagnosticEntry(
                id = "1",
                timestampMs = 1L,
                runtimePath = "warm-proot-rs",
                workDir = "/ws",
                command = "echo ok",
                exitCode = 0,
                timedOut = false,
                durationMs = 12L,
                errorSummary = "",
                outputPreview = "ok",
            )
        val failDiag = okDiag.copy(id = "2", exitCode = 127, errorSummary = "cmd not found")
        assertThat(okDiag.failed).isFalse()
        assertThat(failDiag.failed).isTrue()
    }
}
