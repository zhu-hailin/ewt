package dev.ewt.terminal.agent

/**
 * 把「用户要求」与编辑器上下文装配成简短提示词。
 *
 * 只包含两类内容：
 * 1. 用户自己的要求（所选任务文案 + 用户可选补充说明），不写任何任务指令或行为指导；
 * 2. 编辑器上下文定位信息（文件、光标、当前符号、IDE 警告、其他打开文件路径）。
 * 没有选中代码时不内联任何源码；只有用户明确选中的代码才以代码块附上。
 */
object AgentPromptBuilder {

    fun build(
        task: AgentTask,
        snapshot: AgentContextSnapshot,
        userNote: String? = null,
        mask: AgentContextMask = AgentContextMask(),
    ): String {
        val parts = ArrayList<String>()

        val requestLabel = requestLabel(task, snapshot)
        val note = userNote?.let { normalizeText(it).trim() }.orEmpty()
        val header = StringBuilder()
        header.append("用户要求：").append(requestLabel)
        if (note.isNotEmpty()) header.append("\n补充：").append(note)
        parts.add(header.toString())

        val meta = ArrayList<String>()
        val file = snapshot.currentFile
        val caret = snapshot.caret
        val selections = snapshot.selections

        if (mask.includeFile) {
            meta.add("File: ${file.relativePath}" + if (file.unsaved) " (unsaved)" else "")
            meta.add("Caret: L${caret.line}:C${caret.column} (offset ${caret.offset})")
        }

        val symbol = snapshot.symbol
        if (mask.includeSymbol && selections.isEmpty() && symbol != null) {
            val sb = StringBuilder("Symbol: ").append(symbol.label)
                .append(" L").append(symbol.startLine).append("-L").append(symbol.endLine)
            if (!symbol.ownerQualifiedName.isNullOrBlank()) {
                sb.append(" (").append(symbol.ownerQualifiedName).append(")")
            }
            meta.add(sb.toString())
        }

        if (mask.includeWarnings) {
            val warnings = when (task) {
                AgentTask.FIX_WARNING -> snapshot.caretWarnings.ifEmpty { snapshot.scopeWarnings.take(3) }
                AgentTask.REVIEW -> snapshot.scopeWarnings.take(MAX_REVIEW_WARNINGS)
                else -> snapshot.caretWarnings.take(3)
            }
            if (warnings.isNotEmpty()) {
                val sb = StringBuilder("Warnings:")
                for (w in warnings) {
                    sb.append("\n- [").append(w.severity).append("] ").append(inlineText(w.description))
                        .append(" at L").append(w.line).append(":C").append(w.column)
                    if (!w.toolId.isNullOrBlank()) sb.append(" (").append(w.toolId).append(")")
                }
                meta.add(sb.toString())
            }
        }

        if (mask.includeOtherFiles && snapshot.otherOpenFiles.isNotEmpty()) {
            val sb = StringBuilder("Other open files:")
            for (of in snapshot.otherOpenFiles) {
                sb.append("\n- ").append(of.relativePath)
            }
            meta.add(sb.toString())
        }

        if (meta.isNotEmpty()) parts.add(meta.joinToString("\n"))

        // 仅用户明确选中的代码才内联；无选区时不贴任何源码。
        if (selections.isNotEmpty()) {
            val activeSelections = selections.filter {
                mask.includedSelections == null || it.number in mask.includedSelections
            }
            for (sel in activeSelections) {
                val code = truncateCode(sel.text, MAX_SELECTION_CHARS, MAX_SELECTION_LINES)
                parts.add(
                    "Selection ${sel.number} (${lineRange(sel.startLine, sel.endLine)}):\n" +
                        codeBlock(code, file.language.orEmpty()),
                )
            }
        }

        if (parts.isEmpty()) return ""
        return parts.joinToString("\n\n") + "\n"
    }

    private fun requestLabel(task: AgentTask, snapshot: AgentContextSnapshot): String =
        if (snapshot.selections.isNotEmpty() && task.selectedMenuTitle != null) {
            task.selectedMenuTitle
        } else {
            task.menuTitle
        }

    private fun lineRange(startLine: Int, endLine: Int): String =
        if (startLine == endLine) "L$startLine" else "L$startLine-L$endLine"

    private fun codeBlock(code: String, language: String): String {
        val normalized = normalizeText(code)
        val fence = "`".repeat(maxOf(3, longestBacktickRun(normalized) + 1))
        val sb = StringBuilder()
        sb.append(fence).append(language).append("\n")
        sb.append(normalized)
        if (!normalized.endsWith("\n")) sb.append("\n")
        sb.append(fence)
        return sb.toString()
    }

    private fun longestBacktickRun(text: String): Int {
        var best = 0
        var current = 0
        for (ch in text) {
            if (ch == '`') {
                current++
                if (current > best) best = current
            } else {
                current = 0
            }
        }
        return best
    }

    private fun inlineText(raw: String): String =
        normalizeText(raw).replace('\n', ' ').trim()

    private fun normalizeText(raw: String): String {
        val lf = raw.replace("\r\n", "\n").replace('\r', '\n').replace("\u0000", "")
        return lf.replace(Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F]"), "")
    }

    private fun truncateCode(raw: String, maxChars: Int, maxLines: Int): String {
        var text = normalizeText(raw)
        if (text.length <= maxChars && countLines(text) <= maxLines) return text
        val lines = text.split('\n')
        if (lines.size > maxLines) {
            val headCount = maxOf(1, (maxLines * 0.6).toInt())
            val tailCount = maxOf(1, (maxLines * 0.2).toInt())
            text = (lines.take(headCount) + "// ... [truncated]" + lines.takeLast(tailCount)).joinToString("\n")
        }
        if (text.length > maxChars) {
            val marker = "\n// ... [truncated]\n"
            val budget = (maxChars - marker.length).coerceAtLeast(200)
            val head = (budget * 0.7).toInt()
            val tail = (budget - head).coerceAtLeast(0)
            text = text.take(head) + marker + text.takeLast(tail)
        }
        return text
    }

    private fun countLines(text: String): Int = if (text.isEmpty()) 0 else text.count { it == '\n' } + 1

    private const val MAX_SELECTION_CHARS = 6000
    private const val MAX_SELECTION_LINES = 200
    private const val MAX_REVIEW_WARNINGS = 20
}
