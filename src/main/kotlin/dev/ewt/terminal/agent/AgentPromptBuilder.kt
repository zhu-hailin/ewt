package dev.ewt.terminal.agent

/**
 * 把任务指令 + 编辑器上下文快照装配成一段英文 Markdown 提示词。
 *
 * 纯函数、无 IDE 依赖，便于单独测试。只包含任务与代码上下文（文件/选区/符号/光标/警告/其他打开文件路径），
 * 不附加身份设定、项目名、工作目录等无关信息；输出顺序固定：Task → Context。
 */
object AgentPromptBuilder {

    fun build(task: AgentTask, snapshot: AgentContextSnapshot): String {
        val sb = StringBuilder()
        val file = snapshot.currentFile
        val fenceLang = file.language.orEmpty()

        sb.append("## Task\n")
        sb.append(task.instruction).append("\n\n")

        sb.append("## Context\n")
        sb.append("- File: `").append(file.relativePath).append("` (")
            .append(languageDisplay(file.language))
        if (file.lineCount > 0) sb.append(", ").append(file.lineCount).append(" lines")
        if (file.unsaved) sb.append(", unsaved editor content") else sb.append(", editor content")
        if (!file.inProject) sb.append(", outside project")
        sb.append(")\n")

        // 1. All selections
        val selections = snapshot.selections
        for (sel in selections) {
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

        // 2. Without selections: current symbol, or full content for small files
        val symbol = snapshot.symbol
        if (selections.isEmpty()) {
            if (symbol != null) {
                sb.append("\n### Symbol - ").append(symbol.label)
                val owner = symbol.ownerQualifiedName ?: symbol.ownerSimpleName
                if (!owner.isNullOrBlank()) sb.append(" (`").append(owner).append("`)")
                sb.append("\nLocation: `").append(file.displayName).append("` ")
                    .append(lineRangeLabel(symbol.startLine, symbol.endLine))
                    .append(" (offset ").append(symbol.startOffset).append("-").append(symbol.endOffset).append(")\n")
                appendCodeBlock(
                    sb = sb,
                    code = truncateCode(
                        symbol.text,
                        maxChars = MAX_SYMBOL_CHARS,
                        maxLines = MAX_SYMBOL_LINES,
                        note = "full symbol in `${file.relativePath}` ${lineRangeLabel(symbol.startLine, symbol.endLine)}",
                    ),
                    language = fenceLang,
                )
            } else if (snapshot.smallFileText != null) {
                sb.append("\n### File content - `").append(file.relativePath).append("` (")
                    .append(lineRangeLabel(1, file.lineCount)).append(")\n")
                appendCodeBlock(
                    sb = sb,
                    code = truncateCode(
                        snapshot.smallFileText,
                        maxChars = MAX_FILE_CHARS,
                        maxLines = MAX_FILE_LINES,
                        note = "full file in `${file.relativePath}`",
                    ),
                    language = fenceLang,
                )
            }
        }

        // 3. Caret location and nearby code (completion uses a larger window)
        val caret = snapshot.caret
        val containingSymbol = symbol?.takeIf { caret.offset in it.startOffset..it.endOffset }
        sb.append("\n### Caret - line ").append(caret.line).append(", column ").append(caret.column)
            .append(" (offset ").append(caret.offset).append(")")
        if (containingSymbol != null) {
            sb.append(", inside ").append(containingSymbol.label)
        }
        sb.append("\n")
        if (task == AgentTask.COMPLETE) {
            sb.append("Text before caret: `").append(inlineCode(caret.beforeText.ifEmpty { "(start of line)" })).append("`; ")
            sb.append("text after caret: `").append(inlineCode(caret.afterText.ifEmpty { "(end of line)" })).append("`\n")
            sb.append("Code around caret (").append(lineRangeLabel(caret.wideContextStartLine, caret.wideContextEndLine))
                .append(", for completion):\n")
            appendCodeBlock(
                sb = sb,
                code = truncateCode(
                    caret.wideContextText,
                    maxChars = MAX_WIDE_CONTEXT_CHARS,
                    maxLines = MAX_WIDE_CONTEXT_LINES,
                    note = "full content in `${file.relativePath}` ${lineRangeLabel(caret.wideContextStartLine, caret.wideContextEndLine)}",
                ),
                language = fenceLang,
            )
        } else {
            sb.append("Nearby code (").append(lineRangeLabel(caret.contextStartLine, caret.contextEndLine)).append("):\n")
            appendCodeBlock(
                sb = sb,
                code = truncateCode(
                    caret.contextText,
                    maxChars = MAX_NEAR_CONTEXT_CHARS,
                    maxLines = MAX_NEAR_CONTEXT_LINES,
                    note = "full content in `${file.relativePath}` ${lineRangeLabel(caret.contextStartLine, caret.contextEndLine)}",
                ),
                language = fenceLang,
            )
        }

        // 4. IDE warnings
        val warnings = when (task) {
            AgentTask.FIX_WARNING -> snapshot.caretWarnings.ifEmpty { snapshot.scopeWarnings.take(3) }
            AgentTask.REVIEW -> snapshot.scopeWarnings.take(MAX_REVIEW_WARNINGS)
            else -> snapshot.caretWarnings.take(3)
        }
        if (warnings.isNotEmpty()) {
            sb.append("\n### IDE warnings (").append(warnings.size).append(")\n")
            for (w in warnings) {
                sb.append("- [").append(w.severity).append("] `").append(inlineCode(w.description)).append("` at `")
                    .append(file.displayName).append("` L").append(w.line).append(":C").append(w.column)
                if (!w.toolId.isNullOrBlank()) {
                    sb.append(" (inspection `").append(w.toolId).append("`)")
                }
                sb.append("\n")
                if (w.lineText.isNotBlank()) {
                    sb.append("  Line: `").append(inlineCode(w.lineText.trim())).append("`\n")
                }
            }
        }

        // 5. Other open files (paths only)
        if (snapshot.otherOpenFiles.isNotEmpty()) {
            sb.append("\n### Other open files (paths only)\n")
            for (of in snapshot.otherOpenFiles) {
                sb.append("- `").append(of.displayName).append("`: `").append(of.relativePath).append("` (")
                    .append(languageDisplay(of.language))
                if (of.lineCount > 0) sb.append(", ").append(of.lineCount).append(" lines")
                if (of.unsaved) sb.append(", unsaved")
                sb.append(")\n")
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
    private const val MAX_SYMBOL_CHARS = 8000
    private const val MAX_SYMBOL_LINES = 250
    private const val MAX_FILE_CHARS = 12000
    private const val MAX_FILE_LINES = 120
    private const val MAX_NEAR_CONTEXT_CHARS = 3000
    private const val MAX_NEAR_CONTEXT_LINES = 20
    private const val MAX_WIDE_CONTEXT_CHARS = 6000
    private const val MAX_WIDE_CONTEXT_LINES = 90
    private const val MAX_REVIEW_WARNINGS = 20
}
