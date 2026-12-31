package dev.algospider.agent.terminal.runtime

import com.google.common.truth.Truth.assertThat
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TerminalModulesTest {

    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun `environment sanitizer blocks injection vars, scrubs secrets, and sets non-interactive env`() {
        val env =
            mutableMapOf(
                "PATH" to "/usr/bin",
                "LD_PRELOAD" to "/tmp/evil.so",
                "NODE_OPTIONS" to "--require=/tmp/hook.js",
                "OPENAI_API_KEY" to "sk-1234567890abcdef1234567890abcdef",
                "CUSTOM_VAR" to "ghp_1234567890abcdefghijklmnop",
                "SAFE_FLAG" to "1",
            )
        EnvironmentSanitizer.scrubHostProcessEnv(env, applyNonInteractive = true)

        assertThat(env).containsEntry("PATH", "/usr/bin")
        assertThat(env).containsEntry("SAFE_FLAG", "1")
        assertThat(env).containsEntry("PAGER", "cat")
        assertThat(env).containsEntry("GIT_TERMINAL_PROMPT", "0")
        assertThat(env).doesNotContainKey("LD_PRELOAD")
        assertThat(env).doesNotContainKey("NODE_OPTIONS")
        assertThat(env).doesNotContainKey("OPENAI_API_KEY")
        assertThat(env).doesNotContainKey("CUSTOM_VAR")

        val redacted =
            EnvironmentSanitizer.redactSecrets(
                "curl https://alice:s3cr3t@example.com -H ghp_1234567890abcdefghijklmnop"
            )
        assertThat(redacted).doesNotContain("s3cr3t")
        assertThat(redacted).doesNotContain("ghp_1234567890")
        assertThat(redacted).contains("<REDACTED>")
    }

    @Test
    fun `head tail buffer caps memory, snaps lines, and spills capture cleanly`() {
        val buf = HeadTailOutputBuffer(maxBytes = 256)
        val lines = (1..80).joinToString("\n") { i -> "line-$i-abcdef0123456789" } + "\n"
        val capture = tempFolder.newFile("capture.log")
        val drained =
            HeadTailOutputBuffer.drainStreamBounded(
                stream = ByteArrayInputStream(lines.toByteArray(StandardCharsets.UTF_8)),
                captureFile = capture,
                maxMemoryBytes = 256,
            )
        assertThat(drained.omittedBytes).isGreaterThan(0L)
        val formatted = drained.toFormattedText(savedCapturePath = capture.absolutePath)
        assertThat(formatted).contains("line-1-abcdef")
        assertThat(formatted).contains("line-80-abcdef")
        assertThat(formatted).contains("bytes omitted; full output saved to")

        val readBounded = HeadTailOutputBuffer.readFileBounded(capture, maxBytes = 256)
        assertThat(readBounded).contains("line-1-abcdef")
        assertThat(readBounded).contains("bytes omitted")
        assertThat(readBounded).contains("line-80-abcdef")

        // Verify direct append API too
        buf.appendLine("alpha")
        buf.appendLine("beta")
        assertThat(buf.toFormattedText()).contains("alpha\nbeta")
    }

    @Test
    fun `osc 633 parser handles chunked sequences and classifies prompt wait`() {
        val parser = Osc633StreamParser()
        val p1 = parser.feed("hello \u001B")
        val p2 = parser.feed("]633;A\u0007prompt\u001B]633;E;echo hi\\x3b echo ok\u0007")
        val p3 = parser.feed("\u001B]633;D;0\u0007done")

        assertThat(p1.cleanText + p2.cleanText + p3.cleanText).isEqualTo("hello promptdone")
        val allEvents = p1.events + p2.events + p3.events
        assertThat(allEvents)
            .containsExactly(
                Osc633Event.PromptStart,
                Osc633Event.CommandLine("echo hi; echo ok"),
                Osc633Event.CommandFinished(0),
            )
            .inOrder()

        assertThat(Osc633StreamParser.classifyPromptWait("Proceed? [y/N] ")).isEqualTo(PromptWaitConfidence.STRONG)
        assertThat(Osc633StreamParser.classifyPromptWait("Compiling file.kt\nBuild succeeded"))
            .isEqualTo(PromptWaitConfidence.NONE)
    }

    @Test
    fun `proot command builder builds non-interactive guest env and storage binds`() {
        val local = tempFolder.newFolder("local")
        val sandbox = tempFolder.newFolder("sandbox")
        val procs = tempFolder.newFolder("proc")
        val workDir = tempFolder.newFolder("ws")
        File(sandbox, "etc/ssl/certs").apply { mkdirs() }
        File(sandbox, "etc/ssl/certs/ca-certificates.crt").writeText("PEM")

        val envPairs =
            ProotCommandBuilder.buildProotGuestEnvPairs(
                workDir = workDir,
                localDir = local,
                sandboxDir = sandbox,
                cpuCores = 4,
                seccompFast = true,
                gpuEnabled = true,
                nonInteractive = true,
            )
        assertThat(envPairs).contains("UV_THREADPOOL_SIZE=4")
        assertThat(envPairs).contains("TERM=dumb")
        assertThat(envPairs).contains("PAGER=cat")
        assertThat(envPairs).contains("SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt")
        assertThat(envPairs).contains("ANTIGRAVITY_GPU_ENABLED=true")

        val args =
            ProotCommandBuilder.assembleProotRsArgs(
                prootRsPath = "/data/app/lib/libproot_rs.so",
                sandboxPath = sandbox.absolutePath,
                homePath = "/data/local/home",
                shmPath = "/data/local/shm",
                prootTmpPath = "/data/local/ptmp",
                selinuxEmptyPath = "/data/local/se",
                procStubsDir = procs,
                privateDirPath = tempFolder.root.absolutePath,
                workDirPath = workDir.absolutePath,
                storageMappings = listOf(ProotBindMapping("/storage/emulated/0", "/sdcard")),
                gpuEnabled = false,
                guestEnv = listOf("CI=true"),
                guestCommandArgs = listOf("/bin/bash", "-c", "echo ok"),
            )
        assertThat(args).contains("--bind=/storage/emulated/0:/sdcard")
        assertThat(args).contains("/usr/bin/env")
        assertThat(args.takeLast(3)).containsExactly("/bin/bash", "-c", "echo ok").inOrder()
    }

    @Test
    fun `proot command builder binds both user-0 and data-data private aliases and worker fails closed on bad cwd`() {
        val aliases = ProotCommandBuilder.collectPrivateDirAliases("/data/user/0/dev.algospider.agent.debug") { true }
        assertThat(aliases)
            .containsExactly("/data/user/0/dev.algospider.agent.debug", "/data/data/dev.algospider.agent.debug")
            .inOrder()

        val args =
            ProotCommandBuilder.assembleProotRsArgs(
                prootRsPath = "/data/app/lib/libproot_rs.so",
                sandboxPath = "/tmp/sandbox",
                homePath = "/tmp/home",
                shmPath = "/tmp/shm",
                prootTmpPath = "/tmp/ptmp",
                selinuxEmptyPath = "/tmp/se",
                procStubsDir = tempFolder.newFolder("procs"),
                privateDirPath = "/data/user/0/dev.algospider.agent.debug",
                workDirPath = "/data/data/dev.algospider.agent.debug/files/workspaces/demo",
                storageMappings = emptyList(),
                gpuEnabled = false,
                guestEnv = emptyList(),
                guestCommandArgs = listOf("/bin/bash", "-c", "pwd"),
                pathExists = { true },
            )
        assertThat(args)
            .contains("--bind=/data/user/0/dev.algospider.agent.debug:/data/user/0/dev.algospider.agent.debug")
        assertThat(args).contains("--bind=/data/data/dev.algospider.agent.debug:/data/data/dev.algospider.agent.debug")

        assertThat(
                WarmWorkerProtocol.coversPath(
                    workDir = File("/data/data/dev.algospider.agent.debug/files/workspaces/demo"),
                    workerBoundWorkDir = "/data/user/0/dev.algospider.agent.debug/files/local/home",
                    privateDir = File("/data/user/0/dev.algospider.agent.debug"),
                    storageAllowed = false,
                    pathExists = { true },
                )
            )
            .isTrue()

        val workerScript = WarmWorkerProtocol.buildWorkerScript("/tmp/worker")
        assertThat(workerScript).contains("working directory not accessible in sandbox")
        assertThat(workerScript).doesNotContain("|| cd /home")
    }

    @Test
    fun `guest container config removes legacy per-package shims and provisions policy-rc-d, dpkg hook, and CA bundle`() {
        val sandbox = tempFolder.newFolder("rootfs")
        val caDir = tempFolder.newFolder("android_cacerts")
        File(caDir, "01419da9.0")
            .writeText(
                """
                -----BEGIN CERTIFICATE-----
                MIIBFAKECERTDATA==
                -----END CERTIFICATE-----
                Subject: C=US
                """
                    .trimIndent() + "\n"
            )

        val usrLocalBin = File(sandbox, "usr/local/bin").apply { mkdirs() }
        val usrLocalSbin = File(sandbox, "usr/local/sbin").apply { mkdirs() }
        // Legacy per-package & duplicate shims from older builds must be cleaned up uniformly
        File(usrLocalBin, "python").writeText("#!/bin/sh\necho old\n")
        File(usrLocalBin, "pip").writeText("#!/bin/sh\necho old\n")
        File(usrLocalBin, "apt-get").writeText("#!/bin/sh\necho old\n")
        File(usrLocalSbin, "dpkg").writeText("#!/bin/sh\necho old\n")

        GuestToolchainShims.prepareSandboxContainer(sandboxDir = sandbox, caSourceDirs = listOf(caDir))

        assertThat(File(usrLocalBin, "python").exists()).isFalse()
        assertThat(File(usrLocalBin, "pip").exists()).isFalse()
        assertThat(File(usrLocalBin, "apt-get").exists()).isFalse()
        assertThat(File(usrLocalSbin, "dpkg").exists()).isFalse()

        val policyRc = File(sandbox, "usr/sbin/policy-rc.d")
        assertThat(policyRc.isFile).isTrue()
        assertThat(policyRc.canExecute()).isTrue()
        assertThat(policyRc.readText()).contains("exit 101")

        val aptConf = File(sandbox, "etc/apt/apt.conf.d/99proot-sandbox").readText()
        assertThat(aptConf).contains("DPkg::Pre-Invoke")
        assertThat(aptConf).contains("Dir::Bin::dpkg \"/usr/local/bin/dpkg\"")
        assertThat(File(usrLocalBin, "dpkg").canExecute()).isTrue()
        assertThat(File(usrLocalBin, "sudo").canExecute()).isTrue()

        val caBundle = File(sandbox, "etc/ssl/certs/ca-certificates.crt")
        assertThat(caBundle.isFile).isTrue()
        assertThat(caBundle.readText()).contains("-----BEGIN CERTIFICATE-----")
        assertThat(caBundle.readText()).doesNotContain("Subject:")
    }
}
