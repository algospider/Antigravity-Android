package dev.algospider.agent.terminal.runtime

import dev.algospider.agent.terminal.pty.JNI
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Protocol and path-coverage helpers for dispatching non-interactive Linux commands through a resident warm `proot-rs`
 * bash process, eliminating per-command PRoot tracer cold startup.
 */
object WarmWorkerProtocol {
    const val READY_MARKER = "__AG_WORKER_READY__"
    const val DONE_PREFIX = "__AG_DONE__ "
    const val EXIT_CMD = "__EXIT__"
    const val KILL_CMD = "__KILL__"

    private fun b64(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray(StandardCharsets.UTF_8))

    fun formatDispatchLine(reqId: String, cwd: String, command: String): String = "$reqId ${b64(cwd)} ${b64(command)}\n"

    fun parseDoneLine(line: String): Pair<String, Int>? {
        if (!line.startsWith(DONE_PREFIX)) return null
        val rest = line.removePrefix(DONE_PREFIX).trim()
        val space = rest.indexOf(' ')
        if (space <= 0) return null
        val id = rest.substring(0, space)
        val code = rest.substring(space + 1).toIntOrNull() ?: return null
        return id to code
    }

    internal fun isCoveredByPrivateAliases(
        workDir: File,
        privateDir: File?,
        pathExists: (String) -> Boolean = { true },
    ): Boolean {
        val aliases = ProotCommandBuilder.collectPrivateDirAliases(privateDir?.absolutePath, pathExists = pathExists)
        if (aliases.isEmpty()) return false
        val candidates =
            listOfNotNull(
                workDir.absolutePath.trimEnd('/'),
                runCatching { workDir.canonicalPath }.getOrNull()?.trimEnd('/'),
            )
        return candidates.any { candidate -> aliases.any { alias -> isSameOrChild(candidate, alias) } }
    }

    /**
     * Returns true when a resident worker bound with [workerBoundWorkDir] and [privateDir] can reach [workDir] directly
     * without restarting PRoot bind mounts.
     */
    fun coversPath(
        workDir: File,
        workerBoundWorkDir: String,
        privateDir: File?,
        storageAllowed: Boolean,
        pathExists: (String) -> Boolean = { true },
    ): Boolean {
        val absTarget = workDir.absolutePath.trimEnd('/')
        val canonTarget = runCatching { workDir.canonicalPath }.getOrNull()?.trimEnd('/') ?: absTarget
        if (isSameOrChild(absTarget, workerBoundWorkDir) || isSameOrChild(canonTarget, workerBoundWorkDir)) {
            return true
        }
        if (isCoveredByPrivateAliases(workDir, privateDir, pathExists = pathExists)) return true
        if (
            storageAllowed &&
                (isSameOrChild(canonTarget, "/sdcard") ||
                    isSameOrChild(canonTarget, "/mnt/sdcard") ||
                    isSameOrChild(canonTarget, "/storage"))
        ) {
            return true
        }
        return false
    }

    private fun isSameOrChild(candidate: String, root: String): Boolean {
        if (root.isEmpty()) return false
        val normRoot = root.trimEnd('/')
        return candidate == normRoot || candidate.startsWith("$normRoot/")
    }

    fun buildWorkerScript(workerDirPath: String): String {
        val escapedDir = workerDirPath.replace("'", "'\"'\"'")
        return """
            #!/bin/bash
            export AG_WORKER_DIR='$escapedDir'
            kill_tree() {
                local root="${'$'}1"
                [ -n "${'$'}root" ] || return 0
                local f line pid ppid
                for f in /proc/[0-9]*/status; do
                    [ -r "${'$'}f" ] || continue
                    pid=""
                    ppid=""
                    while IFS= read -r line; do
                        case "${'$'}line" in
                            Pid:*) pid="${'$'}{line#Pid:}"; pid="${'$'}{pid//[!0-9]/}" ;;
                            PPid:*) ppid="${'$'}{line#PPid:}"; ppid="${'$'}{ppid//[!0-9]/}"; break ;;
                        esac
                    done < "${'$'}f" 2>/dev/null || continue
                    if [ "${'$'}ppid" = "${'$'}root" ] && [ -n "${'$'}pid" ]; then
                        kill_tree "${'$'}pid"
                    fi
                done
                kill -KILL "${'$'}root" 2>/dev/null || true
            }
            printf '%s\n' '$READY_MARKER'
            while IFS=' ' read -r req_id b64_cwd b64_cmd; do
                [ -n "${'$'}req_id" ] || continue
                if [ "${'$'}req_id" = '$EXIT_CMD' ]; then
                    break
                fi
                if [ "${'$'}req_id" = '$KILL_CMD' ]; then
                    kill_tree "${'$'}b64_cwd"
                    continue
                fi
                (
                    req_dir="${'$'}AG_WORKER_DIR/${'$'}req_id"
                    printf '%s\n' "${'$'}BASHPID" > "${'$'}req_dir/pid" 2>/dev/null || true
                    cwd=${'$'}(printf '%s' "${'$'}b64_cwd" | base64 -d 2>/dev/null || printf '/home')
                    (
                        if [ -n "${'$'}cwd" ] && ! cd "${'$'}cwd" 2>/dev/null; then
                            printf 'antigravity: working directory not accessible in sandbox: %s\n' "${'$'}cwd" >&2
                            exit 1
                        fi
                        cmd=${'$'}(printf '%s' "${'$'}b64_cmd" | base64 -d 2>/dev/null)
                        eval "${'$'}cmd"
                    ) < /dev/null > "${'$'}req_dir/out" 2> "${'$'}req_dir/err"
                    rc=${'$'}?
                    printf '%s\n' "${'$'}rc" > "${'$'}req_dir/rc.tmp"
                    mv "${'$'}req_dir/rc.tmp" "${'$'}req_dir/rc" 2>/dev/null || printf '%s\n' "${'$'}rc" > "${'$'}req_dir/rc"
                    printf '%s%s %s\n' '$DONE_PREFIX' "${'$'}req_id" "${'$'}rc"
                ) &
            done
            wait
        """
            .trimIndent() + "\n"
    }
}

/**
 * Scope-keyed pool of resident Ubuntu `proot-rs` workers so concurrent subagents in separate worktrees or directories
 * do not evict or terminate each other while executing commands.
 */
internal class WarmWorkerPool(
    private val workerPoolRoot: File,
    private val privateDir: File?,
    private val maxWorkers: Int = 2,
    private val processBuilderFactory: (workDir: File, guestCommand: List<String>) -> ProcessBuilder?,
) {
    private val poolLock = Any()
    private val workers =
        object : LinkedHashMap<String, ProotWarmWorker>(4, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ProotWarmWorker>): Boolean {
                if (size > maxWorkers) {
                    eldest.value.shutdown()
                    return true
                }
                return false
            }
        }

    @Volatile
    var lastBootError: String? = null
        private set

    fun invalidate() {
        synchronized(poolLock) { workers.values.forEach { it.invalidate() } }
    }

    fun shutdown() {
        synchronized(poolLock) {
            workers.values.forEach { it.shutdown() }
            workers.clear()
        }
    }

    suspend fun tryExecute(
        command: String,
        workDir: File,
        timeoutSeconds: Long,
        seccompFast: Boolean,
        gpuEnabled: Boolean,
        storageAllowed: Boolean,
        onOutputLine: (suspend (String) -> Unit)?,
        scope: CoroutineScope,
    ): ShellResult? {
        val canonical = runCatching { workDir.canonicalPath }.getOrElse { workDir.absolutePath }
        val scopeKey = resolveScopeKey(workDir, canonical, privateDir, storageAllowed)
        val worker =
            synchronized(poolLock) {
                workers.getOrPut(scopeKey) {
                    ProotWarmWorker(
                        workerRootDir = File(workerPoolRoot, shortHash(scopeKey)),
                        privateDir = privateDir,
                        processBuilderFactory = processBuilderFactory,
                    )
                }
            }
        val result =
            worker.tryExecute(
                command = command,
                workDir = workDir,
                timeoutSeconds = timeoutSeconds,
                seccompFast = seccompFast,
                gpuEnabled = gpuEnabled,
                storageAllowed = storageAllowed,
                onOutputLine = onOutputLine,
                scope = scope,
            )
        worker.lastBootError?.let { lastBootError = it }
        return result
    }

    private fun resolveScopeKey(
        workDir: File,
        canonicalPath: String,
        privateDir: File?,
        storageAllowed: Boolean,
    ): String {
        if (WarmWorkerProtocol.isCoveredByPrivateAliases(workDir, privateDir)) {
            return "private"
        }
        if (
            storageAllowed &&
                (canonicalPath.startsWith("/sdcard") ||
                    canonicalPath.startsWith("/mnt/sdcard") ||
                    canonicalPath.startsWith("/storage"))
        ) {
            return "shared"
        }
        return "ext:$canonicalPath"
    }

    private fun shortHash(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }
}

/**
 * Supervises one persistent warm Ubuntu `proot-rs` bash worker for fast agent/runner command execution without
 * per-invocation PRoot startup overhead. Uses incremental [RandomAccessFile] offset reads, bounded head+tail output
 * materialization, and cooldown-based health recovery instead of permanent lockouts.
 */
internal class ProotWarmWorker(
    private val workerRootDir: File,
    private val privateDir: File?,
    private val processBuilderFactory: (workDir: File, guestCommand: List<String>) -> ProcessBuilder?,
) {
    private data class EnvSignature(
        val seccomp: Boolean,
        val gpu: Boolean,
        val storageAllowed: Boolean,
        val boundWorkDir: String,
    )

    private val lifecycleMutex = Mutex()
    private val stdinLock = Any()
    private val requestSeq = AtomicLong(0L)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Int>>()
    private val consecutiveFailures = AtomicInteger(0)

    @Volatile private var process: Process? = null
    @Volatile private var writer: BufferedWriter? = null
    @Volatile private var signature: EnvSignature? = null
    @Volatile private var unhealthyUntilMs = 0L
    @Volatile
    var lastBootError: String? = null
        private set

    fun invalidate() {
        unhealthyUntilMs = 0L
        consecutiveFailures.set(0)
        shutdownInternal()
    }

    fun shutdown() {
        shutdownInternal()
    }

    suspend fun tryExecute(
        command: String,
        workDir: File,
        timeoutSeconds: Long,
        seccompFast: Boolean,
        gpuEnabled: Boolean,
        storageAllowed: Boolean,
        onOutputLine: (suspend (String) -> Unit)?,
        scope: CoroutineScope,
    ): ShellResult? {
        if (System.currentTimeMillis() < unhealthyUntilMs) return null
        val ready = ensureStarted(workDir, seccompFast, gpuEnabled, storageAllowed) ?: return null
        if (!ready) return null

        val reqId = "r${requestSeq.incrementAndGet()}"
        val reqDir = File(workerRootDir, reqId).apply { mkdirs() }
        val outFile = File(reqDir, "out")
        val errFile = File(reqDir, "err")
        val rcFile = File(reqDir, "rc")
        val pidFile = File(reqDir, "pid")
        val doneDeferred = CompletableDeferred<Int>()
        pending[reqId] = doneDeferred

        val cwdPath =
            workDir.absolutePath.takeIf { File(it).exists() }
                ?: runCatching { workDir.canonicalPath }.getOrElse { workDir.absolutePath }
        val line = WarmWorkerProtocol.formatDispatchLine(reqId, cwdPath, command)

        val dispatched =
            synchronized(stdinLock) {
                val w = writer
                val p = process
                if (w == null || p == null || !p.isAlive) {
                    false
                } else {
                    runCatching {
                            w.write(line)
                            w.flush()
                            true
                        }
                        .getOrDefault(false)
                }
            }
        if (!dispatched) {
            pending.remove(reqId)
            reqDir.deleteRecursively()
            shutdownInternal()
            return null
        }

        val outOffset = AtomicLong(0L)
        val errOffset = AtomicLong(0L)
        val pumpJob =
            if (onOutputLine != null) {
                scope.launch(Dispatchers.IO) {
                    while (isActive) {
                        delay(150)
                        emitDeltaLines(outFile, outOffset, onOutputLine)
                        emitDeltaLines(errFile, errOffset, onOutputLine)
                    }
                }
            } else null

        val timeoutMs = timeoutSeconds.coerceIn(1, 900) * 1000L
        val completionCode = withTimeoutOrNull(timeoutMs) { doneDeferred.await() }
        pending.remove(reqId)

        val timedOut = completionCode == null
        if (timedOut) {
            val subPid = runCatching { pidFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() }.getOrNull()
            if (subPid != null && subPid > 0) {
                synchronized(stdinLock) {
                    runCatching {
                        writer?.write("${WarmWorkerProtocol.KILL_CMD} $subPid\n")
                        writer?.flush()
                    }
                }
                runCatching { JNI.sendSignal(subPid, 9) }
            }
            withTimeoutOrNull(350L) { while (!rcFile.exists()) delay(25) }
        }

        pumpJob?.cancel()
        if (onOutputLine != null) {
            emitDeltaLines(outFile, outOffset, onOutputLine, flushPartial = true)
            emitDeltaLines(errFile, errOffset, onOutputLine, flushPartial = true)
        }

        val outText = HeadTailOutputBuffer.readFileBounded(outFile)
        val errText = HeadTailOutputBuffer.readFileBounded(errFile)
        val finalRc =
            completionCode
                ?: runCatching { rcFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() }.getOrNull()
                ?: -1
        runCatching { reqDir.deleteRecursively() }

        return ShellResult(
            output = outText,
            error = errText,
            exitCode = if (timedOut) -1 else finalRc,
            timedOut = timedOut,
        )
    }

    private suspend fun emitDeltaLines(
        file: File,
        offset: AtomicLong,
        onOutputLine: suspend (String) -> Unit,
        flushPartial: Boolean = false,
    ) {
        if (!file.isFile) return
        val prev = offset.get()
        val length = file.length()
        if (length <= prev) return

        val available = (length - prev).coerceAtMost(64L * 1024L).toInt()
        val buf = ByteArray(available)
        val bytesRead =
            runCatching {
                    RandomAccessFile(file, "r").use { raf ->
                        raf.seek(prev)
                        raf.read(buf)
                    }
                }
                .getOrDefault(0)
        if (bytesRead <= 0) return

        val cutIdx =
            if (flushPartial) {
                bytesRead - 1
            } else {
                var idx = bytesRead - 1
                while (idx >= 0 && buf[idx] != '\n'.code.toByte()) idx--
                idx
            }
        if (cutIdx < 0) return

        val advance = cutIdx + 1
        offset.addAndGet(advance.toLong())
        val rawChunk = String(buf, 0, advance, StandardCharsets.UTF_8)
        val clean =
            rawChunk.lines().map { TerminalTelemetry.stripAnsi(it) }.filter { it.isNotEmpty() }.joinToString("\n")
        if (clean.isNotEmpty()) {
            onOutputLine(clean)
        }
    }

    private suspend fun ensureStarted(
        workDir: File,
        seccompFast: Boolean,
        gpuEnabled: Boolean,
        storageAllowed: Boolean,
    ): Boolean? =
        lifecycleMutex.withLock {
            if (System.currentTimeMillis() < unhealthyUntilMs) return@withLock false
            val currentProc = process
            val currentSig = signature
            val canonicalWorkDir = runCatching { workDir.canonicalPath }.getOrElse { workDir.absolutePath }
            if (
                currentProc != null &&
                    currentProc.isAlive &&
                    currentSig != null &&
                    currentSig.seccomp == seccompFast &&
                    currentSig.gpu == gpuEnabled &&
                    currentSig.storageAllowed == storageAllowed &&
                    WarmWorkerProtocol.coversPath(workDir, currentSig.boundWorkDir, privateDir, storageAllowed)
            ) {
                return@withLock true
            }

            if (currentProc != null) {
                shutdownInternal()
            }

            workerRootDir.mkdirs()
            workerRootDir.listFiles()?.forEach { child ->
                if (child.isDirectory && child.name.startsWith("r")) {
                    runCatching { child.deleteRecursively() }
                }
            }
            val scriptFile = File(workerRootDir, "worker.sh")
            scriptFile.writeText(WarmWorkerProtocol.buildWorkerScript(workerRootDir.absolutePath))
            scriptFile.setExecutable(true, false)

            val pb =
                processBuilderFactory(workDir, listOf("/bin/bash", "--norc", scriptFile.absolutePath))
                    ?: return@withLock null
            val spawned = runCatching { pb.start() }.getOrNull() ?: return@withLock null
            val readyDeferred = CompletableDeferred<Boolean>()

            val stdoutReader =
                Thread(
                        {
                            runCatching {
                                spawned.inputStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                                    lines.forEach { rawLine ->
                                        val line = rawLine.trim()
                                        if (line == WarmWorkerProtocol.READY_MARKER) {
                                            readyDeferred.complete(true)
                                        } else {
                                            WarmWorkerProtocol.parseDoneLine(line)?.let { (id, code) ->
                                                pending.remove(id)?.complete(code)
                                            }
                                        }
                                    }
                                }
                            }
                            readyDeferred.complete(false)
                            pending.keys.toList().forEach { id -> pending.remove(id)?.complete(-1) }
                        },
                        "antigravity-proot-warm-stdout",
                    )
                    .apply {
                        isDaemon = true
                        start()
                    }
            val errBuf = StringBuilder()
            Thread(
                    {
                        runCatching {
                            spawned.errorStream.bufferedReader().forEachLine { line ->
                                if (errBuf.length < 1024) errBuf.appendLine(line)
                            }
                        }
                    },
                    "antigravity-proot-warm-stderr",
                )
                .apply {
                    isDaemon = true
                    start()
                }

            val becameReady = withTimeoutOrNull(4_500L) { readyDeferred.await() } == true
            if (!becameReady || !spawned.isAlive) {
                stdoutReader.interrupt()
                runCatching { spawned.destroyForcibly() }
                lastBootError = errBuf.toString().trim().ifEmpty { "Worker exited or timed out during startup" }
                val failures = consecutiveFailures.incrementAndGet()
                val cooldownMs = if (failures <= 1) 20_000L else 60_000L
                unhealthyUntilMs = System.currentTimeMillis() + cooldownMs
                return@withLock false
            }

            consecutiveFailures.set(0)
            unhealthyUntilMs = 0L
            synchronized(stdinLock) {
                process = spawned
                writer = BufferedWriter(OutputStreamWriter(spawned.outputStream, StandardCharsets.UTF_8))
                signature = EnvSignature(seccompFast, gpuEnabled, storageAllowed, canonicalWorkDir)
            }
            true
        }

    private fun shutdownInternal() {
        synchronized(stdinLock) {
            runCatching {
                writer?.write("${WarmWorkerProtocol.EXIT_CMD} 0 0\n")
                writer?.flush()
            }
            runCatching { writer?.close() }
            runCatching { process?.destroyForcibly() }
            writer = null
            process = null
            signature = null
        }
        pending.keys.toList().forEach { id -> pending.remove(id)?.complete(-1) }
    }
}
