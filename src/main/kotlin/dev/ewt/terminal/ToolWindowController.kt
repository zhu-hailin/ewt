package dev.ewt.terminal

import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.JBPopupMenu
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindow
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.content.ContentFactory
import dev.ewt.terminal.agent.AgentComposerDialog
import dev.ewt.terminal.agent.AgentComposerSubmission
import dev.ewt.terminal.agent.AgentContextChips
import dev.ewt.terminal.agent.AgentContextSnapshot
import dev.ewt.terminal.agent.AgentPromptBuilder
import dev.ewt.terminal.agent.AgentPromptDispatcher
import dev.ewt.terminal.agent.AgentTask
import dev.ewt.terminal.win32.Win32
import java.awt.Component
import java.awt.Point
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JComponent

/**
 * 管理一个项目内 Embedded Windows Terminal 工具窗口的所有会话与呈现位置。
 *
 * 每个会话可处于两种位置之一：
 * - TOOL_WINDOW：右侧工具窗口，顶部会话标签列表，所有 WT 子窗口共享同一个 Canvas 宿主；
 * - EDITOR：编辑器标签页，像代码文件一样参与原生标签页/拆分/关闭等操作，拥有自己的 Canvas 宿主。
 *
 * 两种位置之间移动时复用同一个 TerminalSession 和同一个 Windows Terminal 窗口，只把 WT 子窗口重设父窗口。
 * 所有方法均在 EDT 调用（会话后台线程回调除外）。
 */
class ToolWindowController(
    private val project: Project,
    private val toolWindow: ToolWindow,
) : Disposable, TerminalCanvas.Listener {
    private val log = logger<ToolWindowController>()
    private val workspace = TerminalWorkspacePanel(this)
    private val fileSync = TerminalFileSync(project, this)

    private data class SessionInfo(val kind: SessionKind, val title: String)

    private enum class Placement { TOOL_WINDOW, EDITOR }

    private val sessionInfo = LinkedHashMap<TerminalSession, SessionInfo>()
    private val placements = HashMap<TerminalSession, Placement>()
    private val editorFiles = HashMap<TerminalSession, TerminalSessionVirtualFile>()
    private val dockingSessions = HashSet<TerminalSession>()

    private var active: TerminalSession? = null
    private var lastAgentSession: TerminalSession? = null
    private var titleAction: NewSessionTitleAction? = null
    private var disposed = false

    @Volatile
    private var hostHwnd: Long = 0L

    /** 上次通过「新建会话」菜单选择的智能体；从未选择过时为 null（按钮不显示图标）。跨 IDE 重启记住选择。 */
    var defaultAgent: SessionKind? = loadDefaultAgent()
        private set

    private fun loadDefaultAgent(): SessionKind? {
        val stored = try {
            com.intellij.ide.util.PropertiesComponent.getInstance().getValue(KEY_DEFAULT_AGENT)
        } catch (_: Throwable) {
            null
        } ?: return null
        return SessionKind.entries.firstOrNull { it.name == stored }
    }

    /** 工具窗口内容首次创建时调用：建立唯一 Content、安装标题栏「新建会话」并打开初始 PowerShell 会话。 */
    fun attach() {
        if (disposed) return
        val content = ContentFactory.getInstance().createContent(workspace, "", false)
        content.isCloseable = false
        content.setDisposer(this)
        content.setPreferredFocusableComponent(workspace)
        toolWindow.contentManager.addContent(content)

        val action = NewSessionTitleAction(this)
        titleAction = action
        toolWindow.setTitleActions(listOf(action))
        keepHeaderToolbarVisible()

        openNewSession(SessionKind.POWERSHELL)
    }

    /**
     * 新版 IDEA 的 Islands UI 默认只在工具窗口激活/悬停时淡入显示标题栏工具栏（含「新建会话」、⋮、—）。
     * 设置公开标记 DONT_HIDE_TOOLBAR_IN_HEADER，让头部在 addNotify 计算显隐时保持不变可见，
     * 从而使标题栏按钮常驻显示（不使用内部 API）。
     */
    private fun keepHeaderToolbarVisible() {
        fun apply() {
            if (disposed || toolWindow.isDisposed) return
            val decorator = toolWindow.component
            decorator.putClientProperty(
                com.intellij.openapi.wm.impl.content.ToolWindowContentUi.DONT_HIDE_TOOLBAR_IN_HEADER,
                true,
            )
            decorator.revalidate()
            decorator.repaint()
        }
        apply()
        // 头部可能在首次布局后重新计算，在下一轮 EDT 再确保属性已写入。
        ApplicationManager.getApplication().invokeLater { apply() }
    }

    fun openDefaultSession() {
        val agent = defaultAgent
        if (agent != null) openNewSession(agent) else titleAction?.showMenu()
    }

    fun selectDefaultAgent(kind: SessionKind) {
        defaultAgent = kind
        try {
            com.intellij.ide.util.PropertiesComponent.getInstance().setValue(KEY_DEFAULT_AGENT, kind.name)
        } catch (_: Throwable) {
        }
        titleAction?.refresh()
    }

    fun openNewSession(kind: SessionKind) {
        if (disposed) return
        val session = TerminalSession(kind, resolveWorkingDirectory(), ::showError)
        session.fileSync = fileSync
        // 会话标签只显示智能体/终端名称，不追加序号。
        val title = kind.displayName
        sessionInfo[session] = SessionInfo(kind, title)
        placements[session] = Placement.TOOL_WINDOW
        workspace.addTab(session, kind, title)
        activateInToolWindow(session)
        log.info("EWT opened session '$title' ($kind) in right tool window, dir=${session.workingDirectory}")
    }

    fun selectSession(session: TerminalSession) {
        if (disposed) return
        if (placements[session] != Placement.TOOL_WINDOW) return
        if (active === session) {
            session.requestFocusFromHost()
            return
        }
        activateInToolWindow(session)
    }

    fun closeSession(session: TerminalSession) {
        if (disposed || placements[session] != Placement.TOOL_WINDOW) return
        val order = toolWindowSessions()
        val index = order.indexOf(session)
        val wasActive = active === session

        sessionInfo.remove(session)
        placements.remove(session)
        workspace.removeTab(session)
        if (lastAgentSession === session) lastAgentSession = null
        session.close()

        if (wasActive) {
            active = null
            val remaining = toolWindowSessions()
            val next = remaining.getOrNull(index) ?: remaining.getOrNull(index - 1) ?: remaining.firstOrNull()
            if (next != null) activateInToolWindow(next) else workspace.setActiveSession(null)
        }
        log.info("EWT closed right tool window session tab")
    }

    private fun activateInToolWindow(session: TerminalSession) {
        if (disposed) return
        val previous = active
        active = session
        if (session.kind != SessionKind.POWERSHELL) lastAgentSession = session
        if (previous != null && previous !== session && placements[previous] == Placement.TOOL_WINDOW) {
            previous.deactivate()
        }
        workspace.setActiveSession(session)
        val host = hostHwnd
        if (host != 0L) session.setHost(host)
        session.activate()
    }

    /**
     * 右键「交给智能体」的目标会话：优先最近激活的智能体会话，其次是右侧栏当前激活的智能体会话，
     * 最后退化为任意存活的智能体会话；PowerShell 会话永远不作为目标。
     */
    fun resolveAgentTarget(): TerminalSession? {
        if (disposed) return null
        fun eligible(session: TerminalSession?): Boolean =
            session != null && session.kind != SessionKind.POWERSHELL && !session.isClosed && sessionInfo.containsKey(session)

        if (eligible(lastAgentSession)) return lastAgentSession
        if (eligible(active)) return active
        return sessionInfo.keys.lastOrNull { eligible(it) }
    }

    fun containsSession(session: TerminalSession): Boolean = !disposed && sessionInfo.containsKey(session)

    /** 弹窗发送：按 chip 保留情况装配提示词，投递到最近的智能体会话（只填入不自动回车）。 */
    fun submitAgentDraft(submission: AgentComposerSubmission) {
        if (disposed || project.isDisposed) return
        val snapshot = submission.snapshot
        val mask = AgentContextChips.maskFor(snapshot, submission.includedKeys)
        val prompt = AgentPromptBuilder.build(submission.task, snapshot, submission.note, mask)
        val target = resolveAgentTarget()
        if (target == null) {
            AgentPromptDispatcher.submitCopyFallback(
                project,
                prompt,
                "当前项目没有已打开的 Codex / Claude / OpenCode 智能体会话",
            )
            log.info(
                "EWT agent prompt fallback (no session): task=${submission.task}, " +
                    "file=${snapshot.currentFile.displayName}, selections=${snapshot.selections.size}, " +
                    "chips=${submission.includedKeys.size}, noteChars=${submission.note.length}, chars=${prompt.length}"
            )
            return
        }
        val revealed = revealSession(target)
        val press = TerminalFocusWatcher.pressSerial
        val ready = Runnable {
            ApplicationManager.getApplication().invokeLater {
                if (!disposed && !project.isDisposed) {
                    AgentPromptDispatcher.submit(project, target, prompt, submission.task, revealed, press)
                }
            }
        }
        if (revealed && placements[target] == Placement.TOOL_WINDOW) {
            toolWindow.activate(ready, true, false)
        } else {
            ready.run()
        }
        log.info(
            "EWT agent prompt queued: task=${submission.task}, target=${target.kind}, revealed=$revealed, " +
                "file=${snapshot.currentFile.displayName}, selections=${snapshot.selections.size}, " +
                "chips=${submission.includedKeys.size}, noteChars=${submission.note.length}, chars=${prompt.length}"
        )
    }

    /**
     * 发送前把目标会话带到前台可输入状态（EDT）：工具窗口标签则切到该标签，编辑器标签页则选中该标签页。
     * 不改变会话所在位置，也不重启终端进程。返回是否已成功展示。
     */
    fun revealSession(session: TerminalSession): Boolean {
        if (disposed || session.isClosed || !sessionInfo.containsKey(session)) return false
        return when (placements[session]) {
            Placement.TOOL_WINDOW -> {
                if (toolWindow.isDisposed) return false
                if (!toolWindow.isVisible) toolWindow.show()
                activateInToolWindow(session)
                true
            }
            Placement.EDITOR -> {
                val file = editorFiles[session] ?: return false
                try {
                    FileEditorManager.getInstance(project).openFile(file, true)
                    session.activate()
                    true
                } catch (t: Throwable) {
                    log.warn("EWT failed to reveal agent session in editor tab", t)
                    false
                }
            }
            null -> false
        }
    }

    private fun toolWindowSessions(): List<TerminalSession> =
        sessionInfo.keys.filter { placements[it] == Placement.TOOL_WINDOW }

    // ---------------------------------------------------------------------
    // 工具窗口共享 Canvas 回调
    // ---------------------------------------------------------------------

    override fun onTerminalCanvasAvailable(hwnd: Long) {
        if (disposed) return
        hostHwnd = hwnd
        for (session in toolWindowSessions()) {
            session.setHost(hwnd)
        }
    }

    override fun onTerminalCanvasDetaching(hwnd: Long) {
        if (hostHwnd == hwnd) hostHwnd = 0L
        // 该 Canvas 的 peer 马上销毁：把仍挂在其下的 WT 子窗口（无论当前位于右侧栏还是刚移入编辑器）
        // 同步迁到隐藏中转窗口，待新/同名 Canvas 可用时再挂回。
        for (session in sessionInfo.keys) {
            session.parkIfHostedBy(hwnd)
        }
    }

    override fun onTerminalCanvasResized() {
        active?.requestResize()
    }

    override fun onTerminalCanvasFocusGained() {
        active?.requestFocusFromHost()
    }

    fun focusActiveSession() {
        active?.requestFocusFromHost()
    }

    // ---------------------------------------------------------------------
    // 编辑器标签页模式
    // ---------------------------------------------------------------------

    /**
     * 将会话从右侧工具窗口移动到编辑器标签页（双击右侧会话标签或右键选择）。
     * 会话进程/Windows Terminal 窗口保持不变，只切换到编辑器 Canvas 宿主。
     */
    fun openSessionInEditor(session: TerminalSession) {
        if (disposed || placements[session] != Placement.TOOL_WINDOW) return
        val info = sessionInfo[session] ?: return
        val order = toolWindowSessions()
        val index = order.indexOf(session)
        val wasActive = active === session
        if (session.kind != SessionKind.POWERSHELL) lastAgentSession = session

        placements[session] = Placement.EDITOR
        workspace.removeTab(session)

        if (wasActive) {
            active = null
            session.deactivate()
            val remaining = toolWindowSessions()
            val next = remaining.getOrNull(index) ?: remaining.getOrNull(index - 1) ?: remaining.firstOrNull()
            if (next != null) activateInToolWindow(next) else workspace.setActiveSession(null)
        }

        val file = TerminalSessionVirtualFile(this, session, info.title)
        editorFiles[session] = file
        log.info("EWT opening session '${info.title}' in editor tab")
        FileEditorManager.getInstance(project).openFile(file, true)
    }

    fun onEditorCanvasAvailable(session: TerminalSession, hwnd: Long) {
        if (disposed || placements[session] != Placement.EDITOR) return
        if (session.kind != SessionKind.POWERSHELL) lastAgentSession = session
        session.setHost(hwnd)
        // 拆分或重建 Canvas 时显示窗口即可，实际选中/获得焦点另有回调。
        session.activate(requestFocus = false)
    }

    fun onEditorCanvasResized(session: TerminalSession) {
        if (placements[session] == Placement.EDITOR) session.requestResize()
    }

    fun onEditorCanvasFocused(session: TerminalSession) {
        if (placements[session] == Placement.EDITOR) session.requestFocusFromHost()
    }

    fun onEditorCanvasDetaching(session: TerminalSession, hwnd: Long) {
        // 编辑器标签被拆分/移动/关闭导致 Canvas peer 销毁：先同步迁走 WT 子窗口，避免随父窗口一起被销毁。
        session.parkIfHostedBy(hwnd)
    }

    fun onEditorSelected(session: TerminalSession) {
        if (disposed || placements[session] != Placement.EDITOR) return
        if (session.kind != SessionKind.POWERSHELL) lastAgentSession = session
        session.requestFocusFromHost()
    }

    /**
     * 从编辑器标签页右键菜单调用：关闭编辑器标签但保留会话，把它停靠回右侧工具窗口并激活。
     */
    fun dockSessionFromEditor(session: TerminalSession) {
        if (disposed || placements[session] != Placement.EDITOR) return
        val info = sessionInfo[session] ?: return
        val file = editorFiles[session] ?: return
        dockingSessions.add(session)

        // 1. 同步把 WT 子窗口迁出即将销毁的编辑器 Canvas（或先停放到中转窗口）：
        //    必须先于 closeFile 完成，否则销毁 Canvas peer 时 Windows 会连带销毁其子窗口 Windows Terminal。
        val targetHost = hostHwnd
        if (targetHost != 0L && Win32.isWindow(targetHost)) {
            session.rehostNow(targetHost, park = false)
        } else {
            session.parkNow()
        }

        // 2. 切回右侧工具窗口并激活该会话（保留同一个 WT 窗口与会话内容）。
        placements[session] = Placement.TOOL_WINDOW
        workspace.addTab(session, info.kind, info.title)
        toolWindow.show()
        activateInToolWindow(session)

        // 3. 此时 WT 已不在编辑器 Canvas 下，可安全关闭编辑器标签。
        FileEditorManager.getInstance(project).closeFile(file)
        log.info("EWT docked session '${info.title}' from editor tab to right tool window")
    }

    /** 由 TerminalFileEditor.dispose() 调用；通过 invokeLater 区分“标签关闭”和“拆分/移动导致的编辑器重建”。 */
    fun onEditorDisposed(session: TerminalSession, file: TerminalSessionVirtualFile) {
        ApplicationManager.getApplication().invokeLater {
            if (dockingSessions.remove(session)) return@invokeLater
            if (disposed || project.isDisposed) return@invokeLater
            if (editorFiles[session] !== file) return@invokeLater
            if (FileEditorManager.getInstance(project).isFileOpen(file)) return@invokeLater

            editorFiles.remove(session)
            placements.remove(session)
            sessionInfo.remove(session)
            if (lastAgentSession === session) lastAgentSession = null
            session.close()
            log.info("EWT editor tab closed; terminal session closed")
        }
    }

    // ---------------------------------------------------------------------
    // 右侧会话标签右键菜单
    // ---------------------------------------------------------------------

    fun showSessionTabPopup(session: TerminalSession, component: Component, x: Int, y: Int) {
        if (disposed || placements[session] != Placement.TOOL_WINDOW) return
        val group = DefaultActionGroup()
        group.add(object : DumbAwareAction(
            "在编辑器标签页中打开",
            "像代码文件一样在编辑器标签页中打开该终端会话（也可双击标签）",
            TerminalIcons.newSession,
        ) {
            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            override fun actionPerformed(e: AnActionEvent) = openSessionInEditor(session)
        })
        group.addSeparator()
        group.add(object : DumbAwareAction("关闭会话") {
            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            override fun actionPerformed(e: AnActionEvent) = closeSession(session)
            override fun update(e: AnActionEvent) {
                e.presentation.text = "关闭会话"
                e.presentation.description = "关闭该终端会话"
                e.presentation.isEnabledAndVisible = true
            }
        })

        val popup = ActionManager.getInstance().createActionPopupMenu(ActionPlaces.TOOLWINDOW_POPUP, group)
        if (component is JComponent) popup.setTargetComponent(component)
        JBPopupMenu.showAt(RelativePoint(component, Point(x, y)), popup.component)
    }

    // ---------------------------------------------------------------------
    // 基础辅助 / 生命周期
    // ---------------------------------------------------------------------

    private fun resolveWorkingDirectory(): String {
        val projectDir = project.guessProjectDir()?.toNioPath()?.toString() ?: project.basePath
        if (!projectDir.isNullOrBlank()) {
            try {
                if (Files.isDirectory(Path.of(projectDir))) return projectDir
            } catch (_: Exception) {
            }
        }
        return System.getProperty("user.home")
    }

    private fun showError(message: String) {
        ApplicationManager.getApplication().invokeLater {
            if (disposed || project.isDisposed) return@invokeLater
            Messages.showErrorDialog(
                project,
                "$message\n\n详细日志请查看 idea.log 中的 EWT 条目。",
                "Embedded Windows Terminal",
            )
        }
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        fileSync.dispose()

        val editorSnapshot = editorFiles.values.toList()
        editorFiles.clear()
        dockingSessions.clear()
        if (!project.isDisposed) {
            for (file in editorSnapshot) {
                try {
                    FileEditorManager.getInstance(project).closeFile(file)
                } catch (_: Throwable) {
                }
            }
        }

        val sessions = sessionInfo.keys.toList()
        sessionInfo.clear()
        placements.clear()
        active = null
        lastAgentSession = null
        sessions.forEach { it.close() }

        if (!toolWindow.isDisposed) {
            try {
                toolWindow.setTitleActions(emptyList())
            } catch (_: Throwable) {
            }
        }
        workspace.disposeUi()
        log.info("EWT tool window controller disposed, released ${sessions.size} session(s)")
    }

    companion object {
        private const val KEY_DEFAULT_AGENT = "dev.ewt.terminal.lastAgent"
    }
}

/**
 * 项目级服务：每个打开的项目拥有独立的终端会话集合，项目关闭时统一释放，
 * 不会关闭用户自行启动的其他 Windows Terminal 窗口。
 */
@Service(Service.Level.PROJECT)
class EmbeddedTerminalProjectService(private val project: Project) : Disposable {
    private val log = logger<EmbeddedTerminalProjectService>()
    private val controllers = HashMap<ToolWindow, ToolWindowController>()
    private var activeComposer: AgentComposerDialog? = null

    fun attachToolWindow(toolWindow: ToolWindow) {
        if (controllers.containsKey(toolWindow)) return
        val controller = ToolWindowController(project, toolWindow)
        controllers[toolWindow] = controller
        controller.attach()
    }

    /**
     * 从编辑器右键菜单弹出「交给智能体」窗口（非模态，可点击 chip 跳转代码后继续编辑补充说明）。
     * 同一项目只保留一个输入弹窗：再次点击菜单会先关闭旧弹窗再打开新草稿。
     */
    fun openAgentComposer(task: AgentTask, snapshot: AgentContextSnapshot, document: Document) {
        val previous = activeComposer
        if (previous != null && previous.isShowing) {
            try {
                previous.close(DialogWrapper.CANCEL_EXIT_CODE)
            } catch (_: Throwable) {
            }
        }
        val dialog = AgentComposerDialog(project, task, snapshot, document) { closed ->
            if (activeComposer === closed) activeComposer = null
        }
        activeComposer = dialog
        dialog.show()
        log.info(
            "EWT agent composer dialog opened: task=$task, file=${snapshot.currentFile.displayName}, " +
                "selections=${snapshot.selections.size}, hasSymbol=${snapshot.symbol != null}, " +
                "warnings=${snapshot.scopeWarnings.size}"
        )
    }

    /** 弹窗点击发送：交给有智能体会话的工具窗口控制器；没有工具窗口时直接把提示词复制到剪贴板。 */
    fun submitAgentDraft(submission: AgentComposerSubmission) {
        val controller = controllers.values.firstOrNull { it.resolveAgentTarget() != null }
            ?: controllers.values.firstOrNull()
        if (controller != null) {
            controller.submitAgentDraft(submission)
            return
        }
        val snapshot = submission.snapshot
        val mask = AgentContextChips.maskFor(snapshot, submission.includedKeys)
        val prompt = AgentPromptBuilder.build(submission.task, snapshot, submission.note, mask)
        AgentPromptDispatcher.submitCopyFallback(
            project,
            prompt,
            "当前项目没有已打开的 Codex / Claude / OpenCode 智能体会话",
        )
        log.info(
            "EWT agent prompt fallback (no tool window): task=${submission.task}, " +
                "file=${snapshot.currentFile.displayName}, selections=${snapshot.selections.size}, " +
                "chips=${submission.includedKeys.size}, noteChars=${submission.note.length}, chars=${prompt.length}"
        )
    }

    /** 项目内当前可用的智能体会话（最近激活优先）；没有时返回 null。 */
    fun resolveAgentTarget(): TerminalSession? =
        controllers.values.firstNotNullOfOrNull { it.resolveAgentTarget() }

    /** 发送前把目标会话带到前台（工具窗口标签或编辑器标签页）。 */
    fun revealAgentSession(session: TerminalSession): Boolean =
        controllers.values.firstOrNull { it.containsSession(session) }?.revealSession(session) ?: false

    override fun dispose() {
        val dialog = activeComposer
        activeComposer = null
        if (dialog != null && dialog.isShowing) {
            try {
                dialog.close(DialogWrapper.CANCEL_EXIT_CODE)
            } catch (_: Throwable) {
            }
        }
        val snapshot = controllers.values.toList()
        controllers.clear()
        log.info("EWT project closing: releasing ${snapshot.size} tool window controller(s)")
        snapshot.forEach { it.dispose() }
    }

    companion object {
        fun getInstance(project: Project): EmbeddedTerminalProjectService = project.service()
    }
}
