package dev.ewt.terminal.agent

import com.intellij.codeInsight.TargetElementUtil
import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerImpl
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiField
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiVariable
import com.intellij.psi.util.PsiTreeUtil
import dev.ewt.terminal.TerminalSessionVirtualFile

/**
 * 从当前编辑器采集「交给智能体」的上下文快照：
 * 当前文件、选区（可多个）、光标位置与周边代码、当前符号、IDE 警告、其他已打开文件。
 *
 * 必须在读操作（ReadAction）内、EDT 上调用；每一块独立 try/catch，任何一块失败都降级而不是整体失败。
 */
object AgentContextCollector {
    private val log = logger<AgentContextCollector>()

    fun collect(project: Project, editor: Editor, virtualFile: VirtualFile, document: Document): AgentContextSnapshot? {
        if (editor.isDisposed || !virtualFile.isValid || virtualFile.isDirectory) return null
        val text = try {
            document.text
        } catch (t: Throwable) {
            log.warn("EWT agent context: cannot read document text", t)
            return null
        }
        val baseDir = try {
            project.guessProjectDir()
        } catch (_: Throwable) {
            null
        }
        val psiFile = try {
            PsiDocumentManager.getInstance(project).getPsiFile(document)
        } catch (_: Throwable) {
            null
        }

        val currentFile = makeFileRef(virtualFile, baseDir, document, psiFile)
        val selections = collectSelections(editor, document)
        val symbol = try {
            collectSymbol(editor, document, psiFile, virtualFile)
        } catch (t: Throwable) {
            log.warn("EWT agent context: symbol collection failed", t)
            null
        }
        val caret = collectCaret(editor, document)
        val warnings = try {
            collectWarnings(project, document)
        } catch (t: Throwable) {
            log.warn("EWT agent context: warnings collection failed", t)
            emptyList()
        }
        val caretWarnings = warningsAtOffset(warnings, caret.offset).take(3)
        val scopeWarnings = warningsInScope(warnings, selections).take(20)
        val otherOpenFiles = try {
            collectOtherOpenFiles(project, virtualFile, baseDir)
        } catch (t: Throwable) {
            log.warn("EWT agent context: open files collection failed", t)
            emptyList()
        }
        val smallFileText = if (currentFile.lineCount <= 120 && text.length <= 12000) text else null

        return AgentContextSnapshot(
            projectName = project.name,
            basePath = baseDir?.path ?: project.basePath,
            currentFile = currentFile,
            smallFileText = smallFileText,
            caret = caret,
            selections = selections,
            symbol = symbol,
            caretWarnings = caretWarnings,
            scopeWarnings = scopeWarnings,
            otherOpenFiles = otherOpenFiles,
        )
    }

    // ------------------------------------------------------------------ 选区

    private fun collectSelections(editor: Editor, document: Document): List<AgentSelection> {
        val len = document.textLength
        val ranges = ArrayList<Pair<Int, Int>>()
        try {
            for (caret in editor.caretModel.allCarets) {
                if (!caret.hasSelection()) continue
                val range = caret.selectionRange
                ranges.add(range.startOffset.coerceIn(0, len) to range.endOffset.coerceIn(0, len))
            }
            if (ranges.isEmpty()) {
                val sm = editor.selectionModel
                if (sm.hasSelection()) {
                    ranges.add(sm.selectionStart.coerceIn(0, len) to sm.selectionEnd.coerceIn(0, len))
                }
            }
        } catch (t: Throwable) {
            log.warn("EWT agent context: selection collection failed", t)
        }
        val unique = ranges
            .filter { it.second > it.first }
            .distinct()
            .sortedBy { it.first }
            .take(MAX_SELECTIONS)
        if (unique.isEmpty()) return emptyList()
        val result = ArrayList<AgentSelection>(unique.size)
        for ((start, end) in unique) {
            try {
                val startLineIdx = document.getLineNumber(start)
                val endLineIdx = document.getLineNumber((end - 1).coerceAtLeast(start))
                val startCol = start - document.getLineStartOffset(startLineIdx) + 1
                val endCol = (end - 1).coerceAtLeast(start) - document.getLineStartOffset(endLineIdx) + 1
                val text = document.getText(TextRange(start, end))
                result.add(
                    AgentSelection(
                        number = result.size + 1,
                        startOffset = start,
                        endOffset = end,
                        startLine = startLineIdx + 1,
                        endLine = endLineIdx + 1,
                        startColumn = startCol,
                        endColumn = endCol,
                        text = text,
                    ),
                )
            } catch (t: Throwable) {
                log.warn("EWT agent context: cannot snapshot selection $start..$end", t)
            }
        }
        return result
    }

    // ------------------------------------------------------------------ 光标

    private fun collectCaret(editor: Editor, document: Document): AgentCaret {
        val offset = try {
            editor.caretModel.primaryCaret.offset.coerceIn(0, document.textLength)
        } catch (_: Throwable) {
            0
        }
        val lineIdx = document.getLineNumber(offset)
        val lineStart = document.getLineStartOffset(lineIdx)
        val lineEnd = document.getLineEndOffset(lineIdx)
        val lineText = safeText(document, lineStart, lineEnd)
        val column = offset - lineStart + 1
        val cut = column.coerceIn(1, lineText.length + 1) - 1
        val before = lineText.substring(0, cut.coerceIn(0, lineText.length))
        val after = lineText.substring(cut.coerceIn(0, lineText.length))
        val (nearText, nearStart, nearEnd) = contextAround(document, lineIdx, 3)
        val (wideText, wideStart, wideEnd) = contextAround(document, lineIdx, 40)
        return AgentCaret(
            line = lineIdx + 1,
            column = column,
            offset = offset,
            lineText = lineText,
            beforeText = before,
            afterText = after,
            contextText = nearText,
            contextStartLine = nearStart,
            contextEndLine = nearEnd,
            wideContextText = wideText,
            wideContextStartLine = wideStart,
            wideContextEndLine = wideEnd,
        )
    }

    private fun contextAround(document: Document, lineIdx: Int, radius: Int): Triple<String, Int, Int> {
        val startLine = (lineIdx - radius).coerceAtLeast(0)
        val endLine = (lineIdx + radius).coerceAtMost((document.lineCount - 1).coerceAtLeast(0))
        val startOffset = document.getLineStartOffset(startLine)
        val endOffset = document.getLineEndOffset(endLine)
        return Triple(safeText(document, startOffset, endOffset), startLine + 1, endLine + 1)
    }

    private fun safeText(document: Document, start: Int, end: Int): String = try {
        if (end > start) document.getText(TextRange(start, end)) else ""
    } catch (_: Throwable) {
        ""
    }

    // ------------------------------------------------------------------ 符号

    private fun collectSymbol(editor: Editor, document: Document, psiFile: PsiFile?, virtualFile: VirtualFile): AgentSymbol? {
        if (psiFile == null) return null
        val offset = try {
            editor.caretModel.offset.coerceIn(0, document.textLength)
        } catch (_: Throwable) {
            0
        }
        var element: PsiElement? = null
        try {
            val flags = TargetElementUtil.ELEMENT_NAME_ACCEPTED or
                TargetElementUtil.REFERENCED_ELEMENT_ACCEPTED or
                TargetElementUtil.LOOKUP_ITEM_ACCEPTED
            element = TargetElementUtil.findTargetElement(editor, flags)
        } catch (_: Throwable) {
            // Dumb 模式或索引未就绪时退化到叶子节点的命名祖先
        }
        if (element == null || element is PsiFile || element.containingFile?.virtualFile != virtualFile) {
            val leaf = try {
                psiFile.findElementAt(offset)
            } catch (_: Throwable) {
                null
            }
            element = leaf?.let { e ->
                try {
                    PsiTreeUtil.getParentOfType(e, PsiNamedElement::class.java, false)
                } catch (_: Throwable) {
                    null
                }
            }
        }
        val named = element as? PsiNamedElement ?: return null
        val name = named.name?.takeIf { it.isNotBlank() } ?: return null

        var kind = SymbolKind.OTHER
        var label = "symbol $name"
        var ownerSimple: String? = null
        var ownerQualified: String? = null
        when (named) {
            is PsiClass -> {
                kind = when {
                    named.isInterface -> SymbolKind.INTERFACE
                    named.isEnum -> SymbolKind.ENUM
                    else -> SymbolKind.CLASS
                }
                val prefix = when (kind) {
                    SymbolKind.INTERFACE -> "interface"
                    SymbolKind.ENUM -> "enum"
                    else -> "class"
                }
                label = "$prefix $name"
                ownerSimple = named.containingClass?.name
                ownerQualified = named.containingClass?.qualifiedName
            }
            is PsiMethod -> {
                kind = SymbolKind.METHOD
                label = "method $name()"
                ownerSimple = named.containingClass?.name
                ownerQualified = named.containingClass?.qualifiedName
            }
            is PsiField -> {
                ownerSimple = named.containingClass?.name
                ownerQualified = named.containingClass?.qualifiedName
                if (named.hasModifierProperty(PsiModifier.STATIC) && named.hasModifierProperty(PsiModifier.FINAL)) {
                    kind = SymbolKind.CONSTANT
                    label = "constant $name"
                } else {
                    kind = SymbolKind.FIELD
                    label = "field $name"
                }
            }
            is PsiParameter -> {
                kind = SymbolKind.PARAMETER
                label = "parameter $name"
            }
            is PsiLocalVariable -> {
                kind = SymbolKind.VARIABLE
                label = "variable $name"
            }
            is PsiVariable -> {
                kind = SymbolKind.VARIABLE
                label = "variable $name"
            }
        }
        val range = try {
            named.textRange
        } catch (_: Throwable) {
            null
        } ?: return null
        val len = document.textLength
        val start = range.startOffset.coerceIn(0, len)
        val end = range.endOffset.coerceIn(start, len)
        if (end <= start) return null
        val startLineIdx = document.getLineNumber(start)
        val endLineIdx = document.getLineNumber((end - 1).coerceAtLeast(start))
        val symbolText = safeText(document, start, end)
        if (symbolText.isBlank()) return null
        return AgentSymbol(
            label = label,
            name = name,
            ownerSimpleName = ownerSimple,
            ownerQualifiedName = ownerQualified,
            kind = kind,
            startOffset = start,
            endOffset = end,
            startLine = startLineIdx + 1,
            endLine = endLineIdx + 1,
            text = symbolText,
        )
    }

    // ------------------------------------------------------------------ 警告

    private fun collectWarnings(project: Project, document: Document): List<AgentWarning> {
        val text = document.text
        val result = ArrayList<AgentWarning>()
        val highlights = try {
            DaemonCodeAnalyzerImpl.getHighlights(document, HighlightSeverity.WEAK_WARNING, project)
        } catch (t: Throwable) {
            log.warn("EWT agent context: DaemonCodeAnalyzerImpl.getHighlights failed", t)
            return emptyList()
        }
        for (hi in highlights) {
            try {
                val severity = hi.severity
                if (severity < HighlightSeverity.WEAK_WARNING) continue
                if (severity == HighlightSeverity.INFORMATION ||
                    severity == HighlightSeverity.TEXT_ATTRIBUTES
                ) {
                    continue
                }
                val desc = hi.description?.trim().orEmpty()
                if (desc.isEmpty()) continue
                val start = hi.startOffset.coerceIn(0, text.length)
                val end = hi.endOffset.coerceIn(start, text.length)
                val lineIdx = document.getLineNumber(start)
                val lineStart = document.getLineStartOffset(lineIdx)
                val lineEnd = document.getLineEndOffset(lineIdx)
                val label = when {
                    severity >= HighlightSeverity.ERROR -> "Error"
                    severity >= HighlightSeverity.WARNING -> "Warning"
                    severity >= HighlightSeverity.WEAK_WARNING -> "Weak Warning"
                    else -> "Info"
                }
                val lineText = safeText(document, lineStart, lineEnd).trimEnd()
                result.add(
                    AgentWarning(
                        severity = label,
                        description = desc,
                        toolId = hi.inspectionToolId,
                        startOffset = start,
                        endOffset = end,
                        line = lineIdx + 1,
                        column = start - lineStart + 1,
                        lineText = lineText,
                    ),
                )
            } catch (_: Throwable) {
            }
        }
        return result
    }

    private fun severityRank(label: String): Int = when (label) {
        "Error" -> 3
        "Warning" -> 2
        "Weak Warning" -> 1
        else -> 0
    }

    private fun warningsAtOffset(warnings: List<AgentWarning>, offset: Int): List<AgentWarning> =
        warnings.filter { w ->
            if (w.startOffset == w.endOffset) {
                w.startOffset == offset
            } else {
                offset >= w.startOffset && offset <= w.endOffset
            }
        }.sortedWith(
            compareByDescending<AgentWarning> { severityRank(it.severity) }
                .thenBy { (it.endOffset - it.startOffset).coerceAtLeast(0) }
                .thenBy { it.startOffset },
        )

    private fun warningsInScope(warnings: List<AgentWarning>, selections: List<AgentSelection>): List<AgentWarning> {
        val inScope = if (selections.isEmpty()) {
            warnings
        } else {
            warnings.filter { w ->
                selections.any { sel ->
                    if (w.startOffset == w.endOffset) {
                        w.startOffset in sel.startOffset..sel.endOffset
                    } else {
                        w.startOffset < sel.endOffset && w.endOffset > sel.startOffset
                    }
                }
            }
        }
        return inScope.sortedWith(
            compareByDescending<AgentWarning> { severityRank(it.severity) }
                .thenBy { it.line }
                .thenBy { it.column },
        )
    }

    // ------------------------------------------------------------------ 文件

    private fun collectOtherOpenFiles(project: Project, current: VirtualFile, baseDir: VirtualFile?): List<AgentFileRef> {
        val open = try {
            FileEditorManager.getInstance(project).openFiles.toList()
        } catch (_: Throwable) {
            emptyList()
        }
        val manager = FileDocumentManager.getInstance()
        val refs = ArrayList<AgentFileRef>()
        for (vf in open) {
            try {
                if (vf == current || !vf.isValid || vf.isDirectory) continue
                if (vf is TerminalSessionVirtualFile) continue
                val doc = manager.getDocument(vf) ?: continue
                refs.add(makeFileRef(vf, baseDir, doc, null))
            } catch (_: Throwable) {
            }
        }
        return refs.distinctBy { it.absolutePath }.sortedBy { it.displayName.lowercase() }.take(MAX_OPEN_FILES)
    }

    private fun makeFileRef(vf: VirtualFile, baseDir: VirtualFile?, document: Document?, psiFile: PsiFile?): AgentFileRef {
        val rel = try {
            baseDir?.let { VfsUtilCore.getRelativePath(vf, it, '/') }
        } catch (_: Throwable) {
            null
        }
        val lineCount = document?.lineCount ?: 0
        val unsaved = try {
            document != null && FileDocumentManager.getInstance().isDocumentUnsaved(document)
        } catch (_: Throwable) {
            false
        }
        return AgentFileRef(
            displayName = vf.name,
            relativePath = rel ?: vf.path,
            absolutePath = vf.path,
            language = languageFor(vf, psiFile),
            lineCount = lineCount,
            unsaved = unsaved,
            inProject = rel != null,
        )
    }

    private fun languageFor(vf: VirtualFile, psiFile: PsiFile?): String? {
        val ext = vf.extension?.lowercase()
        val mapped = when (ext) {
            "java" -> "java"
            "kt", "kts" -> "kotlin"
            "groovy", "gradle" -> "groovy"
            "js", "mjs", "cjs" -> "javascript"
            "jsx" -> "jsx"
            "ts" -> "typescript"
            "tsx" -> "tsx"
            "py" -> "python"
            "json", "jsonc" -> "json"
            "xml", "xsd", "xsl" -> "xml"
            "html", "htm" -> "html"
            "css" -> "css"
            "scss" -> "scss"
            "less" -> "less"
            "sql" -> "sql"
            "md", "markdown" -> "markdown"
            "yml", "yaml" -> "yaml"
            "properties" -> "properties"
            "sh", "bash", "zsh" -> "bash"
            "ps1", "psm1" -> "powershell"
            "go" -> "go"
            "rs" -> "rust"
            "c", "h" -> "c"
            "cc", "cpp", "cxx", "hpp", "hh" -> "cpp"
            "cs" -> "csharp"
            "rb" -> "ruby"
            "php" -> "php"
            "vue" -> "vue"
            "svelte" -> "svelte"
            "txt", "log" -> "text"
            else -> null
        }
        if (mapped != null) return mapped
        return try {
            psiFile?.language?.id?.takeIf { it.isNotBlank() && it != "TEXT" && it != "Plain text" }
        } catch (_: Throwable) {
            null
        }
    }

    private const val MAX_SELECTIONS = 10
    private const val MAX_OPEN_FILES = 12
}
