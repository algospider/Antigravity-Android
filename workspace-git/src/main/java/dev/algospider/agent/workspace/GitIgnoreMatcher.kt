package dev.algospider.agent.workspace

import java.io.File
import java.nio.file.Files

/**
 * Spec-faithful `.gitignore` / `.geminiignore` evaluator supporting `!` negation overrides, trailing `/` directory
 * rules, root-anchored patterns, nested ignore files, and symlink-cycle-safe directory walking.
 */
class GitIgnoreMatcher private constructor(private val rootCanonical: File, private val rules: List<Rule>) {
    private data class Rule(val baseRelPrefix: String, val negated: Boolean, val dirOnly: Boolean, val regex: Regex)

    fun isIgnored(relPath: String, isDirectory: Boolean): Boolean {
        val clean = relPath.trim('/').replace('\\', '/')
        if (clean.isEmpty()) return false
        var ignored = false
        for (rule in rules) {
            if (rule.dirOnly && !isDirectory && !clean.contains('/')) {
                // Directory-only rule only ignores dirs directly, or files beneath that ignored dir (checked per
                // prefix).
                if (!matchesAsAncestorDir(clean, rule)) continue
            } else if (rule.dirOnly && !isDirectory) {
                if (!matchesAsAncestorDir(clean, rule)) continue
            }
            val scoped =
                if (rule.baseRelPrefix.isEmpty()) clean
                else if (clean.startsWith(rule.baseRelPrefix + "/")) clean.removePrefix(rule.baseRelPrefix + "/")
                else continue
            if (rule.regex.matches(scoped)) {
                ignored = !rule.negated
            }
        }
        return ignored
    }

    private fun matchesAsAncestorDir(cleanRel: String, rule: Rule): Boolean {
        val scoped =
            if (rule.baseRelPrefix.isEmpty()) cleanRel
            else if (cleanRel.startsWith(rule.baseRelPrefix + "/")) cleanRel.removePrefix(rule.baseRelPrefix + "/")
            else return false
        var idx = scoped.indexOf('/')
        while (idx >= 0) {
            val dirPrefix = scoped.substring(0, idx)
            if (rule.regex.matches(dirPrefix)) return true
            idx = scoped.indexOf('/', idx + 1)
        }
        return false
    }

    companion object {
        private const val MAX_WALK_DEPTH = 32

        fun forRoot(rootDir: File): GitIgnoreMatcher {
            val canonicalRoot = runCatching { rootDir.canonicalFile }.getOrDefault(rootDir.absoluteFile)
            val collected = mutableListOf<Rule>()
            collectRulesFromFile(File(canonicalRoot, ".gitignore"), "", collected)
            collectRulesFromFile(File(canonicalRoot, ".geminiignore"), "", collected)
            // Shallow pre-scan for nested .gitignore files up to depth 4 inside non-excluded subdirs.
            scanNestedGitIgnores(canonicalRoot, canonicalRoot, "", 0, HashSet(), collected)
            return GitIgnoreMatcher(canonicalRoot, collected)
        }

        private fun scanNestedGitIgnores(
            rootCanonical: File,
            dir: File,
            relPrefix: String,
            depth: Int,
            visited: MutableSet<String>,
            out: MutableList<Rule>,
        ) {
            if (depth >= 4) return
            val canonical = runCatching { dir.canonicalPath }.getOrNull() ?: return
            if (!visited.add(canonical)) return
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (!child.isDirectory) continue
                if (Files.isSymbolicLink(child.toPath())) continue
                if (child.name in WorkspaceDiscovery.DEFAULT_EXCLUDED_DIRS) continue
                val childRel = if (relPrefix.isEmpty()) child.name else "$relPrefix/${child.name}"
                val nestedGitignore = File(child, ".gitignore")
                if (nestedGitignore.isFile) {
                    collectRulesFromFile(nestedGitignore, childRel, out)
                }
                scanNestedGitIgnores(rootCanonical, child, childRel, depth + 1, visited, out)
            }
        }

        private fun collectRulesFromFile(file: File, baseRelPrefix: String, out: MutableList<Rule>) {
            if (!file.exists() || !file.isFile) return
            runCatching { file.readLines() }
                .getOrNull()
                ?.forEach { rawLine ->
                    val trimmed = rawLine.trimEnd('\r', ' ', '\t')
                    if (trimmed.isEmpty()) return@forEach
                    if (trimmed.startsWith("#")) return@forEach

                    var pattern = trimmed
                    val negated =
                        if (pattern.startsWith("!")) {
                            pattern = pattern.drop(1)
                            true
                        } else {
                            if (pattern.startsWith("\\#") || pattern.startsWith("\\!")) {
                                pattern = pattern.drop(1)
                            }
                            false
                        }
                    if (pattern.isEmpty()) return@forEach
                    val dirOnly = pattern.endsWith("/")
                    if (dirOnly) pattern = pattern.dropLast(1)
                    val anchored = pattern.startsWith("/") || pattern.contains('/')
                    pattern = pattern.removePrefix("/")
                    if (pattern.isEmpty()) return@forEach

                    val regex = compilePattern(pattern, anchored = anchored)
                    out.add(Rule(baseRelPrefix, negated, dirOnly, regex))
                }
        }

        private fun compilePattern(pattern: String, anchored: Boolean): Regex {
            val sb = StringBuilder("^")
            if (!anchored) {
                sb.append("(?:.*/)?")
            }
            var i = 0
            while (i < pattern.length) {
                val ch = pattern[i]
                if (ch == '*' && i + 1 < pattern.length && pattern[i + 1] == '*') {
                    sb.append(".*")
                    i += 2
                    if (i < pattern.length && pattern[i] == '/') i++
                    continue
                }
                when (ch) {
                    '*' -> sb.append("[^/]*")
                    '?' -> sb.append("[^/]")
                    '.',
                    '(',
                    ')',
                    '+',
                    '|',
                    '^',
                    '$',
                    '@',
                    '%',
                    '{',
                    '}',
                    '[',
                    ']',
                    '\\' -> sb.append("\\$ch")
                    else -> sb.append(ch)
                }
                i++
            }
            sb.append("(?:/.*)?$")
            return Regex(sb.toString())
        }

        fun walkFilteredSafe(
            rootDir: File,
            matcher: GitIgnoreMatcher?,
            respectIgnore: Boolean,
            onEntry: (File) -> Unit,
        ) {
            val rootCanonical = runCatching { rootDir.canonicalFile }.getOrDefault(rootDir.absoluteFile)
            val visitedDirs = HashSet<String>()

            fun visit(dir: File, depth: Int) {
                if (depth > MAX_WALK_DEPTH) return
                val canonicalDir = runCatching { dir.canonicalPath }.getOrNull() ?: return
                if (!visitedDirs.add(canonicalDir)) return
                val children = dir.listFiles()?.sortedBy { it.name } ?: return
                for (child in children) {
                    val isSymlink = Files.isSymbolicLink(child.toPath())
                    val isDir = child.isDirectory
                    if (respectIgnore && isDir && child.name in WorkspaceDiscovery.DEFAULT_EXCLUDED_DIRS) continue
                    val rel = child.relativeTo(rootDir).invariantSeparatorsPath
                    if (respectIgnore && matcher?.isIgnored(rel, isDir) == true) continue
                    if (isSymlink) {
                        // Never follow symlinks escaping the workspace root.
                        val symTarget = runCatching { child.canonicalFile }.getOrNull()
                        if (symTarget == null || !PathSafety.isWithinRoot(symTarget, rootCanonical)) continue
                    }
                    onEntry(child)
                    if (isDir) {
                        visit(child, depth + 1)
                    }
                }
            }

            visit(rootDir, 0)
        }
    }
}
