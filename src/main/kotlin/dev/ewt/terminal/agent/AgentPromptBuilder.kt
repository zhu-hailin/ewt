package dev.ewt.terminal.agent

/** 菜单文案、源码和诊断原文都不进入提示词。发送和复制共用此格式。 */
object AgentPromptBuilder {
    fun build(
        task: AgentTask,
        snapshot: AgentContextSnapshot,
        userNote: String? = null,
        mask: AgentContextMask = AgentContextMask(),
    ): String = buildList {
        task.actionName?.let { add("Selected action: $it") }
        val file = snapshot.currentFile
        if (mask.includeFile) {
            add("File: ${file.relativePath}" + if (file.unsaved) " (unsaved)" else "")
        }
        val selections = snapshot.selections.filter { mask.includedSelections?.contains(it.number) != false }
        if (selections.isNotEmpty()) {
            for (selection in selections) {
                val start = "L${selection.startLine}:C${selection.startColumn}"
                val end = "L${selection.endLine}:C${selection.endColumn}"
                add("Selection: " + if (start == end) start else "$start-$end")
            }
        } else {
            if (mask.includeFile) add("Cursor: L${snapshot.caret.line}:C${snapshot.caret.column}")
            val symbol = snapshot.symbol
            if (mask.includeSymbol && snapshot.selections.isEmpty() && symbol != null) {
                val range = if (symbol.startLine == symbol.endLine) "L${symbol.startLine}"
                    else "L${symbol.startLine}-L${symbol.endLine}"
                add("Symbol range: $range")
            }
        }
        if (task == AgentTask.FIX_WARNING && mask.includeWarnings) {
            val warnings = if (snapshot.selections.isEmpty()) {
                snapshot.caretWarnings.ifEmpty { snapshot.scopeWarnings.take(3) }
            } else {
                snapshot.scopeWarnings.filter { warning ->
                    selections.any { warning.startOffset < it.endOffset && warning.endOffset >= it.startOffset }
                }
            }
            warnings.map { "L${it.line}:C${it.column}" }.distinct().forEach { add("Diagnostic: $it") }
        }
        val note = userNote.orEmpty().replace("\r\n", "\n").replace('\r', '\n')
            .replace(Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]"), "").trim()
        if (note.isNotEmpty()) add("Note: $note")
    }.joinToString("\n")
}
