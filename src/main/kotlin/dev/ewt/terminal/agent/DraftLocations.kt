package dev.ewt.terminal.agent

import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.RangeMarker

internal fun selectionAt(doc: Document, number: Int, start: Int, end: Int): AgentSelection {
    val first = doc.getLineNumber(start)
    val last = doc.getLineNumber(end - 1)
    return AgentSelection(
        number, start, end, first + 1, last + 1,
        start - doc.getLineStartOffset(first) + 1, end - doc.getLineStartOffset(last),
    )
}

/** 非模态弹窗打开后，原引用随编辑和保存时的格式化移动，不随用户新点击的光标移动。 */
internal class DraftLocations(private val doc: Document, private val original: AgentContextSnapshot) {
    private val caret = doc.createRangeMarker(original.caret.offset, original.caret.offset)
    private val selections = original.selections.associate { it.number to doc.createRangeMarker(it.startOffset, it.endOffset) }
    private val symbol = original.symbol?.let { doc.createRangeMarker(it.startOffset, doc.getLineEndOffset(it.endLine - 1)) }
    private val warnings = (original.caretWarnings + original.scopeWarnings).distinct().associateWith {
        doc.createRangeMarker(it.startOffset, it.endOffset)
    }

    fun dispose() {
        caret.dispose()
        symbol?.dispose()
        selections.values.forEach { it.dispose() }
        warnings.values.forEach { it.dispose() }
    }

    private fun position(marker: RangeMarker): AgentCaret {
        val offset = marker.startOffset
        val line = doc.getLineNumber(offset)
        return AgentCaret(line + 1, offset - doc.getLineStartOffset(line) + 1, offset)
    }

    private fun updateWarning(warning: AgentWarning): AgentWarning? {
        val marker = warnings.getValue(warning)
        if (!marker.isValid) return null
        val pos = position(marker)
        return warning.copy(startOffset = pos.offset, endOffset = marker.endOffset, line = pos.line, column = pos.column)
    }

    fun updated(keys: Set<String>): AgentContextSnapshot? {
        val selected = selections.mapNotNull { (number, range) ->
            if (AgentChipKeys.selection(number) !in keys) return@mapNotNull null
            if (!range.isValid || range.endOffset <= range.startOffset) return null
            selectionAt(doc, number, range.startOffset, range.endOffset)
        }
        if (selected.isEmpty() && AgentChipKeys.FILE in keys && !caret.isValid) return null
        val scope = symbol?.takeIf { AgentChipKeys.SYMBOL in keys && it.isValid && it.endOffset > it.startOffset }
        return original.copy(
            currentFile = original.currentFile.copy(unsaved = false, lineCount = doc.lineCount),
            caret = if (caret.isValid) position(caret) else original.caret,
            selections = selected,
            symbol = scope?.let {
                original.symbol?.copy(startOffset = it.startOffset, startLine = doc.getLineNumber(it.startOffset) + 1,
                    endLine = doc.getLineNumber(it.endOffset - 1) + 1)
            },
            caretWarnings = original.caretWarnings.mapNotNull(::updateWarning),
            scopeWarnings = original.scopeWarnings.mapNotNull(::updateWarning),
        )
    }
}
