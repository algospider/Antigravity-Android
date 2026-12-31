package dev.algospider.agent.terminal.runtime

import java.io.File

enum class ModuleEcosystem(val label: String) {
    GRADLE("Gradle"),
    NODE("Node.js"),
    PYTHON("Python"),
    RUST("Rust"),
    GO("Go"),
    C_CPP("C/C++"),
    WEB("Static Web"),
    SCRIPT("Script / File"),
}

data class RunnableModuleTarget(
    val id: String,
    val title: String,
    val subtitle: String,
    val ecosystem: ModuleEcosystem,
    val command: String,
    val workingDir: File,
    val prefersUbuntuProot: Boolean = false,
)

/**
 * Discovers runnable modules, scripts, dev servers, and test suites across any Android, Gradle, Node/Vite/Next, Python,
 * Rust, Go, C/C++, or static workspace so users can build or run any module in one tap inside the terminal.
 */
object ModuleRunner {
    private val GRADLE_INCLUDE_REGEX = Regex("""['"](:[A-Za-z0-9_:-]+)['"]""")
    private val NODE_SCRIPT_REGEX = Regex(""""scripts"\s*:\s*\{([\s\S]*?)\}""")
    private val KV_REGEX = Regex(""""([A-Za-z0-9_:-]+)"\s*:\s*"((?:\\.|[^"\\])*)"""")
    private val CARGO_BIN_REGEX = Regex("""\[\[bin\]\][\s\S]*?name\s*=\s*["']([^"']+)["']""")

    fun discoverTargets(workspaceRoot: File, activeFile: File? = null): List<RunnableModuleTarget> {
        if (!workspaceRoot.exists() || !workspaceRoot.isDirectory) return emptyList()
        val out = mutableListOf<RunnableModuleTarget>()

        // 0. Currently active file in Code & Git Editor (highest priority quick action)
        if (activeFile != null && activeFile.exists() && activeFile.isFile) {
            buildTargetForFile(workspaceRoot, activeFile)?.let { out += it }
        }

        // 1. Gradle / Multi-module JVM & Android workspaces
        val settingsKts = File(workspaceRoot, "settings.gradle.kts")
        val settingsGroovy = File(workspaceRoot, "settings.gradle")
        val settingsFile = listOf(settingsKts, settingsGroovy).firstOrNull { it.isFile }
        val hasWrapper = File(workspaceRoot, "gradlew").isFile
        if (settingsFile != null) {
            val runnerPrefix =
                when {
                    hasWrapper && TerminalStoragePolicy.isSharedFusePath(workspaceRoot.absolutePath) -> "sh ./gradlew"
                    hasWrapper -> "chmod +x ./gradlew && ./gradlew"
                    else -> "gradle"
                }
            val text = runCatching { settingsFile.readText() }.getOrDefault("")
            val modules = GRADLE_INCLUDE_REGEX.findAll(text).map { it.groupValues[1] }.distinct().toList()
            out +=
                RunnableModuleTarget(
                    id = "gradle:all-tests",
                    title = "Gradle: Run All Unit Tests",
                    subtitle = "$runnerPrefix testDebugUnitTest",
                    ecosystem = ModuleEcosystem.GRADLE,
                    command = "$runnerPrefix testDebugUnitTest --console=plain",
                    workingDir = workspaceRoot,
                    prefersUbuntuProot = true,
                )
            modules.forEach { mod ->
                val isApp = mod == ":app"
                out +=
                    RunnableModuleTarget(
                        id = "gradle:test:$mod",
                        title = "Test $mod",
                        subtitle = "$runnerPrefix $mod:testDebugUnitTest",
                        ecosystem = ModuleEcosystem.GRADLE,
                        command = "$runnerPrefix $mod:testDebugUnitTest --console=plain",
                        workingDir = workspaceRoot,
                        prefersUbuntuProot = true,
                    )
                val buildTask = if (isApp) "$mod:assembleDebug" else "$mod:assemble"
                out +=
                    RunnableModuleTarget(
                        id = "gradle:build:$mod",
                        title = "Build $mod",
                        subtitle = "$runnerPrefix $buildTask",
                        ecosystem = ModuleEcosystem.GRADLE,
                        command = "$runnerPrefix $buildTask --console=plain",
                        workingDir = workspaceRoot,
                        prefersUbuntuProot = true,
                    )
            }
        }

        // 2. Node.js / Vite / Next / Express / TS projects (root + 1-level sub-modules)
        collectManifestDirs(workspaceRoot, "package.json").forEach { dir ->
            val rel = relLabel(workspaceRoot, dir)
            val raw = runCatching { File(dir, "package.json").readText() }.getOrDefault("")
            val scriptsBlock = NODE_SCRIPT_REGEX.find(raw)?.groupValues?.get(1).orEmpty()
            val scripts = KV_REGEX.findAll(scriptsBlock).map { it.groupValues[1] to it.groupValues[2] }.toList()
            val pkgMgr =
                when {
                    File(dir, "pnpm-lock.yaml").exists() -> "pnpm"
                    File(dir, "yarn.lock").exists() -> "yarn"
                    File(dir, "bun.lockb").exists() -> "bun"
                    else -> "npm"
                }
            if (scripts.isEmpty()) {
                val entry =
                    listOf("index.js", "server.js", "app.js", "src/index.ts", "src/main.ts").firstOrNull {
                        File(dir, it).exists()
                    }
                if (entry != null) {
                    out +=
                        RunnableModuleTarget(
                            id = "node:entry:$rel:$entry",
                            title = "Node: Run $rel/$entry",
                            subtitle = "universal_runner $entry",
                            ecosystem = ModuleEcosystem.NODE,
                            command = "cd \"${dir.absolutePath}\" && \"\$LOCAL/bin/universal_runner\" \"$entry\"",
                            workingDir = dir,
                            prefersUbuntuProot = true,
                        )
                }
            } else {
                scripts.take(8).forEach { (scriptName, scriptCmd) ->
                    val runCmd =
                        if (pkgMgr == "npm") "cd \"${dir.absolutePath}\" && npm run $scriptName"
                        else "cd \"${dir.absolutePath}\" && $pkgMgr $scriptName"
                    out +=
                        RunnableModuleTarget(
                            id = "node:$rel:$scriptName",
                            title = if (rel == ".") "NPM: $scriptName" else "NPM ($rel): $scriptName",
                            subtitle = scriptCmd.take(64),
                            ecosystem = ModuleEcosystem.NODE,
                            command = runCmd,
                            workingDir = dir,
                            prefersUbuntuProot = true,
                        )
                }
            }
        }

        // 3. Rust / Cargo projects & workspace crates
        collectManifestDirs(workspaceRoot, "Cargo.toml").forEach { dir ->
            val rel = relLabel(workspaceRoot, dir)
            val cargoText = runCatching { File(dir, "Cargo.toml").readText() }.getOrDefault("")
            val bins = CARGO_BIN_REGEX.findAll(cargoText).map { it.groupValues[1] }.toList()
            out +=
                RunnableModuleTarget(
                    id = "cargo:run:$rel",
                    title = if (rel == ".") "Cargo Run" else "Cargo Run ($rel)",
                    subtitle = "cargo run",
                    ecosystem = ModuleEcosystem.RUST,
                    command = "cd \"${dir.absolutePath}\" && cargo run",
                    workingDir = dir,
                    prefersUbuntuProot = true,
                )
            out +=
                RunnableModuleTarget(
                    id = "cargo:test:$rel",
                    title = if (rel == ".") "Cargo Test" else "Cargo Test ($rel)",
                    subtitle = "cargo test",
                    ecosystem = ModuleEcosystem.RUST,
                    command = "cd \"${dir.absolutePath}\" && cargo test",
                    workingDir = dir,
                    prefersUbuntuProot = true,
                )
            bins.forEach { binName ->
                out +=
                    RunnableModuleTarget(
                        id = "cargo:bin:$rel:$binName",
                        title = "Cargo Bin: $binName",
                        subtitle = "cargo run --bin $binName",
                        ecosystem = ModuleEcosystem.RUST,
                        command = "cd \"${dir.absolutePath}\" && cargo run --bin $binName",
                        workingDir = dir,
                        prefersUbuntuProot = true,
                    )
            }
        }

        // 4. Python modules (`pyproject.toml`, `manage.py`, `app.py`, `main.py`, `pytest`)
        if (
            File(workspaceRoot, "pyproject.toml").exists() ||
                File(workspaceRoot, "requirements.txt").exists() ||
                File(workspaceRoot, "main.py").exists() ||
                File(workspaceRoot, "app.py").exists()
        ) {
            val entry =
                listOf("manage.py", "app.py", "main.py", "run.py").firstOrNull { File(workspaceRoot, it).exists() }
            if (entry != null) {
                val cmd =
                    if (entry == "manage.py") "python3 manage.py runserver 0.0.0.0:8000"
                    else "\"\$LOCAL/bin/universal_runner\" \"$entry\""
                out +=
                    RunnableModuleTarget(
                        id = "py:entry:$entry",
                        title = "Python: Run $entry",
                        subtitle = cmd,
                        ecosystem = ModuleEcosystem.PYTHON,
                        command = cmd,
                        workingDir = workspaceRoot,
                        prefersUbuntuProot = true,
                    )
            }
            if (File(workspaceRoot, "tests").isDirectory || File(workspaceRoot, "pytest.ini").exists()) {
                out +=
                    RunnableModuleTarget(
                        id = "py:pytest",
                        title = "Python: Run pytest",
                        subtitle = "python3 -m pytest",
                        ecosystem = ModuleEcosystem.PYTHON,
                        command = "python3 -m pytest",
                        workingDir = workspaceRoot,
                        prefersUbuntuProot = true,
                    )
            }
        }

        // 5. Go modules (`go.mod`)
        collectManifestDirs(workspaceRoot, "go.mod").forEach { dir ->
            val rel = relLabel(workspaceRoot, dir)
            out +=
                RunnableModuleTarget(
                    id = "go:run:$rel",
                    title = if (rel == ".") "Go Run" else "Go Run ($rel)",
                    subtitle = "go run .",
                    ecosystem = ModuleEcosystem.GO,
                    command = "cd \"${dir.absolutePath}\" && go run .",
                    workingDir = dir,
                    prefersUbuntuProot = true,
                )
            out +=
                RunnableModuleTarget(
                    id = "go:test:$rel",
                    title = if (rel == ".") "Go Test" else "Go Test ($rel)",
                    subtitle = "go test ./...",
                    ecosystem = ModuleEcosystem.GO,
                    command = "cd \"${dir.absolutePath}\" && go test ./...",
                    workingDir = dir,
                    prefersUbuntuProot = true,
                )
        }

        // 6. C / C++ (`CMakeLists.txt`, `Makefile`)
        if (File(workspaceRoot, "CMakeLists.txt").exists()) {
            out +=
                RunnableModuleTarget(
                    id = "cmake:build",
                    title = "CMake Build",
                    subtitle = "cmake -B build && cmake --build build",
                    ecosystem = ModuleEcosystem.C_CPP,
                    command = "cmake -B build && cmake --build build",
                    workingDir = workspaceRoot,
                    prefersUbuntuProot = true,
                )
        }
        if (File(workspaceRoot, "Makefile").exists()) {
            out +=
                RunnableModuleTarget(
                    id = "make:default",
                    title = "Make Build",
                    subtitle = "make",
                    ecosystem = ModuleEcosystem.C_CPP,
                    command = "make",
                    workingDir = workspaceRoot,
                    prefersUbuntuProot = true,
                )
        }

        // 7. Static Web `index.html` quick Python / Node dev server fallback
        if (File(workspaceRoot, "index.html").exists()) {
            out +=
                RunnableModuleTarget(
                    id = "web:http",
                    title = "Web Server (port 8080)",
                    subtitle = "python3 -m http.server 8080",
                    ecosystem = ModuleEcosystem.WEB,
                    command = "python3 -m http.server 8080",
                    workingDir = workspaceRoot,
                    prefersUbuntuProot = true,
                )
        }

        return out.distinctBy { it.id }
    }

    fun buildTargetForFile(workspaceRoot: File, file: File): RunnableModuleTarget? {
        val ext = file.extension.lowercase()
        val rel = runCatching { file.relativeTo(workspaceRoot).invariantSeparatorsPath }.getOrDefault(file.name)
        val supportedExts =
            setOf(
                "py",
                "js",
                "mjs",
                "cjs",
                "ts",
                "tsx",
                "java",
                "kt",
                "kts",
                "rs",
                "go",
                "c",
                "cpp",
                "cc",
                "cxx",
                "sh",
                "bash",
                "rb",
                "php",
                "dart",
            )
        if (ext !in supportedExts) return null
        val isShell = ext in setOf("sh", "bash")
        val cmd =
            if (isShell) "sh \"${file.absolutePath}\"" else "\"\$LOCAL/bin/universal_runner\" \"${file.absolutePath}\""
        return RunnableModuleTarget(
            id = "file:${file.absolutePath}",
            title = "Run ${file.name}",
            subtitle = rel,
            ecosystem = if (ext == "html") ModuleEcosystem.WEB else ModuleEcosystem.SCRIPT,
            command = cmd,
            workingDir = file.parentFile ?: workspaceRoot,
            prefersUbuntuProot = !isShell,
        )
    }

    private fun collectManifestDirs(root: File, fileName: String): List<File> {
        val found = mutableListOf<File>()
        if (File(root, fileName).isFile) found += root
        root
            .listFiles()
            ?.filter {
                it.isDirectory && !it.name.startsWith(".") && it.name !in setOf("node_modules", "build", "target")
            }
            ?.sortedBy { it.name }
            ?.forEach { sub -> if (File(sub, fileName).isFile) found += sub }
        return found
    }

    private fun relLabel(root: File, dir: File): String =
        if (dir.canonicalPath == root.canonicalPath) "."
        else runCatching { dir.relativeTo(root).invariantSeparatorsPath }.getOrDefault(dir.name)
}
