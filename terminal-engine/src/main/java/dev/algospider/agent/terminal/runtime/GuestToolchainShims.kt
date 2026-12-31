package dev.algospider.agent.terminal.runtime

import android.content.Context
import android.system.Os
import java.io.File

/**
 * Configures container-wide OS defaults for Ubuntu PRoot (`apt`/`dpkg` hooks, `policy-rc.d` daemon guard, non-setuid
 * `sudo`, system CA bundle bootstrap, and PEP 668 config) without per-package binary hacks.
 */
internal class GuestToolchainShims(private val context: Context, private val onSyncDns: () -> Unit) {

    @Volatile private var prepared = false

    fun invalidate() {
        prepared = false
    }

    fun ensurePrepared() {
        val sandbox = TerminalPaths.sandboxDir(context)
        if (!TerminalPaths.isSandboxReady(context)) return
        val usrLocalBin = File(sandbox, "usr/local/bin")
        val hasPolicyRc = File(sandbox, "usr/sbin/policy-rc.d").exists()
        val hasCaBundle = File(sandbox, "etc/ssl/certs/ca-certificates.crt").let { it.isFile && it.length() > 64L }
        val hasNetFix = File(sandbox, "usr/local/lib/antigravity-netfix.cjs").isFile
        val hasLegacyPerPkgShims =
            File(usrLocalBin, "python").exists() ||
                File(usrLocalBin, "pip").exists() ||
                File(usrLocalBin, "apt-get").exists()
        if (
            prepared &&
                hasPolicyRc &&
                hasCaBundle &&
                hasNetFix &&
                File(usrLocalBin, "dpkg").exists() &&
                !hasLegacyPerPkgShims
        ) {
            return
        }

        runCatching {
            val home = TerminalPaths.homeDir(context)
            listOf(".local/bin", ".npm-global/bin", ".cargo/bin", "go/bin", ".ccache").forEach { sub ->
                File(home, sub).mkdirs()
            }
            runCatching { Os.chmod(TerminalPaths.shmDir(context).absolutePath, 1023 /* 01777 */) }

            val resolvConf = File(sandbox, "etc/resolv.conf")
            if (!resolvConf.exists() || resolvConf.length() < 8L) {
                onSyncDns()
            }

            prepareSandboxContainer(sandboxDir = sandbox)
            runCatching { Os.chmod(File(sandbox, "tmp").absolutePath, 1023 /* 01777 */) }
            runCatching { Os.chmod(File(sandbox, "var/tmp").absolutePath, 1023 /* 01777 */) }
            prepared = true
        }
    }

    fun scanInstalledToolchains(): Set<LinuxToolchainPreset> {
        if (!TerminalPaths.isSandboxReady(context)) return emptySet()
        val sb = TerminalPaths.sandboxDir(context)
        return buildSet {
            if (
                File(sb, "usr/bin/git").exists() &&
                    (File(sb, "usr/bin/python3").exists() || File(sb, "usr/bin/gcc").exists())
            ) {
                add(LinuxToolchainPreset.CORE_DEV)
            }
            if (File(sb, "usr/bin/vulkaninfo").exists() && File(sb, "usr/bin/clinfo").exists()) {
                add(LinuxToolchainPreset.GPU_COMPUTE)
            }
            if (
                File(sb, "usr/bin/pip3").exists() &&
                    (File(sb, "usr/bin/pytest").exists() || File(sb, "usr/lib/python3/dist-packages/numpy").exists())
            ) {
                add(LinuxToolchainPreset.PYTHON_LIBRARIES)
            }
            if (File(sb, "usr/bin/go").exists() && File(sb, "usr/bin/rustc").exists()) {
                add(LinuxToolchainPreset.GO_RUST)
            }
        }
    }

    companion object {
        private val DEFAULT_ANDROID_CA_DIRS =
            listOf(File("/apex/com.android.conscrypt/cacerts"), File("/system/etc/security/cacerts"))
        private val LEGACY_SHIM_PATHS =
            listOf(
                "usr/local/bin/python",
                "usr/local/bin/pip",
                "usr/local/bin/apt",
                "usr/local/bin/apt-get",
                "usr/local/sbin/apt",
                "usr/local/sbin/apt-get",
                "usr/local/sbin/dpkg",
            )
        private val BEGIN_CERT = "-----BEGIN CERTIFICATE-----"
        private val END_CERT = "-----END CERTIFICATE-----"

        /**
         * Configures container-wide APT/DPKG hooks, `policy-rc.d`, runtime mountpoints, system TLS trust, and
         * non-setuid `sudo` inside [sandboxDir], cleaning out any legacy per-package wrappers.
         */
        internal fun prepareSandboxContainer(sandboxDir: File, caSourceDirs: List<File> = DEFAULT_ANDROID_CA_DIRS) {
            listOf(
                    "dev/dri",
                    "dev/dma_heap",
                    "sys/dev/char",
                    "sdcard",
                    "mnt/sdcard",
                    "storage/emulated/0",
                    "storage/self/primary",
                    "android",
                    "tmp",
                    "var/tmp",
                    "run",
                    "var/log/apt",
                    "var/lib/apt/lists/partial",
                    "var/cache/apt/archives/partial",
                    "etc/ssl/certs",
                    "usr/sbin",
                    "usr/local/bin",
                    "usr/local/lib",
                )
                .forEach { sub -> File(sandboxDir, sub).mkdirs() }

            // Clean up legacy per-package or duplicate wrappers so APT/dpkg run cleanly via Debian's native config.
            LEGACY_SHIM_PATHS.forEach { rel ->
                val target = File(sandboxDir, rel)
                target.delete()
                File(target.parentFile, ".proot-meta-file.${target.name}.meta").delete()
            }

            val aptConfD = File(sandboxDir, "etc/apt/apt.conf.d").apply { mkdirs() }
            File(aptConfD, "99proot-sandbox")
                .writeText(
                    """
                    APT::Sandbox::User "root";
                    DPkg::Pre-Invoke { "find /var/lib/dpkg -maxdepth 1 -xtype l -delete 2>/dev/null || true"; };
                    Dir::Bin::dpkg "/usr/local/bin/dpkg";
                    """
                        .trimIndent() + "\n"
                )
            File(aptConfD, "99norecommends")
                .writeText("APT::Install-Recommends \"false\";\nAPT::Install-Suggests \"false\";\n")
            File(aptConfD, "99fast-android")
                .writeText(
                    """
                    Acquire::Queue-Mode "host";
                    Acquire::Retries "3";
                    Acquire::Languages "none";
                    Acquire::http::Pipeline-Depth "5";
                    DPkg::Options { "--force-unsafe-io"; "--force-confold"; };
                    """
                        .trimIndent() + "\n"
                )

            val dpkgCfgD = File(sandboxDir, "etc/dpkg/dpkg.cfg.d").apply { mkdirs() }
            File(dpkgCfgD, "01-fast-android")
                .writeText(
                    """
                    force-unsafe-io
                    path-exclude=/usr/share/doc/*
                    path-exclude=/usr/share/man/*
                    path-exclude=/usr/share/groff/*
                    path-exclude=/usr/share/info/*
                    path-exclude=/usr/share/lintian/*
                    path-exclude=/usr/share/linda/*
                    path-exclude=/usr/share/locale/*
                    path-include=/usr/share/locale/en*
                    """
                        .trimIndent() + "\n"
                )

            val pipConf = File(sandboxDir, "etc/pip.conf")
            if (!pipConf.exists()) {
                pipConf.parentFile?.mkdirs()
                pipConf.writeText("[global]\nbreak-system-packages = true\n")
            }

            // Standard container policy: prevent package maintainer scripts from starting services on missing PID 1.
            File(sandboxDir, "usr/sbin/policy-rc.d").apply {
                writeText("#!/bin/sh\nexit 101\n")
                setExecutable(true, false)
            }

            val usrLocalBin = File(sandboxDir, "usr/local/bin")
            File(usrLocalBin, "sudo").apply {
                writeText(
                    """
                    #!/bin/sh
                    while [ ${'$'}# -gt 0 ]; do
                        case "${'$'}1" in
                            -E|-H|-n|-S|-k|-b|-P|-A|--preserve-env|--non-interactive) shift ;;
                            -u|-g) shift 2 2>/dev/null || shift ;;
                            --) shift; break ;;
                            -*) shift ;;
                            *) break ;;
                        esac
                    done
                    [ ${'$'}# -gt 0 ] || exit 0
                    exec "${'$'}@"
                    """
                        .trimIndent() + "\n"
                )
                setExecutable(true, false)
            }

            // Universal dpkg wrapper ensures direct `dpkg -i` also scrubs C-PRoot link2symlink chains & uses eatmydata.
            File(usrLocalBin, "dpkg").apply {
                writeText(
                    """
                    #!/bin/sh
                    db=/var/lib/dpkg
                    if [ -d "${'$'}db" ]; then
                        for f in "${'$'}db"/.l2s.*; do [ -L "${'$'}f" ] && [ ! -e "${'$'}f" ] && rm -f "${'$'}f" 2>/dev/null; done
                        for f in "${'$'}db"/*-old "${'$'}db"/*-new; do [ -L "${'$'}f" ] && [ ! -e "${'$'}f" ] && rm -f "${'$'}f" 2>/dev/null; done
                        for f in "${'$'}db"/.l2s.*.*; do
                            [ -f "${'$'}f" ] || continue
                            b=${'$'}{f##*/}
                            [ -e "${'$'}db/${'$'}{b%.*}" ] || rm -f "${'$'}f" 2>/dev/null
                        done
                    fi
                    if [ -x /usr/bin/eatmydata ] && [ "${'$'}{ANTIGRAVITY_NO_EATMYDATA:-0}" != "1" ]; then
                        exec /usr/bin/eatmydata /usr/bin/dpkg "${'$'}@"
                    fi
                    exec /usr/bin/dpkg "${'$'}@"
                    """
                        .trimIndent() + "\n"
                )
                setExecutable(true, false)
            }

            syncSystemCaBundle(sandboxDir, caSourceDirs)

            // Guard Node.js `os.networkInterfaces()` / libuv netlink calls blocked by Android SELinux (EACCES 13).
            File(sandboxDir, "usr/local/lib/antigravity-netfix.cjs")
                .writeText(
                    """
                    'use strict';
                    try {
                      const os = require('node:os');
                      const orig = os.networkInterfaces;
                      os.networkInterfaces = function networkInterfacesSafe() {
                        try {
                          return orig.call(os);
                        } catch (_) {
                          return {
                            lo: [{
                              address: '127.0.0.1',
                              netmask: '255.0.0.0',
                              family: 'IPv4',
                              mac: '00:00:00:00:00:00',
                              internal: true,
                              cidr: '127.0.0.1/8',
                            }],
                          };
                        }
                      };
                    } catch (_) {}
                    """
                        .trimIndent() + "\n"
                )
        }

        /**
         * Bootstraps `/etc/ssl/certs/ca-certificates.crt` from Android's system CA PEM store when Ubuntu's
         * `ca-certificates` bundle is not yet installed so curl, git, pip, npm, cargo, go, and https apt repos work out
         * of the box without interfering once `ca-certificates` is installed later.
         */
        internal fun syncSystemCaBundle(sandboxDir: File, caSourceDirs: List<File> = DEFAULT_ANDROID_CA_DIRS): Boolean {
            val certsDir = File(sandboxDir, "etc/ssl/certs").apply { mkdirs() }
            val bundleFile = File(certsDir, "ca-certificates.crt")
            if (bundleFile.isFile && bundleFile.length() > 64L) return false

            val sourceDir =
                caSourceDirs.firstOrNull { dir -> dir.isDirectory && (dir.listFiles()?.any { it.isFile } == true) }
                    ?: return false

            val pemBlocks = StringBuilder()
            sourceDir
                .listFiles()
                ?.sortedBy { it.name }
                ?.forEach { file ->
                    if (!file.isFile) return@forEach
                    val raw = runCatching { file.readText() }.getOrNull() ?: return@forEach
                    var cursor = 0
                    while (true) {
                        val start = raw.indexOf(BEGIN_CERT, cursor)
                        if (start < 0) break
                        val end = raw.indexOf(END_CERT, start)
                        if (end < 0) break
                        val tail = end + END_CERT.length
                        pemBlocks.append(raw, start, tail).append('\n')
                        cursor = tail
                    }
                }
            if (pemBlocks.isEmpty()) return false
            bundleFile.writeText(pemBlocks.toString())
            return true
        }
    }
}
