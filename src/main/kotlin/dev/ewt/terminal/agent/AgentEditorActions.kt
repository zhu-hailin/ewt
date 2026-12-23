package dev.ewt.terminal.agent

import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.Messages
import com.intellij.psi.PsiDocumentManager
import dev.ewt.terminal.EmbeddedTerminalProjectService
import dev.ewt.terminal.TerminalIcons
import dev.ewt.terminal.TerminalSessionVirtualFile

/**
 * 编辑器右键菜单中的「交给智能体 ▸」子菜单。
 *
 * 只有当前存在可用的文本编辑器时显示；有选区时任务作用于全部选区，无选区时自动退化为
 * 当前符号 / 光标位置 / 当前文件。任务列表固定，不随智能体数量复制。
 */
class AgentEditorPopupGroup : DefaultActionGroup("交给智能体", true), DumbAware {
    init {
        // 右键菜单项显示插件 Logo（与工具窗口图标一致）。
        templatePresentation.icon = TerminalIcons.embeddedTerminal
        for (task in AgentTask.entries) {
            if (task == AgentTask.REFERENCE) addSeparator()
            add(AgentSendAction(task))
        }
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        super.update(e)
        val editor = e.getData(CommonDataKeys.EDITOR)
        val visible = e.project != null && editor != null && !editor.isDisposed
        e.presentation.text = "交给智能体"
        e.presentation.description = "把当前代码上下文交给 Codex / Claude / OpenCode 终端会话（只填入输入框，不自动回车）"
        e.presentation.isEnabledAndVisible = visible
    }
}

private class AgentSendAction(private val task: AgentTask) : DumbAwareAction(task.menuTitle, task.description, null) {
    private val log = logger<AgentSendAction>()

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        super.update(e)
        val editor = e.getData(CommonDataKeys.EDITOR)
        val hasEditor = e.project != null && editor != null && !editor.isDisposed
        var hasSelection = false
        if (editor != null && !editor.isDisposed) {
            hasSelection = try {
                editor.caretModel.allCarets.any { it.hasSelection() } || editor.selectionModel.hasSelection()
            } catch (_: Throwable) {
                false
            }
        }
        e.presentation.isEnabledAndVisible = hasEditor
        e.presentation.text = if (hasSelection && task.selectedMenuTitle != null) task.selectedMenuTitle else task.menuTitle
        e.presentation.description = task.description
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        if (editor.isDisposed) return
        val virtualFile = try {
            editor.virtualFile
        } catch (_: Throwable) {
            null
        } ?: e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        if (virtualFile is TerminalSessionVirtualFile || !virtualFile.isValid || virtualFile.isDirectory) return

        val document = editor.document
        try {
            PsiDocumentManager.getInstance(project).commitDocument(document)
        } catch (_: Throwable) {
        }
        val snapshot = try {
            ApplicationManager.getApplication().runReadAction<AgentContextSnapshot?, RuntimeException> {
                AgentContextCollector.collect(project, editor, virtualFile, document)
            }
        } catch (t: Throwable) {
            log.warn("EWT agent context collection failed: task=$task", t)
            null
        }
        if (snapshot == null) {
            AgentPromptDispatcher.notifyUser(
                project,
                "无法读取当前代码上下文",
                "请确认当前编辑器是本地文本文件后再试。",
                NotificationType.WARNING,
            )
            return
        }

        if (task == AgentTask.FIX_WARNING && snapshot.caretWarnings.isEmpty() && snapshot.scopeWarnings.isEmpty()) {
            AgentPromptDispatcher.notifyUser(
                project,
                "没有可用的 IDE 警告",
                "光标/选区处或当前文件中没有找到 IDE 警告。请把光标移到警告处或等待 IDE 分析完成后再试。",
                NotificationType.INFORMATION,
            )
            return
        }

        // 允许用户在发送前补一句自己的说明（可留空直接确定；取消则不发送）。
        val taskLabel = if (snapshot.selections.isNotEmpty() && task.selectedMenuTitle != null) {
            task.selectedMenuTitle
        } else {
            task.menuTitle
        }
        val userNote = Messages.showInputDialog(
            project,
            "可选：补充给智能体的说明（留空则只发送任务与上下文）：",
            "交给智能体 - $taskLabel",
            Messages.getQuestionIcon(),
        ) ?: return

        val service = EmbeddedTerminalProjectService.getInstance(project)
        val target = service.resolveAgentTarget()
        if (target == null) {
            val prompt = AgentPromptBuilder.build(task, snapshot, userNote)
            AgentPromptDispatcher.submitCopyFallback(
                project,
                prompt,
                "当前项目没有已打开的 Codex / Claude / OpenCode 智能体会话",
            )
            log.info(
                "EWT agent prompt fallback (no session): task=$task, file=${snapshot.currentFile.displayName}, " +
                    "selections=${snapshot.selections.size}, noteChars=${userNote.length}, chars=${prompt.length}"
            )
            return
        }

        val prompt = AgentPromptBuilder.build(task, snapshot, userNote)
        val revealed = service.revealAgentSession(target)
        AgentPromptDispatcher.submit(project, target, prompt, task, revealed)
        log.info(
            "EWT agent prompt queued: task=$task, target=${target.kind}, revealed=$revealed, " +
                "file=${snapshot.currentFile.displayName}, selections=${snapshot.selections.size}, " +
                "hasSymbol=${snapshot.symbol != null}, caretWarnings=${snapshot.caretWarnings.size}, " +
                "noteChars=${userNote.length}, chars=${prompt.length}"
        )
    }
}
