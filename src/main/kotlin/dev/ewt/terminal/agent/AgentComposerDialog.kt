package dev.ewt.terminal.agent

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.notification.NotificationType
import dev.ewt.terminal.TerminalFileSync
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.ewt.terminal.EmbeddedTerminalProjectService
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * 「交给智能体」弹窗：把 [AgentComposerPanel]（上下文 chip、补充说明、任务胶囊、发送按钮）放进独立弹窗。
 *
 * - 模型对话框（非模态）：点击 chip 跳转编辑器查看代码时弹窗仍保留当前输入，方便对照后再发送；
 * - 发送：关闭弹窗后把草稿交给 [EmbeddedTerminalProjectService.submitAgentDraft]（保持只填入不回车）；
 * - 取消：Esc / 关闭窗口，不发送任何内容；
 * - 输入框因换行增高时自动 pack 调整弹窗高度。
 */
class AgentComposerDialog(
    private val project: Project,
    task: AgentTask,
    snapshot: AgentContextSnapshot,
    private val document: Document,
    private val onDisposed: (AgentComposerDialog) -> Unit = {},
) : DialogWrapper(project, true) {

    private val log = logger<AgentComposerDialog>()

    private var submitting = false
    private val locations = DraftLocations(document, snapshot)
    private val composer = AgentComposerPanel(
        onSubmit = { submission -> submit(submission) },
        onCancel = { close(CANCEL_EXIT_CODE) },
        onNavigate = { chip -> navigateToContext(chip) },
    )

    init {
        composer.showDraft(task, snapshot)
        composer.onPreferredHeightChanged = {
            SwingUtilities.invokeLater {
                if (isShowing) {
                    try {
                        pack()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        init()
        setModal(false)
        setResizable(false)
    }

    override fun getTitle(): String = "交给智能体"

    override fun createCenterPanel(): JComponent {
        val root = object : JPanel(BorderLayout()) {
            override fun getPreferredSize(): Dimension {
                val pref = super.getPreferredSize()
                return Dimension(JBUI.scale(DIALOG_WIDTH_DP), pref.height)
            }
        }
        root.isOpaque = true
        root.background = UIUtil.getPanelBackground()
        root.add(composer, BorderLayout.CENTER)
        return root
    }

    override fun createActions(): Array<Action> = emptyArray()

    override fun getPreferredFocusedComponent(): JComponent = composer.preferredFocusComponent

    override fun show() {
        super.show()
        SwingUtilities.invokeLater {
            if (isShowing) {
                composer.preferredFocusComponent.requestFocusInWindow()
            }
        }
    }

    override fun dispose() {
        try {
            locations.dispose()
            composer.disposeUi()
            super.dispose()
        } finally {
            onDisposed(this)
        }
    }

    private fun submit(submission: AgentComposerSubmission) {
        if (submitting || project.isDisposed) return
        submitting = true
        // Enter 和鼠标走同一条平台事件队列，避免从 Swing 原始键盘回调直接修改文档。
        ApplicationManager.getApplication().invokeLater {
            try {
                if (isShowing && !project.isDisposed) saveAndSend(submission)
            } finally {
                submitting = false
            }
        }
    }

    private fun saveAndSend(submission: AgentComposerSubmission) {
        val snapshot = submission.snapshot
        val refreshed = if (submission.includedKeys.isEmpty()) snapshot else {
            val file = FileDocumentManager.getInstance().getFile(document)
            if (file == null || !file.isValid || file.path != snapshot.currentFile.absolutePath) {
                return staleReference()
            }
            if (!TerminalFileSync.save(project, document)) return
            locations.updated(submission.includedKeys) ?: return staleReference()
        }
        close(OK_EXIT_CODE)
        EmbeddedTerminalProjectService.getInstance(project).submitAgentDraft(submission.copy(snapshot = refreshed))
    }

    private fun staleReference() {
        AgentPromptDispatcher.notifyUser(
            project, "引用位置已失效", "文件已移动或原选区已删除。请重新选择引用位置。",
            NotificationType.WARNING,
        )
    }

    private fun navigateToContext(chip: AgentContextChip) {
        val path = chip.navigateFile ?: return
        try {
            val file = LocalFileSystem.getInstance().findFileByPath(path) ?: return
            if (!file.isValid || file.isDirectory) return
            OpenFileDescriptor(project, file, chip.navigateOffset.coerceAtLeast(0)).navigate(true)
        } catch (t: Throwable) {
            log.warn("EWT agent context navigation failed: kind=${chip.kind}, file=$path", t)
        }
    }

    companion object {
        private const val DIALOG_WIDTH_DP = 480
    }
}
