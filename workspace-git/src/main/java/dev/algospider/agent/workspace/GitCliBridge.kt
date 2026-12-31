package dev.algospider.agent.workspace

import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class GitCliOutput(val exitCode: Int, val stdout: String, val stderr: String)

fun interface GitCliRunner {
    suspend fun run(workDir: File, args: List<String>, timeoutSeconds: Long): GitCliOutput
}

/**
 * Default host-side Git CLI runner (works on macOS/Linux JVM tests and Android devices with a host `git` binary). On
 * Android without host `git`, `TerminalRuntime` attaches a PRoot Ubuntu `git` runner via `GitEngine.attachCliRunner`.
 */
object DefaultGitCliRunner : GitCliRunner {
    override suspend fun run(workDir: File, args: List<String>, timeoutSeconds: Long): GitCliOutput =
        withContext(Dispatchers.IO) {
            val gitBin =
                listOf("/usr/bin/git", "/usr/local/bin/git", "/opt/homebrew/bin/git").firstOrNull {
                    File(it).canExecute()
                } ?: "git"
            runCatching {
                    val proc =
                        ProcessBuilder(listOf(gitBin) + args)
                            .directory(if (workDir.exists()) workDir else workDir.parentFile)
                            .start()
                    val ok = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
                    if (!ok) {
                        proc.destroyForcibly()
                        return@runCatching GitCliOutput(-1, "", "git timed out after ${timeoutSeconds}s")
                    }
                    GitCliOutput(
                        exitCode = proc.exitValue(),
                        stdout = proc.inputStream.bufferedReader().readText(),
                        stderr = proc.errorStream.bufferedReader().readText(),
                    )
                }
                .getOrElse { GitCliOutput(-1, "", it.message ?: "git execution error") }
        }
}
