package dev.algospider.agent.workspace

import java.io.File
import java.nio.file.Files

data class ToolchainProbeResult(
    val detectedStacks: List<String>,
    val availableBinaries: List<String>,
    val missingCommonBinaries: List<String>,
    val suggestedTestCommands: List<String>,
) {
    fun formatConciseSummary(): String = buildString {
        if (detectedStacks.isNotEmpty()) {
            append("Stacks: ").append(detectedStacks.joinToString(", "))
        } else {
            append("Stacks: Generic")
        }
        if (availableBinaries.isNotEmpty()) {
            append(" | PATH tools: ").append(availableBinaries.take(28).joinToString(", "))
        }
        if (missingCommonBinaries.isNotEmpty()) {
            append(" | Missing for active stacks: ").append(missingCommonBinaries.joinToString(", "))
        }
        if (suggestedTestCommands.isNotEmpty()) {
            append(" | Check cmds: ").append(suggestedTestCommands.joinToString(" ; "))
        }
    }
}

/**
 * Dynamically probes active workspace stacks, installed PATH developer executables, and missing stack prerequisites so
 * coding agents have grounded environment visibility across all languages and package managers without hardcoded
 * per-package allowlists.
 */
object EnvironmentPreflight {
    private val STACK_REQUIRED_TOOLS =
        mapOf(
            "Node/JS" to listOf("node", "npm"),
            "Python" to listOf("python3"),
            "Rust" to listOf("cargo", "rustc"),
            "Go" to listOf("go"),
            "Ruby" to listOf("ruby"),
            "PHP" to listOf("php"),
        )

    private val CORE_SYSTEM_PLUMBING =
        setOf(
            "[",
            "addgroup",
            "adduser",
            "apt-cdrom",
            "apt-config",
            "apt-extracttemplates",
            "apt-ftparchive",
            "apt-key",
            "apt-mark",
            "apt-sortpkgs",
            "arch",
            "awk",
            "b2sum",
            "base32",
            "base64",
            "basename",
            "basenc",
            "cat",
            "chage",
            "chfn",
            "chgrp",
            "chmod",
            "chown",
            "chroot",
            "chsh",
            "cksum",
            "clear",
            "comm",
            "cp",
            "csplit",
            "cut",
            "dash",
            "date",
            "dd",
            "debconf",
            "debconf-apt-progress",
            "debconf-communicate",
            "debconf-copydb",
            "debconf-escape",
            "debconf-set-selections",
            "debconf-show",
            "delgroup",
            "deluser",
            "df",
            "dir",
            "dircolors",
            "dirname",
            "dnsdomainname",
            "domainname",
            "dpkg-deb",
            "dpkg-divert",
            "dpkg-maintscript-helper",
            "dpkg-query",
            "dpkg-realpath",
            "dpkg-split",
            "dpkg-statoverride",
            "dpkg-trigger",
            "du",
            "echo",
            "env",
            "expand",
            "expiry",
            "expr",
            "factor",
            "false",
            "find",
            "fmt",
            "fold",
            "gawk",
            "getconf",
            "getent",
            "getopt",
            "gpasswd",
            "groups",
            "gunzip",
            "gzexe",
            "gzip",
            "head",
            "hostid",
            "hostname",
            "iconv",
            "iconvconfig",
            "id",
            "install",
            "invoke-rc.d",
            "join",
            "kill",
            "ld.so",
            "ldconfig",
            "ldd",
            "link",
            "ln",
            "locale",
            "localedef",
            "logger",
            "login",
            "logname",
            "ls",
            "mawk",
            "md5sum",
            "mkdir",
            "mkfifo",
            "mknod",
            "mktemp",
            "more",
            "mv",
            "nawk",
            "newgrp",
            "nice",
            "nisdomainname",
            "nl",
            "nohup",
            "nproc",
            "od",
            "pager",
            "passwd",
            "paste",
            "pathchk",
            "pldd",
            "policy-rc.d",
            "pr",
            "printenv",
            "printf",
            "ptx",
            "pwd",
            "rbash",
            "readlink",
            "realpath",
            "reset",
            "rm",
            "rmdir",
            "rmt",
            "rmt-tar",
            "run-parts",
            "sed",
            "seq",
            "service",
            "sg",
            "sh",
            "sha1sum",
            "sha224sum",
            "sha256sum",
            "sha384sum",
            "sha512sum",
            "shred",
            "sleep",
            "sort",
            "split",
            "sprof",
            "start-stop-daemon",
            "stat",
            "stdbuf",
            "stty",
            "su",
            "sudo",
            "sum",
            "sync",
            "tac",
            "tail",
            "tee",
            "test",
            "timeout",
            "touch",
            "tr",
            "true",
            "truncate",
            "tsort",
            "tty",
            "tzconfig",
            "tzselect",
            "uname",
            "uncompress",
            "unexpand",
            "uniq",
            "unlink",
            "update-alternatives",
            "update-ca-certificates",
            "users",
            "vdir",
            "wc",
            "which",
            "which.debianutils",
            "who",
            "whoami",
            "xargs",
            "xtrace",
            "yes",
            "ypdomainname",
            "zcat",
            "zcmp",
            "zdiff",
            "zdump",
            "zegrep",
            "zfgrep",
            "zforce",
            "zgrep",
            "zic",
            "zless",
            "zmore",
            "znew",
        )

    private val DEV_TOOL_PRIORITY =
        listOf(
            "node",
            "npm",
            "npx",
            "pnpm",
            "yarn",
            "bun",
            "python3",
            "python",
            "pip3",
            "pip",
            "uv",
            "pytest",
            "git",
            "gh",
            "curl",
            "wget",
            "gcc",
            "g++",
            "clang",
            "clang++",
            "make",
            "cmake",
            "ninja",
            "rustc",
            "cargo",
            "go",
            "java",
            "javac",
            "gradle",
            "kotlin",
            "kotlinc",
            "sqlite3",
            "jq",
            "rg",
            "fd",
            "http-server",
            "ruby",
            "php",
            "perl",
        )

    private val DEV_TOOL_RANK = DEV_TOOL_PRIORITY.withIndex().associate { it.value to it.index }

    private fun isSbinDir(dir: File): Boolean {
        val norm = dir.absolutePath.replace('\\', '/').trimEnd('/')
        return norm == "/sbin" ||
            norm == "/usr/sbin" ||
            norm.endsWith("/sbin")
    }

    /**
     * Resolves an actionable Node/NPM verification command for [packageJson], ignoring default `npm init` stub
     * `"no test specified"` scripts. When [fallbackTestWhenUnspecified] is true and no scripts exist, falls back to
     * `npm test` only if [packageJson] does not contain `"no test specified"`.
     */
    fun detectNodeCommandForManifest(
        packageJson: File,
        prefixDir: String? = null,
        fallbackTestWhenUnspecified: Boolean = false,
    ): Pair<String, String>? {
        if (!packageJson.isFile) return null
        val pkgText = runCatching { packageJson.readText() }.getOrDefault("")
        val prefixFlag = if (prefixDir.isNullOrBlank()) "" else "--prefix $prefixDir "
        val hasStubTest = pkgText.contains("no test specified", ignoreCase = true)
        val hasRealTest = pkgText.contains("\"test\"") && !hasStubTest
        return when {
            pkgText.contains("\"typecheck\"") -> "Node/NPM" to "npm ${prefixFlag}run typecheck --silent".trim()
            pkgText.contains("\"build\"") -> "Node/NPM" to "npm ${prefixFlag}run build --silent".trim()
            hasRealTest -> "Node/NPM" to "npm ${prefixFlag}test --silent".trim()
            fallbackTestWhenUnspecified && !hasStubTest -> "Node/NPM" to "npm ${prefixFlag}test".trim()
            else -> null
        }
    }

    /** Finds a runnable nested subproject check command when the workspace root contains only container/stub files. */
    fun detectNestedNodeCommand(workspaceRoot: File): Pair<String, String>? {
        val children =
            workspaceRoot
                .listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") && it.name !in setOf("node_modules", "build", "dist") }
                ?.sortedBy { it.name }
                .orEmpty()
        for (child in children) {
            detectNodeCommandForManifest(File(child, "package.json"), prefixDir = child.name)?.let { return it }
        }
        return null
    }

    fun probe(
        workspaceRoot: File,
        extraBinDirs: List<File> = emptyList(),
        includeHostPath: Boolean = true,
    ): ToolchainProbeResult {
        val stacks = mutableListOf<String>()
        val cmds = mutableListOf<String>()
        val stackRequirements = linkedSetOf<String>()

        if (workspaceRoot.exists() && workspaceRoot.isDirectory) {
            val topFiles = workspaceRoot.listFiles()?.map { it.name.lowercase() }?.toSet().orEmpty()
            val hasGradle = "build.gradle.kts" in topFiles || "build.gradle" in topFiles
            val hasGradlew = "gradlew" in topFiles
            if (hasGradle || hasGradlew) {
                stacks.add("Gradle/JVM")
                cmds.add(if (hasGradlew) "./gradlew testDebugUnitTest" else "gradle test")
                stackRequirements.add("java")
                if (!hasGradlew) stackRequirements.add("gradle")
            }
            if ("package.json" in topFiles) {
                stacks.add("Node/JS")
                val topFile = File(workspaceRoot, "package.json")
                val topCmd = detectNodeCommandForManifest(topFile, fallbackTestWhenUnspecified = false)?.second
                val nestedCmd = if (topCmd == null) detectNestedNodeCommand(workspaceRoot)?.second else null
                val resolvedCmd =
                    topCmd
                        ?: nestedCmd
                        ?: detectNodeCommandForManifest(topFile, fallbackTestWhenUnspecified = true)?.second
                resolvedCmd?.let { cmds.add(it) }
                stackRequirements.addAll(STACK_REQUIRED_TOOLS["Node/JS"].orEmpty())
            } else {
                detectNestedNodeCommand(workspaceRoot)?.let { (_, cmd) ->
                    stacks.add("Node/JS")
                    cmds.add(cmd)
                }
            }
            if (
                "pyproject.toml" in topFiles ||
                    "requirements.txt" in topFiles ||
                    "setup.py" in topFiles ||
                    workspaceRoot.listFiles()?.any { it.isFile && it.extension.equals("py", true) } == true
            ) {
                stacks.add("Python")
                cmds.add("python3 -m unittest")
            }
            if ("cargo.toml" in topFiles) {
                stacks.add("Rust")
                cmds.add("cargo test")
            }
            if ("go.mod" in topFiles) {
                stacks.add("Go")
                cmds.add("go test ./...")
            }
            if ("cmakelists.txt" in topFiles || "makefile" in topFiles) {
                stacks.add("C/C++")
                if ("cmakelists.txt" in topFiles) {
                    cmds.add("cmake --build build")
                    stackRequirements.add("cmake")
                } else {
                    cmds.add("make test")
                    stackRequirements.add("make")
                }
            }
            if ("gemfile" in topFiles) {
                stacks.add("Ruby")
                cmds.add("bundle exec rspec")
            }
            if ("composer.json" in topFiles) {
                stacks.add("PHP")
            }
            if ("index.html" in topFiles) {
                stacks.add("Web")
            }
        }

        val distinctStacks = stacks.distinct()
        distinctStacks.forEach { stack -> STACK_REQUIRED_TOOLS[stack]?.let { stackRequirements.addAll(it) } }

        val pathDirs =
            buildList {
                    addAll(extraBinDirs)
                    if (includeHostPath) {
                        System.getenv("PATH")
                            ?.split(File.pathSeparatorChar)
                            ?.filter { it.isNotBlank() }
                            ?.forEach { add(File(it)) }
                    }
                }
                .distinctBy { it.absolutePath }

        val available = discoverAvailableBinaries(pathDirs)
        val availableSet = available.toSet()
        val missing =
            stackRequirements.filter { req ->
                req !in availableSet && !pathDirs.any { dir -> isBinaryAvailable(dir, req) }
            }

        return ToolchainProbeResult(
            detectedStacks = distinctStacks,
            availableBinaries = available,
            missingCommonBinaries = missing,
            suggestedTestCommands = cmds.distinct(),
        )
    }

    private fun discoverAvailableBinaries(pathDirs: List<File>): List<String> {
        val discovered = linkedSetOf<String>()
        for (dir in pathDirs) {
            if (!dir.isDirectory || isSbinDir(dir)) continue
            val entries = dir.listFiles() ?: continue
            entries
                .sortedBy { it.name }
                .forEach { entry ->
                    val name = entry.name
                    if (
                        name.startsWith(".") ||
                            name in CORE_SYSTEM_PLUMBING ||
                            name.endsWith(".so") ||
                            name.contains(".so.")
                    ) {
                        return@forEach
                    }
                    if (isBinaryAvailable(dir, name)) {
                        discovered.add(name)
                    }
                }
        }
        return discovered.sortedWith(compareBy<String>({ DEV_TOOL_RANK[it] ?: Int.MAX_VALUE }, { it }))
    }

    private fun isBinaryAvailable(dir: File, bin: String): Boolean {
        val candidate = File(dir, bin)
        val path = candidate.toPath()
        if (Files.isSymbolicLink(path)) {
            if (candidate.exists()) {
                return candidate.isFile && candidate.canExecute() && !isUnbackedStubScript(candidate)
            }
            val rawTarget = runCatching { Files.readSymbolicLink(path).toString() }.getOrNull() ?: return false
            if (rawTarget.startsWith("/")) {
                val rootfsRoot = resolveRootfsPrefix(dir)
                if (rootfsRoot != null) {
                    val target = File(rootfsRoot, rawTarget.removePrefix("/"))
                    return (target.exists() || Files.isSymbolicLink(target.toPath())) && !isUnbackedStubScript(target)
                }
            }
            return false
        }
        return candidate.exists() && candidate.isFile && candidate.canExecute() && !isUnbackedStubScript(candidate)
    }

    private fun resolveRootfsPrefix(binDir: File): File? {
        val norm = binDir.absolutePath.replace('\\', '/').trimEnd('/')
        for (suffix in listOf("/usr/local/bin", "/usr/local/sbin", "/usr/bin", "/usr/sbin", "/bin", "/sbin")) {
            if (norm.endsWith(suffix)) {
                val rootPath = norm.removeSuffix(suffix)
                if (rootPath.isNotEmpty()) return File(rootPath)
            }
        }
        return null
    }

    private fun isUnbackedStubScript(file: File): Boolean {
        if (!file.isFile || file.length() !in 1..512) return false
        val preview = runCatching { file.readText() }.getOrNull() ?: return false
        return preview.startsWith("#!") &&
            (preview.contains("is not installed", ignoreCase = true) ||
                (preview.contains("not installed", ignoreCase = true) && preview.contains("exit 127")))
    }
}
