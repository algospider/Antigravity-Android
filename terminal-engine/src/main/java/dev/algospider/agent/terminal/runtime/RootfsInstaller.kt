package dev.algospider.agent.terminal.runtime

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

data class ProotProbeResult(
    val supported: Boolean,
    val backend: String,
    val detail: String,
    val seccompEnabled: Boolean = false,
)

class RootfsInstaller(private val context: Context, private val httpClient: OkHttpClient) {

    @Volatile private var cachedSeccompSupported: Boolean? = null

    fun isProotRsSeccompSupported(): Boolean {
        cachedSeccompSupported?.let {
            return it
        }
        val result = probeProotSupport()
        return result.seccompEnabled
    }

    fun stageAssets(): File {
        val local = TerminalPaths.localDir(context)
        val bin = TerminalPaths.binDir(context)
        val procStubs = TerminalPaths.procStubsDir(context)
        TerminalPaths.selinuxEmptyDir(context)

        // Write LocalDesktop-style /proc stubs so Android SELinux gaps never break Linux tools
        val stubWrites =
            mapOf(
                File(local, "stat") to ProcStubs.STAT,
                File(local, "vmstat") to ProcStubs.VMSTAT,
                File(local, "fips_enabled") to ProcStubs.FIPS_ENABLED,
                File(procStubs, "cgroup") to ProcStubs.CGROUP,
                File(procStubs, "loadavg") to ProcStubs.LOADAVG,
                File(procStubs, "stat") to ProcStubs.STAT,
                File(procStubs, "uptime") to ProcStubs.UPTIME,
                File(procStubs, "version") to ProcStubs.VERSION,
                File(procStubs, "vmstat") to ProcStubs.VMSTAT,
                File(procStubs, "cap_last_cap") to ProcStubs.CAP_LAST_CAP,
                File(procStubs, "inotify_max_user_watches") to ProcStubs.INOTIFY_MAX_USER_WATCHES,
                File(procStubs, "pci_devices") to ProcStubs.PCI_DEVICES,
                File(procStubs, "fips_enabled") to ProcStubs.FIPS_ENABLED,
            )
        stubWrites.forEach { (file, text) ->
            if (!file.exists() || file.length() != text.length.toLong()) {
                file.writeText(text)
            }
        }

        val mappings =
            listOf(
                "terminal/setup.sh" to File(bin, "setup"),
                "terminal/sandbox.sh" to File(bin, "sandbox"),
                "terminal/init.sh" to File(bin, "init"),
                "terminal/utils.sh" to File(bin, "utils"),
                "terminal/vim.sh" to File(bin, "vim"),
                "terminal/xdg-open.sh" to File(bin, "xdg-open"),
                "terminal/universal_runner.sh" to File(bin, "universal_runner"),
                "terminal/termux-x11.sh" to File(bin, "termux-x11"),
            )
        mappings.forEach { (assetPath, dest) ->
            val bytes = context.assets.open(assetPath).use { it.readBytes() }
            if (!dest.exists() || !dest.readBytes().contentEquals(bytes)) {
                dest.writeBytes(bytes)
            }
            dest.setExecutable(true, true)
        }
        return File(bin, "setup")
    }

    /**
     * LocalDesktop pre-flight PRoot check using bundled `libproot_rs.so` + `libproot_rs_loader.so` +
     * `ld-linux-aarch64.so.1` before downloading rootfs archives.
     */
    fun probeProotSupport(): ProotProbeResult {
        val prootRs = TerminalPaths.prootRsBinary(context)
        val loader = TerminalPaths.prootRsLoader(context)
        if (prootRs != null && loader != null) {
            val probeDir = File(TerminalPaths.tmpDir(context), "proot-probe").apply { mkdirs() }
            val probeBin = File(probeDir, "ld-linux-aarch64.so.1")
            runCatching {
                if (!probeBin.exists() || probeBin.length() < 10_000) {
                    context.assets.open("terminal/ld-linux-aarch64.so.1").use { inp ->
                        FileOutputStream(probeBin).use { out -> inp.copyTo(out) }
                    }
                    probeBin.setExecutable(true, true)
                }
            }
            if (probeBin.exists()) {
                val runProbe = { disableSeccomp: Boolean ->
                    runCatching {
                            val pb =
                                ProcessBuilder(
                                        prootRs.absolutePath,
                                        "-r",
                                        probeDir.absolutePath,
                                        "-w",
                                        "/",
                                        "/ld-linux-aarch64.so.1",
                                        "--help",
                                    )
                                    .apply {
                                        redirectErrorStream(true)
                                        environment()["PROOT_LOADER"] = loader.absolutePath
                                        environment()["PROOT_TMP_DIR"] = TerminalPaths.tmpDir(context).absolutePath
                                        if (disableSeccomp) {
                                            environment()["PROOT_NO_SECCOMP"] = "1"
                                        } else {
                                            environment().remove("PROOT_NO_SECCOMP")
                                        }
                                    }
                            val p = pb.start()
                            val ok = p.waitFor(8, TimeUnit.SECONDS)
                            if (!ok) p.destroyForcibly()
                            val out = p.inputStream.bufferedReader().readText().take(240)
                            val code = if (ok) p.exitValue() else -1
                            ProotProbeResult(
                                supported = code == 0 || out.contains("Usage: ld.so"),
                                backend =
                                    if (disableSeccomp) "proot-rs (${prootRs.name})"
                                    else "proot-rs seccomp (${prootRs.name})",
                                detail = "exit=$code ${out.lineSequence().firstOrNull().orEmpty()}",
                                seccompEnabled = !disableSeccomp,
                            )
                        }
                        .getOrElse { err ->
                            ProotProbeResult(
                                supported = false,
                                backend = "proot-rs",
                                detail = err.message ?: "probe failed",
                                seccompEnabled = false,
                            )
                        }
                }
                val seccompRes = runProbe(false)
                if (seccompRes.supported) {
                    cachedSeccompSupported = true
                    return seccompRes
                }
                val legacyModeRes = runProbe(true)
                if (legacyModeRes.supported) {
                    cachedSeccompSupported = false
                    return legacyModeRes
                }
            }
        }
        val legacyProot = File(TerminalPaths.binDir(context), "proot")
        if (legacyProot.exists()) {
            return ProotProbeResult(true, "c-proot (fallback)", "Found ${legacyProot.absolutePath}")
        }
        return ProotProbeResult(
            supported = true,
            backend = if (prootRs != null) "proot-rs" else "c-proot (on-demand download)",
            detail = "Ready",
        )
    }

    suspend fun downloadHelpers(onProgress: (String) -> Unit) =
        withContext(Dispatchers.IO) {
            stageAssets()
            val probe = probeProotSupport()
            onProgress("Verified PRoot engine: ${probe.backend}")

            // Only download legacy C PRoot + talloc if bundled Rust PRoot (`libproot_rs.so`) isn't available for this
            // ABI.
            if (!TerminalPaths.hasNativeProotRs(context)) {
                val proot = File(TerminalPaths.binDir(context), "proot")
                if (!proot.exists() || proot.length() < 64_000) {
                    onProgress("Downloading PRoot helper binary...")
                    downloadToFile(TerminalPaths.prootUrl(), proot)
                    proot.setExecutable(true, true)
                }
                val talloc = File(TerminalPaths.libDir(context), "libtalloc.so.2")
                if (!talloc.exists() || talloc.length() < 16_000) {
                    onProgress("Downloading libtalloc helper...")
                    downloadToFile(TerminalPaths.tallocUrl(), talloc)
                }
            }

            val marker = TerminalPaths.setupMarker(context)
            val sb = TerminalPaths.sandboxDir(context)
            if (!marker.exists() && !File(sb, "bin/bash").exists() && !File(sb, "usr/bin/bash").exists()) {
                val staleTar = File(TerminalPaths.tmpDir(context), "sandbox.tar.gz")
                if (staleTar.exists() && staleTar.length() < 25L * 1024 * 1024) {
                    staleTar.delete()
                }
            }
        }

    fun resetSandbox() {
        runCatching { TerminalPaths.setupMarker(context).delete() }
        runCatching { File(TerminalPaths.localDir(context), ".setup_lock").deleteRecursively() }
        runCatching { TerminalPaths.sandboxDir(context).deleteRecursively() }
        runCatching { TerminalPaths.tmpDir(context).deleteRecursively() }
        stageAssets()
    }

    private fun downloadToFile(url: String, dest: File) {
        val temp = File(dest.parentFile, "${dest.name}.part")
        val req = Request.Builder().url(url).build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code} downloading ${dest.name}")
            }
            resp.body.byteStream().use { input -> FileOutputStream(temp).use { output -> input.copyTo(output) } }
        }
        if (dest.exists()) dest.delete()
        if (!temp.renameTo(dest)) {
            temp.copyTo(dest, overwrite = true)
            temp.delete()
        }
    }
}
