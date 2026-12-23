package dev.ewt.terminal.agent

/**
 * 把任务指令 + 编辑器上下文快照装配成一段英文 Markdown 提示词。
 *
 * 纯函数、无 IDE 依赖，便于单独测试。只包含任务与代码上下文定位信息：
 * 文件路径、光标行列、当前符号名与行范围、IDE 警告、其他打开文件路径，以及用户显式选中的代码片段。
 * 不内联未选中的符号/类/文件源码（智能体会根据路径自行读取），也不包含身份设定或项目/工作目录等无关信息。
 */
object AgentPromptBuilder {

    fun build(
        task: AgentTask,
        snapshot: AgentContextSnapshot,
        userNote: String? = null,
        mask: AgentContextMask = AgentContextMask(),
    ): String {
        val sb = StringBuilder()
        val file = snapshot.currentFile
        val fenceLang = file.language.orEmpty()

        sb.append("## Task\n")
        sb.append(task.instruction).append("\n\n")

        val note = userNote?.let { normalizeText(it).trim() }.orEmpty()
        if (note.isNotEmpty()) {
            sb.append("## Additional instructions\n")
            sb.append(note).append("\n\n")
        }

        val context = StringBuilder()

        if (mask.includeFile) {
            context.append("- File: `").append(file.relativePath).append("` (")
                .append(languageDisplay(file.language))
            if (file.lineCount > 0) context.append(", ").append(file.lineCount).append(" lines")
            if (file.unsaved) context.append(", unsaved editor content") else context.append(", editor content")
            if (!file.inProject) context.append(", outside project")
            context.append(")\n")

            val caret = snapshot.caret
            context.append("- Caret: line ").append(caret.line).append(", column ").append(caret.column)
                .append(" (offset ").append(caret.offset).append(")\n")
        }

        val selections = snapshot.selections
        val symbol = snapshot.symbol
        if (mask.includeSymbol && selections.isEmpty() && symbol != null) {
            context.append("- Symbol: ").append(symbol.label)
                .append(" at ").append(lineRangeLabel(symbol.startLine, symbol.endLine))
            if (!symbol.ownerQualifiedName.isNullOrBlank()) {
                context.append(" (`").append(symbol.ownerQualifiedName).append("`)")
            }
            context.append("\n")
        }

        val warnings = if (mask.includeWarnings) {
            when (task) {
                AgentTask.FIX_WARNING -> snapshot.caretWarnings.ifEmpty { snapshot.scopeWarnings.take(3) }
                AgentTask.REVIEW -> snapshot.scopeWarnings.take(MAX_REVIEW_WARNINGS)
                else -> snapshot.caretWarnings.take(3)
            }
        } else {
            emptyList()
        }
        if (warnings.isNotEmpty()) {
            context.append("- IDE warnings (").append(warnings.size).append("):\n")
            for (w in warnings) {
                context.append("  - [").append(w.severity).append("] `").append(inlineCode(w.description)).append("` at `")
                    .append(file.displayName).append("` L").append(w.line).append(":C").append(w.column)
                if (!w.toolId.isNullOrBlank()) {
                    context.append(" (inspection `").append(w.toolId).append("`)")
                }
                context.append("\n")
            }
        }

        if (mask.includeOtherFiles && snapshot.otherOpenFiles.isNotEmpty()) {
            context.append("- Other open files (paths only):\n")
            for (of in snapshot.otherOpenFiles) {
                context.append("  - `").append(of.displayName).append("`: `").append(of.relativePath).append("` (")
                    .append(languageDisplay(of.language))
                if (of.lineCount > 0) context.append(", ").append(of.lineCount).append(" lines")
                if (of.unsaved) context.append(", unsaved")
                context.append(")\n")
            }
        }

        if (context.isNotEmpty()) {
            sb.append("## Context\n")
            sb.append(context)
        }

        // Without selections: include a limited snippet around the caret (not the whole class/file).
        // With selections: include only the explicitly selected code.
        if (selections.isEmpty()) {
            if (mask.includeCaretSnippet && snapshot.snippetText.isNotBlank()) {
                sb.append("\n### Code around caret - `").append(file.displayName).append("` ")
                    .append(lineRangeLabel(snapshot.snippetStartLine, snapshot.snippetEndLine)).append("\n")
                appendCodeBlock(
                    sb = sb,
                    code = truncateCode(
                        snapshot.snippetText,
                        maxChars = MAX_SNIPPET_CHARS,
                        maxLines = MAX_SNIPPET_LINES,
                        note = "full file in `${file.relativePath}`",
                    ),
                    language = fenceLang,
                )
            }
        } else {
            val activeSelections = selections.filter {
                mask.includedSelections == null || it.number in mask.includedSelections
            }
            for (sel in activeSelections) {
                sb.append("\n### Selection ").append(sel.number).append(" - `").append(file.displayName).append("` ")
                sb.append(lineRangeLabel(sel.startLine, sel.endLine))
                sb.append(" (offset ").append(sel.startOffset).append("-").append(sel.endOffset).append(")\n")
                appendCodeBlock(
                    sb = sb,
                    code = truncateCode(
                        sel.text,
                        maxChars = MAX_SELECTION_CHARS,
                        maxLines = MAX_SELECTION_LINES,
                        note = "full selection in `${file.relativePath}` ${lineRangeLabel(sel.startLine, sel.endLine)}",
                    ),
                    language = fenceLang,
                )
            }
        }

        return sb.toString().trimEnd() + "\n"
    }

    private fun lineRangeLabel(startLine: Int, endLine: Int): String =
        if (startLine == endLine) "L$startLine" else "L$startLine-L$endLine"

    private fun languageDisplay(language: String?): String = when (language?.lowercase()) {
        "java" -> "Java"
        "kotlin" -> "Kotlin"
        "groovy" -> "Groovy"
        "javascript" -> "JavaScript"
        "typescript" -> "TypeScript"
        "python" -> "Python"
        "json" -> "JSON"
        "xml" -> "XML"
        "html" -> "HTML"
        "css" -> "CSS"
        "sql" -> "SQL"
        "markdown" -> "Markdown"
        "yaml" -> "YAML"
        "powershell" -> "PowerShell"
        "bash" -> "Shell"
        "go" -> "Go"
        "rust" -> "Rust"
        "cpp" -> "C++"
        "c" -> "C"
        "csharp" -> "C#"
        null, "" -> "Text"
        else -> language
    }

    private fun appendCodeBlock(sb: StringBuilder, code: String, language: String) {
        val normalized = normalizeText(code)
        val fence = "`".repeat(maxOf(3, longestBacktickRun(normalized) + 1))
        sb.append(fence).append(language).append("\n")
        sb.append(normalized)
        if (!normalized.endsWith("\n")) sb.append("\n")
        sb.append(fence).append("\n")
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

    private fun inlineCode(text: String): String =
        normalizeText(text).replace('`', '\'').replace('\n', ' ')

    private fun normalizeText(raw: String): String {
        val lf = raw.replace("\r\n", "\n").replace('\r', '\n').replace("\u0000", "")
        return lf.replace(Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F]"), "")
    }

    private fun truncateCode(raw: String, maxChars: Int, maxLines: Int, note: String): String {
        var text = normalizeText(raw)
        if (text.length <= maxChars && countLines(text) <= maxLines) return text
        val lines = text.split('\n')
        if (lines.size > maxLines) {
            val headCount = maxOf(1, (maxLines * 0.6).toInt())
            val tailCount = maxOf(1, (maxLines * 0.2).toInt())
            val omitted = (lines.size - headCount - tailCount).coerceAtLeast(0)
            val marker = "// ... [truncated $omitted lines; $note]"
            text = (lines.take(headCount) + marker + lines.takeLast(tailCount)).joinToString("\n")
        }
        if (text.length > maxChars) {
            val marker = "\n// ... [truncated due to length; $note]\n"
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
    private const val MAX_SNIPPET_CHARS = 2500
    private const val MAX_SNIPPET_LINES = 28
    private const val MAX_REVIEW_WARNINGS = 20
}
