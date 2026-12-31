package dev.algospider.agent.terminal.runtime

import android.content.Context
import android.os.Build
import java.io.File

enum class ShellMode {
    HOST_SH,
    UBUNTU_PROOT,
}

enum class SandboxStatus {
    NOT_INSTALLED,
    DOWNLOADING_HELPERS,
    EXTRACTING_ROOTFS,
    READY,
    FAILED,
}

enum class LinuxToolchainPreset(val label: String, val subtitle: String, val command: String) {
    CORE_DEV(
        label = "Core Dev Tools",
        subtitle = "git, curl, python3, gcc/g++, cmake, ninja, node/npm, ccache, jemalloc, pigz, eatmydata",
        command =
            "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y git curl wget ca-certificates " +
                "eatmydata pigz zstd libjemalloc2 ccache python3 python3-pip python3-venv python3-dev nodejs npm " +
                "jq ripgrep sqlite3 unzip zip xz-utils tar build-essential pkg-config cmake ninja-build " +
                "nano vim htop lsof strace openssh-client sudo",
    ),
    GPU_COMPUTE(
        label = "GPU & Vulkan Compute",
        subtitle = "Turnip/Freedreno Vulkan, Zink OpenGL, OpenCL (Rusticl/PoCL), vulkaninfo, clinfo",
        command =
            "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y vulkan-tools libvulkan1 " +
                "mesa-vulkan-drivers mesa-utils clinfo ocl-icd-libopencl1 mesa-opencl-icd pocl-opencl-icd " +
                "libegl1 libgl1 libjemalloc2 ccache && " +
                "(vulkaninfo --summary 2>/dev/null || clinfo -l 2>/dev/null || true)",
    ),
    PYTHON_LIBRARIES(
        label = "Python Libs",
        subtitle =
            "requests, httpx, fastapi, uvicorn, flask, numpy, pandas, scipy, matplotlib, pillow, bs4, pytest, sympy",
        command =
            "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y python3-pip python3-venv " +
                "python3-dev python3-requests python3-flask python3-numpy python3-pandas python3-scipy " +
                "python3-matplotlib python3-pil python3-bs4 python3-lxml python3-yaml python3-pytest " +
                "libffi-dev libssl-dev zlib1g-dev && " +
                "pip3 install --break-system-packages --upgrade pip setuptools wheel && " +
                "pip3 install --break-system-packages httpx aiohttp fastapi uvicorn pydantic rich sympy",
    ),
    GO_RUST(
        label = "Go & Rust",
        subtitle = "golang, rustc, cargo, clang, llvm, lldb, tmux, tree, dnsutils",
        command =
            "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y golang rustc cargo " +
                "clang llvm lldb tmux tree net-tools dnsutils",
    ),
}

object TerminalPaths {
    private const val PKG_BASE = "https://raw.githubusercontent.com/Xed-Editor/Karbon-PackagesX/main"
    private const val OFFICIAL_ROOTFS_BASE = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release"
    private const val FALLBACK_ROOTFS_BASE = "https://github.com/Xed-Editor/Karbon-PackagesX/releases/download/ubuntu"

    fun localDir(context: Context): File = File(context.filesDir, "local").apply { mkdirs() }

    fun binDir(context: Context): File = File(localDir(context), "bin").apply { mkdirs() }

    fun libDir(context: Context): File = File(localDir(context), "lib").apply { mkdirs() }

    fun procStubsDir(context: Context): File = File(localDir(context), "proc").apply { mkdirs() }

    fun selinuxEmptyDir(context: Context): File = File(localDir(context), "selinux_empty").apply { mkdirs() }

    fun sandboxDir(context: Context): File = File(localDir(context), "sandbox")

    fun homeDir(context: Context): File = File(localDir(context), "home").apply { mkdirs() }

    /** Persistent internal temp dir for `PROOT_TMP_DIR` & IPC sockets (never cleared by OS cache eviction). */
    fun prootTmpDir(context: Context): File = File(localDir(context), "proot-tmp").apply { mkdirs() }

    /** Persistent internal `/dev/shm` backing dir so shared memory survives cache eviction and /tmp sweeps. */
    fun shmDir(context: Context): File = File(localDir(context), "shm").apply { mkdirs() }

    /** Persistent directory for the resident warm PRoot worker request/IPC files. */
    fun workerDir(context: Context): File = File(localDir(context), "worker").apply { mkdirs() }

    /** Transient cache directory reserved only for large rootfs archive downloads. */
    fun tmpDir(context: Context): File = File(context.cacheDir, "terminal-tmp").apply { mkdirs() }

    fun setupMarker(context: Context): File = File(localDir(context), ".terminal_setup_ok_DO_NOT_REMOVE")

    fun nativeLibDir(context: Context): File? =
        context.applicationInfo?.nativeLibraryDir?.takeIf { it.isNotBlank() }?.let(::File)

    /** Bundled Rust PRoot tracer (`localdesktop/proot-rs`) extracted into `nativeLibraryDir` (W^X-compliant). */
    fun prootRsBinary(context: Context): File? =
        nativeLibDir(context)?.let { File(it, "libproot_rs.so") }?.takeIf { it.isFile }

    /** Bundled Rust PRoot loader (`libproot_rs_loader.so`) extracted alongside `libproot_rs.so`. */
    fun prootRsLoader(context: Context): File? =
        nativeLibDir(context)?.let { File(it, "libproot_rs_loader.so") }?.takeIf { it.isFile }

    fun hasNativeProotRs(context: Context): Boolean = prootRsBinary(context) != null && prootRsLoader(context) != null

    fun resolveProotBinary(context: Context): File? =
        prootRsBinary(context) ?: File(binDir(context), "proot").takeIf { it.exists() }

    fun isSandboxReady(context: Context): Boolean {
        val sb = sandboxDir(context)
        val hasBash = File(sb, "bin/bash").exists() || File(sb, "usr/bin/bash").exists()
        val hasRuntime =
            hasNativeProotRs(context) ||
                (File(binDir(context), "proot").exists() && File(libDir(context), "libtalloc.so.2").exists())
        return setupMarker(context).exists() && hasBash && hasRuntime
    }

    fun prootUrl(): String =
        when {
            Build.SUPPORTED_ABIS.contains("x86_64") -> "$PKG_BASE/x86_64/proot"
            Build.SUPPORTED_ABIS.contains("arm64-v8a") -> "$PKG_BASE/aarch64/proot"
            else -> "$PKG_BASE/arm/proot"
        }

    fun tallocUrl(): String =
        when {
            Build.SUPPORTED_ABIS.contains("x86_64") -> "$PKG_BASE/x86_64/libtalloc.so.2"
            Build.SUPPORTED_ABIS.contains("arm64-v8a") -> "$PKG_BASE/aarch64/libtalloc.so.2"
            else -> "$PKG_BASE/arm/libtalloc.so.2"
        }

    fun rootfsUrlForAbi(abis: List<String>): String =
        when {
            abis.contains("x86_64") -> "$OFFICIAL_ROOTFS_BASE/ubuntu-base-24.04.5-base-amd64.tar.gz"
            abis.contains("arm64-v8a") -> "$OFFICIAL_ROOTFS_BASE/ubuntu-base-24.04.5-base-arm64.tar.gz"
            else -> "$OFFICIAL_ROOTFS_BASE/ubuntu-base-24.04.5-base-armhf.tar.gz"
        }

    fun rootfsSha256ForAbi(abis: List<String>): String =
        when {
            abis.contains("x86_64") -> "e77b6f10c2590cef872b33ee9f635a0e3fd1f57fb074c0e52b5c7f56147a0c86"
            abis.contains("arm64-v8a") -> "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2"
            else -> "4fcee4d278f1c5232e085a021a85e4c6cef3853557a88d98ff380b5e5d5841bb"
        }

    fun rootfsFallbackUrlForAbi(abis: List<String>): String =
        when {
            abis.contains("x86_64") -> "$FALLBACK_ROOTFS_BASE/ubuntu-base-24.04.3-base-amd64.tar.gz"
            abis.contains("arm64-v8a") -> "$FALLBACK_ROOTFS_BASE/ubuntu-base-24.04.3-base-arm64.tar.gz"
            else -> "$FALLBACK_ROOTFS_BASE/ubuntu-base-24.04.3-base-armhf.tar.gz"
        }

    fun rootfsFallbackSha256ForAbi(abis: List<String>): String =
        when {
            abis.contains("x86_64") -> "6bc2cde3930ad088b3bb46fa45279e96d25bc3810f209850ecbe4722711874f9"
            abis.contains("arm64-v8a") -> "7b2dced6dd56ad5e4a813fa25c8de307b655fdabc6ea9213175a92c48dabb048"
            else -> "747909a2f81d816fc6252f076757fcf6bd75a55f848a1c049ee79c0e88c0b9a0"
        }

    fun rootfsUrl(): String = rootfsUrlForAbi(Build.SUPPORTED_ABIS?.toList().orEmpty())

    fun rootfsSha256(): String = rootfsSha256ForAbi(Build.SUPPORTED_ABIS?.toList().orEmpty())

    fun rootfsFallbackUrl(): String = rootfsFallbackUrlForAbi(Build.SUPPORTED_ABIS?.toList().orEmpty())

    fun rootfsFallbackSha256(): String = rootfsFallbackSha256ForAbi(Build.SUPPORTED_ABIS?.toList().orEmpty())

    /**
     * Ordered host directories backing Ubuntu PRoot `PATH` (`filesRoot` = `context.filesDir`) so preflight probes
     * discover system packages and user-ecosystem installs (`/home/.cargo/bin`, `~/.local/bin`, etc.) identically.
     */
    fun resolveGuestPathDirs(filesRoot: File): List<File> =
        listOf(
                "local/sandbox/usr/local/sbin",
                "local/sandbox/usr/local/bin",
                "local/home/.local/bin",
                "local/home/.npm-global/bin",
                "local/home/.cargo/bin",
                "local/home/go/bin",
                "local/sandbox/usr/local/go/bin",
                "local/sandbox/usr/sbin",
                "local/sandbox/usr/bin",
                "local/sandbox/sbin",
                "local/sandbox/bin",
                "local/bin",
            )
            .map { File(filesRoot, it) }
}
