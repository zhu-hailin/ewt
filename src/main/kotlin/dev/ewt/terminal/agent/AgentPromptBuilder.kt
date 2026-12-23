package dev.ewt.terminal.agent

/**
 * 把任务指令 + 编辑器上下文快照装配成一段 Markdown 提示词。
 *
 * 纯函数、无 IDE 依赖，便于单独测试；输出顺序固定：任务 → 任务范围 → 上下文。
 */
object AgentPromptBuilder {

    fun build(task: AgentTask, snapshot: AgentContextSnapshot, sessionWorkingDirectory: String? = null): String {
        val sb = StringBuilder()
        sb.append("你是代码助手，请完成下面的任务。\n\n")

        sb.append("## 任务\n")
        sb.append(task.instruction).append("\n\n")

        val file = snapshot.currentFile
        sb.append("## 任务范围\n")
        sb.append("- 项目：`").append(snapshot.projectName).append("`\n")
        if (!sessionWorkingDirectory.isNullOrBlank()) {
            sb.append("- 工作目录：`").append(sessionWorkingDirectory).append("`\n")
        }
        sb.append("- 当前文件：`").append(file.relativePath).append("`")
        val meta = StringBuilder()
        meta.append(languageDisplay(file.language))
        if (file.lineCount > 0) meta.append("，").append(file.lineCount).append(" 行")
        if (file.unsaved) meta.append("；编辑器内容含未保存修改") else meta.append("；编辑器内容")
        if (!file.inProject) meta.append("；项目外文件")
        sb.append("（").append(meta).append("）\n\n")

        sb.append("## 上下文\n")

        // 1. 选区（全部）
        val selections = snapshot.selections
        val fenceLang = file.language.orEmpty()
        for (sel in selections) {
            sb.append("\n### 所选 ").append(sel.number).append(" — `").append(file.displayName).append("` ")
            sb.append(lineRangeLabel(sel.startLine, sel.endLine))
            sb.append("（偏移 ").append(sel.startOffset).append("-").append(sel.endOffset).append("）\n")
            appendCodeBlock(
                sb = sb,
                code = truncateCode(
                    sel.text,
                    maxChars = MAX_SELECTION_CHARS,
                    maxLines = MAX_SELECTION_LINES,
                    note = "完整选区见 `${file.relativePath}` ${lineRangeLabel(sel.startLine, sel.endLine)}",
                ),
                language = fenceLang,
            )
        }

        // 2. 无选区时：当前符号或（小文件的）当前文件内容
        val symbol = snapshot.symbol
        if (selections.isEmpty()) {
            if (symbol != null) {
                sb.append("\n### 代码符号 — ").append(symbol.label).append("\n")
                sb.append("位置：`").append(file.displayName).append("` ")
                    .append(lineRangeLabel(symbol.startLine, symbol.endLine))
                    .append("（偏移 ").append(symbol.startOffset).append("-").append(symbol.endOffset).append("）")
                if (!symbol.ownerQualifiedName.isNullOrBlank()) {
                    sb.append("；所属：`").append(symbol.ownerQualifiedName).append("`")
                } else if (!symbol.ownerSimpleName.isNullOrBlank()) {
                    sb.append("；所属：`").append(symbol.ownerSimpleName).append("`")
                }
                sb.append("\n")
                appendCodeBlock(
                    sb = sb,
                    code = truncateCode(
                        symbol.text,
                        maxChars = MAX_SYMBOL_CHARS,
                        maxLines = MAX_SYMBOL_LINES,
                        note = "完整符号见 `${file.relativePath}` ${lineRangeLabel(symbol.startLine, symbol.endLine)}",
                    ),
                    language = fenceLang,
                )
            } else if (snapshot.smallFileText != null) {
                sb.append("\n### 当前文件内容（`").append(file.relativePath).append("`，")
                    .append(lineRangeLabel(1, file.lineCount)).append("）\n")
                appendCodeBlock(
                    sb = sb,
                    code = truncateCode(
                        snapshot.smallFileText,
                        maxChars = MAX_FILE_CHARS,
                        maxLines = MAX_FILE_LINES,
                        note = "完整文件见 `${file.relativePath}`",
                    ),
                    language = fenceLang,
                )
            }
        }

        // 3. 光标位置与周边代码（补全任务给更大范围）
        val caret = snapshot.caret
        val containingSymbol = symbol?.takeIf { caret.offset in it.startOffset..it.endOffset }
        sb.append("\n### 光标\n")
        sb.append("`Caret (").append(caret.line).append("-").append(caret.column).append(")`：")
            .append("第 ").append(caret.line).append(" 行第 ").append(caret.column).append(" 列，字符偏移 ")
            .append(caret.offset)
        if (containingSymbol != null) {
            sb.append("；位于").append(containingSymbol.label).append("内")
        } else {
            sb.append("；位于当前文件")
        }
        sb.append("\n")
        if (task == AgentTask.COMPLETE) {
            sb.append("光标前文本：`").append(inlineCode(caret.beforeText.ifEmpty { "（行首）" })).append("`；")
            sb.append("光标后文本：`").append(inlineCode(caret.afterText.ifEmpty { "（行尾）" })).append("`\n")
            sb.append("光标附近代码（").append(lineRangeLabel(caret.wideContextStartLine, caret.wideContextEndLine))
                .append("，补全参考）：\n")
            appendCodeBlock(
                sb = sb,
                code = truncateCode(
                    caret.wideContextText,
                    maxChars = MAX_WIDE_CONTEXT_CHARS,
                    maxLines = MAX_WIDE_CONTEXT_LINES,
                    note = "完整内容见 `${file.relativePath}` ${lineRangeLabel(caret.wideContextStartLine, caret.wideContextEndLine)}",
                ),
                language = fenceLang,
            )
        } else {
            sb.append("光标附近代码（").append(lineRangeLabel(caret.contextStartLine, caret.contextEndLine)).append("）：\n")
            appendCodeBlock(
                sb = sb,
                code = truncateCode(
                    caret.contextText,
                    maxChars = MAX_NEAR_CONTEXT_CHARS,
                    maxLines = MAX_NEAR_CONTEXT_LINES,
                    note = "完整内容见 `${file.relativePath}` ${lineRangeLabel(caret.contextStartLine, caret.contextEndLine)}",
                ),
                language = fenceLang,
            )
        }

        // 4. IDE 警告
        val warnings = when (task) {
            AgentTask.FIX_WARNING -> snapshot.caretWarnings.ifEmpty { snapshot.scopeWarnings.take(3) }
            AgentTask.REVIEW -> snapshot.scopeWarnings.take(MAX_REVIEW_WARNINGS)
            else -> snapshot.caretWarnings.take(3)
        }
        if (warnings.isNotEmpty()) {
            sb.append("\n### IDE 警告（").append(warnings.size).append(" 条）\n")
            for (w in warnings) {
                sb.append("- `[").append(w.severity).append("]` `").append(inlineCode(w.description)).append("` — `")
                    .append(file.displayName).append("` L").append(w.line).append(":C").append(w.column)
                if (!w.toolId.isNullOrBlank()) {
                    sb.append("（检查 `").append(w.toolId).append("`）")
                }
                sb.append("\n")
                if (w.lineText.isNotBlank()) {
                    sb.append("  所在行：`").append(inlineCode(w.lineText.trim())).append("`\n")
                }
            }
        }

        // 5. 其他打开文件（仅路径引用）
        if (snapshot.otherOpenFiles.isNotEmpty()) {
            sb.append("\n### 其他打开文件（仅路径引用，未内联内容）\n")
            for (of in snapshot.otherOpenFiles) {
                sb.append("- `").append(of.displayName).append("` — `").append(of.relativePath).append("`（")
                    .append(languageDisplay(of.language))
                if (of.lineCount > 0) sb.append("，").append(of.lineCount).append(" 行")
                if (of.unsaved) sb.append("，含未保存修改")
                sb.append("）\n")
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
        null, "" -> "文本"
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
            val marker = "// ... [已截断 $omitted 行；$note]"
            text = (lines.take(headCount) + marker + lines.takeLast(tailCount)).joinToString("\n")
        }
        if (text.length > maxChars) {
            val marker = "\n// ... [内容过长已截断；$note]\n"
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
