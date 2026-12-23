package dev.ewt.terminal.agent

/** 侧栏上下文 chip 的稳定 key，用于移除与重新加入。 */
object AgentChipKeys {
    const val FILE = "file"
    const val SYMBOL = "symbol"
    const val SNIPPET = "snippet"
    const val WARNINGS = "warnings"
    const val OTHER_FILES = "otherFiles"

    fun selection(number: Int): String = "selection:$number"
}

enum class AgentChipKind { FILE, SYMBOL, SELECTION, CARET_SNIPPET, WARNINGS, OTHER_FILES, OTHER }

enum class AgentChipIcon {
    JAVA, XML, JSON, YAML, PROPERTIES, FILE,
    CLASS, INTERFACE, ENUM, METHOD, FIELD, CONSTANT, VARIABLE, PARAMETER,
    CARET, SELECTION, WARNING, FILES,
}

/**
 * 侧栏上下文 chip 的展示模型：标签、提示、点击跳转位置。
 * 真正的上下文内容仍在 [AgentContextSnapshot] 中，由 [AgentContextChips.maskFor] 按 chip 取舍后交给 [AgentPromptBuilder]。
 */
data class AgentContextChip(
    val key: String,
    val kind: AgentChipKind,
    val label: String,
    val tooltip: String,
    val navigateFile: String?,
    val navigateOffset: Int = 0,
    val icon: AgentChipIcon,
)

object AgentContextChips {

    /** 为一份上下文快照生成所有可用 chip（按展示顺序）。 */
    fun build(snapshot: AgentContextSnapshot): List<AgentContextChip> {
        val file = snapshot.currentFile
        val caret = snapshot.caret
        val result = ArrayList<AgentContextChip>()

        result.add(
            AgentContextChip(
                key = AgentChipKeys.FILE,
                kind = AgentChipKind.FILE,
                label = file.displayName,
                tooltip = buildString {
                    append(file.relativePath)
                    append(" · ").append(languageDisplay(file.language))
                    if (file.lineCount > 0) append(" · ").append(file.lineCount).append(" 行")
                    if (file.unsaved) append(" · 未保存")
                    append("\n当前文件与光标位置；点击在编辑器中定位，× 移除")
                },
                navigateFile = file.absolutePath,
                navigateOffset = caret.offset,
                icon = fileIcon(file.language),
            ),
        )

        val selections = snapshot.selections
        val symbol = snapshot.symbol
        if (selections.isEmpty() && symbol != null) {
            result.add(
                AgentContextChip(
                    key = AgentChipKeys.SYMBOL,
                    kind = AgentChipKind.SYMBOL,
                    label = shortSymbolName(symbol.label),
                    tooltip = buildString {
                        append("当前符号：").append(symbol.label)
                        append("，位于 ").append(lineRangeLabel(symbol.startLine, symbol.endLine))
                        if (!symbol.ownerQualifiedName.isNullOrBlank()) {
                            append("\n所属类型：").append(symbol.ownerQualifiedName)
                        }
                        append("\n点击定位到符号开头，× 不把符号信息交给智能体")
                    },
                    navigateFile = file.absolutePath,
                    navigateOffset = symbol.startOffset,
                    icon = symbolIcon(symbol.kind),
                ),
            )
        }

        if (selections.isNotEmpty()) {
            for (sel in selections) {
                result.add(
                    AgentContextChip(
                        key = AgentChipKeys.selection(sel.number),
                        kind = AgentChipKind.SELECTION,
                        label = "选区 ${sel.number} (${lineRangeLabel(sel.startLine, sel.endLine)})",
                        tooltip = "已选中的代码：${lineRangeLabel(sel.startLine, sel.endLine)}" +
                            "（${sel.endOffset - sel.startOffset} 字符）\n点击定位到选区开头，× 不把这段代码交给智能体",
                        navigateFile = file.absolutePath,
                        navigateOffset = sel.startOffset,
                        icon = AgentChipIcon.SELECTION,
                    ),
                )
            }
        } else if (snapshot.snippetText.isNotBlank()) {
            result.add(
                AgentContextChip(
                    key = AgentChipKeys.SNIPPET,
                    kind = AgentChipKind.CARET_SNIPPET,
                    label = "Caret (${snapshot.snippetStartLine}-${snapshot.snippetEndLine})",
                    tooltip = "光标位于第 ${caret.line} 行第 ${caret.column} 列\n" +
                        "附带附近第 ${snapshot.snippetStartLine}-${snapshot.snippetEndLine} 行代码片段" +
                        "（不会内联整个类或文件）\n点击定位到光标，× 不附带这段片段",
                    navigateFile = file.absolutePath,
                    navigateOffset = caret.offset,
                    icon = AgentChipIcon.CARET,
                ),
            )
        }

        val warnings = snapshot.scopeWarnings.ifEmpty { snapshot.caretWarnings }
        if (warnings.isNotEmpty()) {
            val first = snapshot.scopeWarnings.firstOrNull() ?: snapshot.caretWarnings.first()
            result.add(
                AgentContextChip(
                    key = AgentChipKeys.WARNINGS,
                    kind = AgentChipKind.WARNINGS,
                    label = "警告 (${warnings.size})",
                    tooltip = "IDE 警告 ${warnings.size} 条；点击定位到第一条\n首条：${first.severity} · ${first.description}\n× 不把警告交给智能体",
                    navigateFile = file.absolutePath,
                    navigateOffset = first.startOffset,
                    icon = AgentChipIcon.WARNING,
                ),
            )
        }

        if (snapshot.otherOpenFiles.isNotEmpty()) {
            val first = snapshot.otherOpenFiles.first()
            result.add(
                AgentContextChip(
                    key = AgentChipKeys.OTHER_FILES,
                    kind = AgentChipKind.OTHER_FILES,
                    label = "其他文件 (${snapshot.otherOpenFiles.size})",
                    tooltip = snapshot.otherOpenFiles.joinToString("\n", prefix = "仅附带路径的其他打开文件：\n", limit = 8) {
                        "${it.displayName}  (${it.relativePath})"
                    } + "\n点击打开第一个文件，× 不附带这些路径",
                    navigateFile = first.absolutePath,
                    navigateOffset = 0,
                    icon = AgentChipIcon.FILES,
                ),
            )
        }

        return result
    }

    /** 把当前保留的 chip key 集合映射为提示词装配掩码。 */
    fun maskFor(snapshot: AgentContextSnapshot, includedKeys: Set<String>): AgentContextMask {
        val hasSelections = snapshot.selections.isNotEmpty()
        return AgentContextMask(
            includeFile = AgentChipKeys.FILE in includedKeys,
            includeSymbol = AgentChipKeys.SYMBOL in includedKeys,
            includeCaretSnippet = AgentChipKeys.SNIPPET in includedKeys,
            includedSelections = if (hasSelections) {
                snapshot.selections.filter { AgentChipKeys.selection(it.number) in includedKeys }
                    .map { it.number }
                    .toSet()
            } else {
                null
            },
            includeWarnings = AgentChipKeys.WARNINGS in includedKeys,
            includeOtherFiles = AgentChipKeys.OTHER_FILES in includedKeys,
        )
    }

    private fun shortSymbolName(label: String): String {
        val afterKind = label.substringAfter(' ', label).trim()
        return afterKind.removeSuffix("()").ifEmpty { label }
    }

    private fun lineRangeLabel(startLine: Int, endLine: Int): String =
        if (startLine == endLine) "L$startLine" else "L$startLine-L$endLine"

    private fun fileIcon(language: String?): AgentChipIcon = when (language?.lowercase()) {
        "java" -> AgentChipIcon.JAVA
        "xml" -> AgentChipIcon.XML
        "json" -> AgentChipIcon.JSON
        "yaml" -> AgentChipIcon.YAML
        "properties" -> AgentChipIcon.PROPERTIES
        else -> AgentChipIcon.FILE
    }

    private fun symbolIcon(kind: SymbolKind): AgentChipIcon = when (kind) {
        SymbolKind.CLASS -> AgentChipIcon.CLASS
        SymbolKind.INTERFACE -> AgentChipIcon.INTERFACE
        SymbolKind.ENUM -> AgentChipIcon.ENUM
        SymbolKind.METHOD -> AgentChipIcon.METHOD
        SymbolKind.FIELD -> AgentChipIcon.FIELD
        SymbolKind.CONSTANT -> AgentChipIcon.CONSTANT
        SymbolKind.VARIABLE -> AgentChipIcon.VARIABLE
        SymbolKind.PARAMETER -> AgentChipIcon.PARAMETER
        SymbolKind.OTHER -> AgentChipIcon.METHOD
    }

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
}
