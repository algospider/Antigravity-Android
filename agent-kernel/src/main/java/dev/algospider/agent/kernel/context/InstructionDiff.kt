package dev.algospider.agent.kernel.context

/** Minimal line-level unified diff used to report mid-session instruction changes concisely. */
internal object InstructionDiff {
    fun unified(filePath: String, before: String, after: String, context: Int = 3): String {
        val a = before.lines()
        val b = after.lines()
        val n = a.size
        val m = b.size
        val lcs = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                lcs[i][j] = if (a[i] == b[j]) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
            }
        }

        data class Op(val kind: Char, val text: String, val oldLine: Int, val newLine: Int)

        val ops = ArrayList<Op>(n + m)
        var i = 0
        var j = 0
        var oldNo = 1
        var newNo = 1
        while (i < n || j < m) {
            when {
                i < n && j < m && a[i] == b[j] -> {
                    ops.add(Op(' ', a[i], oldNo++, newNo++))
                    i++
                    j++
                }
                j < m && (i == n || lcs[i][j + 1] >= lcs[i + 1][j]) -> {
                    ops.add(Op('+', b[j], oldNo, newNo++))
                    j++
                }
                else -> {
                    ops.add(Op('-', a[i], oldNo++, newNo))
                    i++
                }
            }
        }

        val changed = ops.indices.filter { ops[it].kind != ' ' }
        if (changed.isEmpty()) return ""
        val groups = mutableListOf<IntRange>()
        var start = maxOf(0, changed.first() - context)
        var end = minOf(ops.lastIndex, changed.first() + context)
        for (idx in changed.drop(1)) {
            val s = maxOf(0, idx - context)
            val e = minOf(ops.lastIndex, idx + context)
            if (s <= end + 1) {
                end = maxOf(end, e)
            } else {
                groups.add(start..end)
                start = s
                end = e
            }
        }
        groups.add(start..end)

        return buildString {
                append("--- a/").append(filePath).append('\n')
                append("+++ b/").append(filePath).append('\n')
                for (range in groups) {
                    val slice = ops.subList(range.first, range.last + 1)
                    val oldStart =
                        slice.firstOrNull { it.kind != '+' }?.oldLine
                            ?: (slice.firstOrNull { it.kind == '+' }?.oldLine?.minus(1) ?: 0)
                    val newStart =
                        slice.firstOrNull { it.kind != '-' }?.newLine
                            ?: (slice.firstOrNull { it.kind == '-' }?.newLine?.minus(1) ?: 0)
                    val oldCount = slice.count { it.kind != '+' }
                    val newCount = slice.count { it.kind != '-' }
                    append("@@ -")
                        .append(oldStart)
                        .append(',')
                        .append(oldCount)
                        .append(" +")
                        .append(newStart)
                        .append(',')
                        .append(newCount)
                        .append(" @@\n")
                    slice.forEach { op -> append(op.kind).append(op.text).append('\n') }
                }
            }
            .trimEnd()
    }
}
