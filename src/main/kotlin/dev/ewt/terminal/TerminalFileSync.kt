package dev.ewt.terminal

import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import dev.ewt.terminal.agent.AgentPromptDispatcher

/** 原生焦点回调只投递事件，文档状态和保存均由 EDT 处理。 */
internal class TerminalFileSync(private val project: Project, owner: Disposable) {
    private val connection = project.messageBus.connect(owner)
    private var current: TerminalSession? = null
    private var disposed = false

    init {
        connection.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun selectionChanged(event: FileEditorManagerEvent) {
                // 终端停靠在编辑器标签时，切换后 selectedTextEditor 已经为空。
                if (event.newFile is TerminalSessionVirtualFile) {
                    (event.oldEditor as? TextEditor)?.editor?.document?.let { saveCurrent(it) }
                } else if (event.oldFile is TerminalSessionVirtualFile) {
                    current?.let { leave(it) }
                }
            }
        })
    }

    fun dispose() {
        disposed = true
        connection.disconnect()
        current = null
    }

    private fun saveCurrent(document: Document) {
        val file = FileDocumentManager.getInstance().getFile(document) ?: return
        if (file.isInLocalFileSystem && file.isValid) save(project, document)
    }

    fun enter(session: TerminalSession) {
        ApplicationManager.getApplication().invokeLater {
            if (disposed || project.isDisposed || session.isClosed || current === session) return@invokeLater
            val entering = current == null
            current = session
            if (entering) FileEditorManager.getInstance(project).selectedTextEditor?.document?.let { saveCurrent(it) }
        }
    }

    fun leave(session: TerminalSession) {
        ApplicationManager.getApplication().invokeLater {
            if (disposed || project.isDisposed || current !== session) return@invokeLater
            current = null
            val open = FileEditorManager.getInstance(project).openFiles.filter { it.isValid && it.isInLocalFileSystem }
            if (open.isNotEmpty()) LocalFileSystem.getInstance().refreshFiles(open, true, false, null)
        }
    }

    companion object {
        fun save(project: Project, document: Document): Boolean {
            val manager = FileDocumentManager.getInstance()
            val file = manager.getFile(document) ?: return false
            if (file.isValid && file.isInLocalFileSystem) {
                if (!manager.isDocumentUnsaved(document)) return true
                // 由 IDEA 检查磁盘版本、冲突队列和保存否决，绝不强制覆盖或重新加载。
                try {
                    // Swing 的键盘 Action 在 EDT 上执行，但不一定持有平台写意图锁。
                    WriteIntentReadAction.run { manager.saveDocument(document) }
                    if (file.isValid && !manager.isDocumentUnsaved(document)) return true
                } catch (e: java.io.IOException) {
                    logger<TerminalFileSync>().warn("EWT document save failed", e)
                }
            }
            AgentPromptDispatcher.notifyUser(project, "文件未同步",
                "无法保存 ${file.name}。请检查文件权限或处理 IDEA 的冲突提示后再交给智能体。",
                NotificationType.WARNING)
            return false
        }
    }
}
