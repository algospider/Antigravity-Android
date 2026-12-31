package dev.algospider.agent.kernel.tools

import dev.algospider.agent.workspace.EnvironmentPreflight
import dev.algospider.agent.workspace.WorkspaceDiscovery
import java.io.File

/**
 * Manifest-based verification & diagnostic command detector covering Gradle/Kotlin, Cargo, TypeScript, Node/NPM (including
 * nested subprojects while skipping `npm init` stub `"no test specified"` scripts), Go, Python, Makefile, and static web
 * files.
 */
object ProjectDiagnosticsPlanner {

    fun detectCheckCommand(workDir: File): Pair<String, String> {
        val topFiles = workDir.listFiles()?.map { it.name.lowercase() }?.toSet().orEmpty()
        val sampleFiles = WorkspaceDiscovery.globFiles(workDir, "**/*", respectIgnoreFiles = true, maxResults = 250)
        return when {
            "gradlew" in topFiles || "build.gradle.kts" in topFiles || "build.gradle" in topFiles -> {
                val gradleBin = if ("gradlew" in topFiles) "./gradlew" else "gradle"
                "Gradle/Kotlin" to "$gradleBin compileDebugKotlin testDebugUnitTest --console=plain"
            }
            "cargo.toml" in topFiles -> "Rust" to "cargo check --message-format=short"
            "go.mod" in topFiles -> "Go" to "go vet ./... && go test ./..."
            "tsconfig.json" in topFiles -> {
                val tscCmd =
                    if (File(workDir, "node_modules/.bin/tsc").exists()) "./node_modules/.bin/tsc --noEmit"
                    else "npm exec --no -- tsc --noEmit"
                "TypeScript" to tscCmd
            }
            "package.json" in topFiles -> {
                EnvironmentPreflight.detectNodeCommandForManifest(File(workDir, "package.json"))
                    ?: EnvironmentPreflight.detectNestedNodeCommand(workDir)
                    ?: ("Node/JS" to "node --check $(find . -maxdepth 3 -name '*.js' -not -path './node_modules/*' -not -path './*/node_modules/*')")
            }
            else -> {
                EnvironmentPreflight.detectNestedNodeCommand(workDir)
                    ?: when {
                        "pyproject.toml" in topFiles ||
                            "pytest.ini" in topFiles ||
                            sampleFiles.any { it.extension.equals("py", true) } -> {
                            val hasTests = sampleFiles.any { it.name.startsWith("test_") && it.extension.equals("py", true) }
                            val cmd =
                                if (hasTests) "python3 -m compileall -q . && pytest -q" else "python3 -m compileall -q ."
                            "Python" to cmd
                        }
                        "makefile" in topFiles -> "Make" to "make -n && make"
                        sampleFiles.any { it.extension.lowercase() in setOf("html", "htm") } ->
                            "Web/HTML" to
                                "python3 -c \"import glob,html.parser; [html.parser.HTMLParser().feed(open(p).read()) for p in glob.glob('**/*.html', recursive=True)]; print('HTML syntax OK')\""
                        else -> "Workspace" to "ls -la"
                    }
            }
        }
    }
}
