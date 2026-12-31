package dev.algospider.agent.terminal.runtime

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.system.Os
import java.io.File

/**
 * Pure, testable command and environment assembler for host `/system/bin/sh`, Rust `proot-rs`, legacy C `proot`, and
 * interactive PTY sessions. Consolidates storage bind resolution, `/proc` stubs, Adreno GPU binds, non-interactive env
 * hardening, and secret scrubbing in one place.
 */
internal class ProotCommandBuilder(
    private val context: Context,
    private val installer: RootfsInstaller,
    private val shims: GuestToolchainShims,
    private val hasStorageAccessProvider: () -> Boolean,
) {

    fun buildCommandProcessBuilder(workDir: File, command: String, preferUbuntu: Boolean? = null): ProcessBuilder {
        val wantsUbuntu = preferUbuntu ?: true
        val useProot = wantsUbuntu && TerminalPaths.isSandboxReady(context)
        return if (useProot) {
            buildProotProcessBuilder(workDir, command)
        } else {
            ProcessBuilder("/system/bin/sh", "-c", command).apply {
                directory(workDir)
                val env = environment()
                EnvironmentSanitizer.scrubHostProcessEnv(env, applyNonInteractive = true)
                env["HOME"] = workDir.absolutePath
                env["TMPDIR"] = TerminalPaths.tmpDir(context).absolutePath
                env["LANG"] = "C.UTF-8"
                env["WORKSPACE"] = workDir.absolutePath
                env["LOCAL"] = TerminalPaths.localDir(context).absolutePath
            }
        }
    }

    fun buildProotRsProcessBuilder(
        workDir: File,
        guestCommandArgs: List<String>,
        nonInteractive: Boolean = true,
    ): ProcessBuilder? {
        installer.stageAssets()
        shims.ensurePrepared()
        val localDir = TerminalPaths.localDir(context)
        val procStubs = TerminalPaths.procStubsDir(context)
        val sandbox = TerminalPaths.sandboxDir(context)
        val home = TerminalPaths.homeDir(context)
        val shmDir = TerminalPaths.shmDir(context)
        runCatching { Os.chmod(shmDir.absolutePath, 1023 /* 01777 */) }
        val prootTmp = TerminalPaths.prootTmpDir(context)
        val privateDir = context.filesDir?.parentFile
        val prootRs = TerminalPaths.prootRsBinary(context) ?: return null
        val prootLoader = TerminalPaths.prootRsLoader(context) ?: return null
        val storageAllowed = hasStorageAccessProvider()
        val seccompFast = installer.isProotRsSeccompSupported()
        val gpuChipId = if (seccompFast) installer.detectedGpuChipId() else 0L
        val gpuEnabled = seccompFast && gpuChipId > 0L && File("/dev/kgsl-3d0").exists()
        val effectiveWorkDir = resolveReadableWorkDir(workDir, home)

        val storageMappings =
            TerminalStoragePolicy.resolveStorageBindMappings(
                primaryExternalPath =
                    runCatching { Environment.getExternalStorageDirectory().absolutePath }.getOrNull(),
                extraVolumePaths = listHostStorageVolumePaths(context),
                storageAllowed = storageAllowed,
            )

        val cpuCores = Runtime.getRuntime().availableProcessors().coerceIn(2, 16)
        val guestEnv =
            buildProotGuestEnvPairs(
                workDir = effectiveWorkDir,
                localDir = localDir,
                sandboxDir = sandbox,
                cpuCores = cpuCores,
                seccompFast = seccompFast,
                gpuEnabled = gpuEnabled,
                nonInteractive = nonInteractive,
            )

        val args =
            assembleProotRsArgs(
                prootRsPath = prootRs.absolutePath,
                sandboxPath = sandbox.absolutePath,
                homePath = home.absolutePath,
                shmPath = shmDir.absolutePath,
                prootTmpPath = prootTmp.absolutePath,
                selinuxEmptyPath = TerminalPaths.selinuxEmptyDir(context).absolutePath,
                procStubsDir = procStubs,
                privateDirPath = privateDir?.takeIf { it.exists() }?.absolutePath,
                workDirPath = effectiveWorkDir.absolutePath,
                storageMappings = storageMappings,
                gpuEnabled = gpuEnabled,
                guestEnv = guestEnv,
                guestCommandArgs = guestCommandArgs,
            )

        return ProcessBuilder(args).apply {
            directory(effectiveWorkDir)
            val env = environment()
            EnvironmentSanitizer.scrubHostProcessEnv(env, applyNonInteractive = false)
            env["PROOT_LOADER"] = prootLoader.absolutePath
            env["PROOT_TMP_DIR"] = prootTmp.absolutePath
            if (seccompFast) {
                env.remove("PROOT_NO_SECCOMP")
            } else {
                env["PROOT_NO_SECCOMP"] = "1"
            }
            if (gpuEnabled && gpuChipId > 0L) {
                env["PROOT_GPU_CHIP"] = gpuChipId.toString()
            } else {
                env.remove("PROOT_GPU_CHIP")
            }
        }
    }

    fun buildProotProcessBuilder(workDir: File, command: String): ProcessBuilder {
        buildProotRsProcessBuilder(workDir, listOf("/bin/bash", "--norc", "-c", command), nonInteractive = true)?.let {
            return it
        }
        installer.stageAssets()
        shims.ensurePrepared()
        val localDir = TerminalPaths.localDir(context)
        val sandbox = TerminalPaths.sandboxDir(context)
        val home = TerminalPaths.homeDir(context)
        val l2sDir = File(sandbox, ".l2s").apply { mkdirs() }
        val shmDir = TerminalPaths.shmDir(context)
        runCatching { Os.chmod(shmDir.absolutePath, 1023 /* 01777 */) }
        val prootTmp = TerminalPaths.prootTmpDir(context)
        val privateDir = context.filesDir?.parentFile
        val storageAllowed = hasStorageAccessProvider()
        val effectiveWorkDir = resolveReadableWorkDir(workDir, home)
        val cpuCores = Runtime.getRuntime().availableProcessors().coerceIn(2, 16)

        val guestEnv =
            buildProotGuestEnvPairs(
                workDir = effectiveWorkDir,
                localDir = localDir,
                sandboxDir = sandbox,
                cpuCores = cpuCores,
                seccompFast = false,
                gpuEnabled = false,
                nonInteractive = true,
            )
        val proot = File(TerminalPaths.binDir(context), "proot")
        val linker = if (File("/system/bin/linker64").exists()) "/system/bin/linker64" else "/system/bin/linker"
        val args =
            mutableListOf(
                linker,
                proot.absolutePath,
                "--kill-on-exit",
                "-0",
                "--link2symlink",
                "--sysvipc",
                "-L",
                "-r",
                sandbox.absolutePath,
                "-w",
                effectiveWorkDir.absolutePath,
            )
        LEGACY_SYSTEM_MOUNTS.forEach { mnt ->
            val f = File(mnt)
            if (f.exists()) {
                args.add("-b")
                args.add(runCatching { f.canonicalPath }.getOrDefault(mnt))
            }
        }
        TerminalStoragePolicy.resolveStorageBindMappings(
                primaryExternalPath =
                    runCatching { Environment.getExternalStorageDirectory().absolutePath }.getOrNull(),
                extraVolumePaths = listHostStorageVolumePaths(context),
                storageAllowed = storageAllowed,
            )
            .forEach { mapping ->
                args.add("-b")
                args.add("${mapping.hostPath}:${mapping.guestPath}")
            }
        ProotCommandBuilder.collectPrivateDirAliases(privateDir?.absolutePath).forEach { alias ->
            args.add("-b")
            args.add(alias)
        }
        listOf(
                "${File(localDir, "stat").absolutePath}:/proc/stat",
                "${File(localDir, "vmstat").absolutePath}:/proc/vmstat",
                "${File(localDir, "fips_enabled").absolutePath}:/proc/sys/crypto/fips_enabled",
                "/dev/urandom:/dev/random",
                "${home.absolutePath}:/home",
                "${home.absolutePath}:/root",
                "${shmDir.absolutePath}:/dev/shm",
                "${prootTmp.absolutePath}:${prootTmp.absolutePath}",
                "${effectiveWorkDir.absolutePath}:${effectiveWorkDir.absolutePath}",
            )
            .forEach { mapping ->
                args.add("-b")
                args.add(mapping)
            }
        args.addAll(listOf("/usr/bin/env", "-i"))
        args.addAll(guestEnv)
        args.addAll(listOf("/bin/bash", "--norc", "-c", command))

        return ProcessBuilder(args).apply {
            directory(effectiveWorkDir)
            val env = environment()
            EnvironmentSanitizer.scrubHostProcessEnv(env, applyNonInteractive = false)
            env["PROOT_NO_SECCOMP"] = "1"
            env["PROOT_ASSUME_NEW_SECCOMP"] = "1"
            env["PROOT_F2FS_WORKAROUND"] = "1"
            env["PROOT_L2S_DIR"] = l2sDir.absolutePath
            env["PROOT_TMP_DIR"] = prootTmp.absolutePath
            env["LD_LIBRARY_PATH"] = TerminalPaths.libDir(context).absolutePath
            env["LOCAL"] = localDir.absolutePath
            env["EXT_HOME"] = home.absolutePath
        }
    }

    fun buildSessionEnv(workDir: File, mode: ShellMode, startupCommand: String? = null): Array<String> {
        val localDir = TerminalPaths.localDir(context)
        val binDir = TerminalPaths.binDir(context)
        val libDir = TerminalPaths.libDir(context)
        val tmpDir = TerminalPaths.tmpDir(context)
        val prootTmpDir = TerminalPaths.prootTmpDir(context)
        val shmDir = TerminalPaths.shmDir(context)
        val prootRs = TerminalPaths.prootRsBinary(context)
        val prootLoader = TerminalPaths.prootRsLoader(context)
        val home = if (mode == ShellMode.UBUNTU_PROOT) "/home" else workDir.absolutePath
        val basePath = System.getenv("PATH").orEmpty()
        return buildList {
                add("TERM=xterm-256color")
                add("COLORTERM=truecolor")
                add("LANG=C.UTF-8")
                add("TZ=UTC")
                add("FDROID=false")
                add("DEBUG=false")
                add("HOME=$home")
                add("WKDIR=${workDir.absolutePath}")
                add("WORKSPACE=${workDir.absolutePath}")
                add("LOCAL=${localDir.absolutePath}")
                add("PRIVATE_DIR=${context.filesDir?.parentFile?.absolutePath.orEmpty()}")
                add("EXT_HOME=${TerminalPaths.homeDir(context).absolutePath}")
                add("TMP_DIR=${tmpDir.absolutePath}")
                add("TMPDIR=${prootTmpDir.absolutePath}")
                add("PROOT_TMP_DIR=${prootTmpDir.absolutePath}")
                add("SHM_DIR=${shmDir.absolutePath}")
                add("GLIBC_TUNABLES=glibc.pthread.rseq=0")
                val seccompFast = prootRs != null && prootLoader != null && installer.isProotRsSeccompSupported()
                val cpuCores = Runtime.getRuntime().availableProcessors().coerceIn(2, 16)
                val gpuChip = if (seccompFast) installer.detectedGpuChipId() else 0L
                val gpuEnabled = seccompFast && gpuChip > 0L && File("/dev/kgsl-3d0").exists()
                add("PROOT_RS_SECCOMP=$seccompFast")
                add("UV_THREADPOOL_SIZE=${if (seccompFast) cpuCores else 1}")
                add("ANTIGRAVITY_GPU_ENABLED=$gpuEnabled")
                if (gpuEnabled && gpuChip > 0L) {
                    add("ANTIGRAVITY_GPU_CHIP=$gpuChip")
                }
                if (!seccompFast) {
                    add("PROOT_NO_SECCOMP=1")
                    add("PROOT_ASSUME_NEW_SECCOMP=1")
                    add("PROOT_F2FS_WORKAROUND=1")
                }
                add("PROOT_L2S_DIR=${File(TerminalPaths.sandboxDir(context), ".l2s").apply { mkdirs() }.absolutePath}")
                add("LD_LIBRARY_PATH=${libDir.absolutePath}")
                add(
                    "LINKER=${if (File("/system/bin/linker64").exists()) "/system/bin/linker64" else "/system/bin/linker"}"
                )
                add("SANDBOX=${mode == ShellMode.UBUNTU_PROOT}")
                add("HAS_STORAGE_ACCESS=${hasStorageAccessProvider()}")
                if (prootRs != null && prootLoader != null) {
                    add("PROOT_RS_BIN=${prootRs.absolutePath}")
                    add("PROOT_LOADER=${prootLoader.absolutePath}")
                }
                if (!startupCommand.isNullOrBlank()) {
                    add("ANTIGRAVITY_CMD=$startupCommand")
                }
                add("ROOTFS_URL=${TerminalPaths.rootfsUrl()}")
                add("ROOTFS_SHA256=${TerminalPaths.rootfsSha256()}")
                add("ROOTFS_FALLBACK_URL=${TerminalPaths.rootfsFallbackUrl()}")
                add("ROOTFS_FALLBACK_SHA256=${TerminalPaths.rootfsFallbackSha256()}")
                add("PATH=$basePath:${binDir.absolutePath}")
                add("ANDROID_DATA=${System.getenv("ANDROID_DATA").orEmpty()}")
                add("ANDROID_ROOT=${System.getenv("ANDROID_ROOT").orEmpty()}")
                add("ANDROID_RUNTIME_ROOT=${System.getenv("ANDROID_RUNTIME_ROOT").orEmpty()}")
                add("ANDROID_TZDATA_ROOT=${System.getenv("ANDROID_TZDATA_ROOT").orEmpty()}")
                add("ANDROID_ART_ROOT=${System.getenv("ANDROID_ART_ROOT").orEmpty()}")
                add("ANDROID_I18N_ROOT=${System.getenv("ANDROID_I18N_ROOT").orEmpty()}")
                add("PS1=antigravity \\$ ")
            }
            .toTypedArray()
    }

    private fun resolveReadableWorkDir(workDir: File, fallbackHome: File): File =
        if (workDir.exists() && workDir.canRead()) workDir else fallbackHome.apply { mkdirs() }

    companion object {
        private val SYSTEM_MOUNTS =
            listOf("/system", "/vendor", "/product", "/system_ext", "/odm", "/apex", "/dev", "/proc", "/sys")
        private val LEGACY_SYSTEM_MOUNTS =
            listOf("/apex", "/odm", "/product", "/system", "/system_ext", "/vendor", "/dev", "/proc", "/sys")

        fun buildProotGuestEnvPairs(
            workDir: File,
            localDir: File,
            sandboxDir: File,
            cpuCores: Int,
            seccompFast: Boolean = true,
            gpuEnabled: Boolean = false,
            nonInteractive: Boolean = true,
        ): List<String> {
            val env =
                linkedMapOf(
                    "HOME" to "/home",
                    "USER" to "root",
                    "LANG" to "C.UTF-8",
                    "LC_ALL" to "C.UTF-8",
                    "TERM" to "xterm-256color",
                    "COLORTERM" to "truecolor",
                    "DEBIAN_FRONTEND" to "noninteractive",
                    "APT_LISTCHANGES_FRONTEND" to "none",
                    "MAKEFLAGS" to "-j$cpuCores",
                    "CMAKE_BUILD_PARALLEL_LEVEL" to "$cpuCores",
                    "CARGO_BUILD_JOBS" to "$cpuCores",
                    "GOMAXPROCS" to "$cpuCores",
                    "OMP_NUM_THREADS" to "$cpuCores",
                    "OPENBLAS_NUM_THREADS" to "$cpuCores",
                    "BLIS_NUM_THREADS" to "$cpuCores",
                    "MKL_NUM_THREADS" to "$cpuCores",
                    "RAYON_NUM_THREADS" to "$cpuCores",
                    "TOKIO_WORKER_THREADS" to "$cpuCores",
                    "MALLOC_ARENA_MAX" to "4",
                    "NINJA_STATUS" to "[%f/%t] ",
                    "UV_THREADPOOL_SIZE" to "${if (seccompFast) cpuCores else 1}",
                    "CCACHE_DIR" to "/home/.ccache",
                    "TMPDIR" to "/tmp",
                    "XDG_RUNTIME_DIR" to "/tmp",
                    "GLIBC_TUNABLES" to "glibc.pthread.rseq=0",
                    "GIT_TERMINAL_PROMPT" to "0",
                    "PAGER" to "cat",
                    "GIT_PAGER" to "cat",
                    "SYSTEMD_PAGER" to "cat",
                    "PIP_BREAK_SYSTEM_PACKAGES" to "1",
                    "PIP_PREFER_BINARY" to "1",
                    "PIP_ROOT_USER_ACTION" to "ignore",
                    "PIP_NO_INPUT" to "1",
                    "PIP_DISABLE_PIP_VERSION_CHECK" to "1",
                    "NPM_CONFIG_YES" to "true",
                    "CI" to "true",
                    "SUDO_ASKPASS" to "/bin/false",
                    "PYTHONUNBUFFERED" to "1",
                    "PYTHONIOENCODING" to "UTF-8",
                    "NPM_CONFIG_PREFIX" to "/home/.npm-global",
                    "CARGO_HOME" to "/home/.cargo",
                    "RUSTUP_HOME" to "/home/.rustup",
                    "GOPATH" to "/home/go",
                    "PKG_CONFIG_PATH" to
                        "/usr/local/lib/pkgconfig:/usr/lib/aarch64-linux-gnu/pkgconfig:/usr/lib/pkgconfig",
                    "PATH" to
                        "/usr/lib/ccache:/usr/local/sbin:/usr/local/bin:/home/.local/bin:/home/.npm-global/bin:/home/.cargo/bin:/home/go/bin:/usr/local/go/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                    "LOCAL" to localDir.absolutePath,
                    "WORKSPACE" to workDir.absolutePath,
                    "WKDIR" to workDir.absolutePath,
                )
            if (nonInteractive) {
                EnvironmentSanitizer.NON_INTERACTIVE_ENV.forEach { (k, v) -> env[k] = v }
            }
            env["SSL_CERT_DIR"] = "/etc/ssl/certs:/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts"
            if (File(sandboxDir, "etc/ssl/certs/ca-certificates.crt").exists()) {
                env["SSL_CERT_FILE"] = "/etc/ssl/certs/ca-certificates.crt"
                env["REQUESTS_CA_BUNDLE"] = "/etc/ssl/certs/ca-certificates.crt"
                env["CURL_CA_BUNDLE"] = "/etc/ssl/certs/ca-certificates.crt"
                env["NODE_EXTRA_CA_CERTS"] = "/etc/ssl/certs/ca-certificates.crt"
            }
            if (File(sandboxDir, "usr/local/lib/antigravity-netfix.cjs").isFile) {
                env["NODE_OPTIONS"] = "--require=/usr/local/lib/antigravity-netfix.cjs"
            }
            if (gpuEnabled) {
                env["ANTIGRAVITY_GPU_ENABLED"] = "true"
                env["MESA_LOADER_DRIVER_OVERRIDE"] = "zink"
                env["GALLIUM_DRIVER"] = "zink"
                env["TU_DEBUG"] = "noconform"
            }
            return env.entries.map { (k, v) -> "$k=$v" }
        }

        /**
         * Returns distinct existing paths for Android's app-private data directory (both `/data/user/0/<pkg>` and its
         * `/data/data/<pkg>` mount alias, plus canonical target) so PRoot binds every path a workspace or shell tool
         * may use.
         */
        internal fun collectPrivateDirAliases(
            privateDirPath: String?,
            pathExists: (String) -> Boolean = { File(it).exists() },
        ): List<String> {
            val raw = privateDirPath?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return emptyList()
            val candidates = linkedSetOf(raw)
            runCatching { File(raw).canonicalPath }
                .getOrNull()
                ?.trimEnd('/')
                ?.takeIf { it.isNotEmpty() }
                ?.let { candidates.add(it) }
            val userZeroPrefix = "/data/user/0/"
            val dataDataPrefix = "/data/data/"
            when {
                raw.startsWith(userZeroPrefix) -> candidates.add(dataDataPrefix + raw.removePrefix(userZeroPrefix))
                raw.startsWith(dataDataPrefix) -> candidates.add(userZeroPrefix + raw.removePrefix(dataDataPrefix))
            }
            return candidates.filter(pathExists)
        }

        internal fun assembleProotRsArgs(
            prootRsPath: String,
            sandboxPath: String,
            homePath: String,
            shmPath: String,
            prootTmpPath: String,
            selinuxEmptyPath: String,
            procStubsDir: File,
            privateDirPath: String?,
            workDirPath: String,
            storageMappings: List<ProotBindMapping>,
            gpuEnabled: Boolean,
            guestEnv: List<String>,
            guestCommandArgs: List<String>,
            pathExists: (String) -> Boolean = { File(it).exists() },
        ): List<String> {
            val args = mutableListOf(prootRsPath, "-r", sandboxPath)
            SYSTEM_MOUNTS.forEach { mnt ->
                val f = File(mnt)
                if (f.exists()) args.add("--bind=${runCatching { f.canonicalPath }.getOrDefault(mnt)}")
            }
            if (gpuEnabled) {
                args.add("--bind=/dev/kgsl-3d0:/dev/dri/renderD128")
                if (File("/dev/dma_heap").exists()) {
                    args.add("--bind=/dev/dma_heap")
                }
            }
            storageMappings.forEach { mapping -> args.add("--bind=${mapping.hostPath}:${mapping.guestPath}") }
            val boundPrefixes = linkedSetOf<String>()
            collectPrivateDirAliases(privateDirPath, pathExists = pathExists).forEach { alias ->
                args.add("--bind=$alias:$alias")
                boundPrefixes.add(alias.trimEnd('/'))
            }
            args.add("--bind=$prootTmpPath:$prootTmpPath")
            if (File("/proc/self/fd").exists()) {
                args.add("--bind=/proc/self/fd:/dev/fd")
            }
            val workCandidates =
                linkedSetOf(workDirPath.trimEnd('/')).apply {
                    runCatching { File(workDirPath).canonicalPath }
                        .getOrNull()
                        ?.trimEnd('/')
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { add(it) }
                }
            workCandidates.forEach { candidate ->
                val alreadyBoundViaPrivate =
                    boundPrefixes.any { pref -> candidate == pref || candidate.startsWith("$pref/") }
                val alreadyBoundViaStorage =
                    storageMappings.any { mapping ->
                        val hostNorm = mapping.hostPath.trimEnd('/')
                        candidate == hostNorm || candidate.startsWith("$hostNorm/")
                    }
                if (
                    !alreadyBoundViaPrivate &&
                        !alreadyBoundViaStorage &&
                        candidate.isNotEmpty() &&
                        pathExists(candidate)
                ) {
                    args.add("--bind=$candidate:$candidate")
                }
            }
            listOf(
                    "/dev/urandom:/dev/random",
                    "$homePath:/home",
                    "$homePath:/root",
                    "$shmPath:/dev/shm",
                    "$selinuxEmptyPath:/sys/fs/selinux",
                    "${File(procStubsDir, "cgroup").absolutePath}:/proc/1/cgroup",
                    "${File(procStubsDir, "loadavg").absolutePath}:/proc/loadavg",
                    "${File(procStubsDir, "stat").absolutePath}:/proc/stat",
                    "${File(procStubsDir, "uptime").absolutePath}:/proc/uptime",
                    "${File(procStubsDir, "version").absolutePath}:/proc/version",
                    "${File(procStubsDir, "vmstat").absolutePath}:/proc/vmstat",
                    "${File(procStubsDir, "cap_last_cap").absolutePath}:/proc/sys/kernel/cap_last_cap",
                    "${File(procStubsDir, "inotify_max_user_watches").absolutePath}:/proc/sys/fs/inotify/max_user_watches",
                    "${File(procStubsDir, "pci_devices").absolutePath}:/proc/bus/pci/devices",
                    "${File(procStubsDir, "fips_enabled").absolutePath}:/proc/sys/crypto/fips_enabled",
                    "${File(procStubsDir, "overflowuid").absolutePath}:/proc/sys/kernel/overflowuid",
                    "${File(procStubsDir, "overflowgid").absolutePath}:/proc/sys/kernel/overflowgid",
                )
                .forEach { mapping -> args.add("--bind=$mapping") }

            args.addAll(listOf("-w", workDirPath, "/usr/bin/env", "-i"))
            args.addAll(guestEnv)
            args.addAll(guestCommandArgs)
            return args
        }

        private fun listHostStorageVolumePaths(context: Context): List<String> {
            val out = mutableListOf<String>()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    val mgr = context.getSystemService(StorageManager::class.java)
                    mgr?.storageVolumes?.forEach { vol -> vol.directory?.absolutePath?.let { out.add(it) } }
                }
            }
            File("/storage").listFiles()?.forEach { child ->
                if (child.isDirectory && child.name !in setOf("emulated", "self")) {
                    out.add(child.absolutePath)
                }
            }
            return out.distinct()
        }
    }
}
