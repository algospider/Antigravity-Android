package dev.antigravity.mobile.terminal.runtime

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
        subtitle = "git, curl, python3/pip/venv, gcc/g++, make, cmake, node/npm, jq, rg, sqlite3",
        command =
            "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y git curl wget ca-certificates " +
                "python3 python3-pip python3-venv python3-dev nodejs npm jq ripgrep sqlite3 unzip zip xz-utils tar " +
                "build-essential pkg-config cmake nano vim openssh-client command-not-found sudo",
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
    private const val ROOTFS_BASE = "https://github.com/Xed-Editor/Karbon-PackagesX/releases/download/ubuntu"

    fun localDir(context: Context): File = File(context.filesDir, "local").apply { mkdirs() }

    fun binDir(context: Context): File = File(localDir(context), "bin").apply { mkdirs() }

    fun libDir(context: Context): File = File(localDir(context), "lib").apply { mkdirs() }

    fun procStubsDir(context: Context): File = File(localDir(context), "proc").apply { mkdirs() }

    fun selinuxEmptyDir(context: Context): File = File(localDir(context), "selinux_empty").apply { mkdirs() }

    fun sandboxDir(context: Context): File = File(localDir(context), "sandbox")

    fun homeDir(context: Context): File = File(localDir(context), "home").apply { mkdirs() }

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

    fun rootfsUrl(): String =
        when {
            Build.SUPPORTED_ABIS.contains("x86_64") -> "$ROOTFS_BASE/ubuntu-base-24.04.3-base-amd64.tar.gz"
            Build.SUPPORTED_ABIS.contains("arm64-v8a") -> "$ROOTFS_BASE/ubuntu-base-24.04.3-base-arm64.tar.gz"
            else -> "$ROOTFS_BASE/ubuntu-base-24.04.3-base-armhf.tar.gz"
        }
}
