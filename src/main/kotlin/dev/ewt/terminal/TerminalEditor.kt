package dev.ewt.terminal

import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.util.ui.JBUI
import dev.ewt.terminal.win32.Win32
import java.awt.BorderLayout
import java.beans.PropertyChangeListener
import java.beans.PropertyChangeSupport
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * 编辑器标签页模式下的会话文件类型（只用于标签页图标/名称，不参与磁盘文件匹配）。
 */
class TerminalSessionFileType(private val kind: SessionKind) : FileType {
    override fun getName(): String = "EWT Terminal Session"
    override fun getDescription(): String = "Embedded Windows Terminal session"
    override fun getDefaultExtension(): String = ""
    override fun getIcon(): Icon = TerminalIcons.forKind(kind)
    override fun isBinary(): Boolean = true
}

/**
 * 一个终端会话在编辑器标签页中的内存 VirtualFile（不写入磁盘，只读）。
 * 编辑器标签页标题即传入的 name。
 */
class TerminalSessionVirtualFile(
    val controller: ToolWindowController,
    val session: TerminalSession,
    name: String,
) : LightVirtualFile(name, TerminalSessionFileType(session.kind), "") {
    init {
        setWritable(false)
    }
}

class TerminalFileEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile): Boolean = file is TerminalSessionVirtualFile
    override fun acceptRequiresReadAction(): Boolean = false

    override fun createEditor(project: Project, file: VirtualFile): FileEditor {
        val vf = file as TerminalSessionVirtualFile
        return TerminalFileEditor(project, vf.controller, vf.session, vf)
    }

    override fun getEditorTypeId(): String = "ewt-terminal-editor"
    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/**
 * 编辑器标签页中的终端视图：与右侧栏共享同一个 TerminalSession 和同一个 Windows Terminal 子窗口，
 * 切换位置时只做 SetParent 到新的 Canvas，并保留终端进程与会话内容。
 */
class TerminalEditorHostPanel(
    controller: ToolWindowController,
    private val session: TerminalSession,
) : JPanel(BorderLayout()) {
    init {
        // 外层透明，由编辑器背景形成与右侧栏一致的四周留白；终端卡片本身为圆角黑底。
        isOpaque = false
        border = JBUI.Borders.empty(Win32.CARD_MARGIN_DP)
        isFocusable = true
        add(
            TerminalCanvas(object : TerminalCanvas.Listener {
                override fun onTerminalCanvasAvailable(hwnd: Long) = controller.onEditorCanvasAvailable(session, hwnd)
                override fun onTerminalCanvasResized() = controller.onEditorCanvasResized(session)
                override fun onTerminalCanvasFocusGained() = controller.onEditorCanvasFocused(session)
                override fun onTerminalCanvasDetaching(hwnd: Long) = controller.onEditorCanvasDetaching(session, hwnd)
            }),
            BorderLayout.CENTER,
        )
    }
}

class TerminalFileEditor(
    @Suppress("unused") private val project: Project,
    private val controller: ToolWindowController,
    private val session: TerminalSession,
    private val file: TerminalSessionVirtualFile,
) : UserDataHolderBase(), FileEditor {
    private val disposed = AtomicBoolean(false)
    private val listeners = PropertyChangeSupport(this)
    private val panel = TerminalEditorHostPanel(controller, session)

    override fun getComponent(): JComponent = panel
    override fun getPreferredFocusedComponent(): JComponent = panel
    override fun getName(): String = file.name
    override fun getFile(): VirtualFile = file

    override fun setState(state: FileEditorState) {
        // 终端会话没有编辑器文档状态
    }

    override fun isModified(): Boolean = false
    override fun isValid(): Boolean = !disposed.get() && !session.isClosed

    override fun addPropertyChangeListener(listener: PropertyChangeListener) {
        listeners.addPropertyChangeListener(listener)
    }

    override fun removePropertyChangeListener(listener: PropertyChangeListener) {
        listeners.removePropertyChangeListener(listener)
    }

    override fun selectNotify() {
        controller.onEditorSelected(session)
    }

    override fun dispose() {
        if (disposed.compareAndSet(false, true)) {
            controller.onEditorDisposed(session, file)
        }
    }
}

/**
 * 编辑器标签页右键菜单（EditorTabPopupMenu）中的动作：仅在右键的是终端会话标签页时显示，
 * 把会话从编辑器标签页拆分/停靠回右侧工具窗口，恢复为最初的嵌入终端（终端进程与会话内容不变）。
 */
class DockTerminalToSidebarAction : DumbAwareAction(
    "拆分到右侧栏（嵌入终端）",
    "将该终端会话停靠回右侧 Embedded Windows Terminal 工具窗口，恢复为嵌入终端",
    TerminalIcons.newSession,
) {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    private fun terminalFile(e: AnActionEvent): TerminalSessionVirtualFile? {
        val editor = e.getData(com.intellij.openapi.actionSystem.PlatformCoreDataKeys.FILE_EDITOR)
        val fromEditor = editor?.file as? TerminalSessionVirtualFile
        if (fromEditor != null) return fromEditor
        val direct = e.getData(com.intellij.openapi.actionSystem.CommonDataKeys.VIRTUAL_FILE) as? TerminalSessionVirtualFile
        if (direct != null) return direct
        // 编辑器标签页右键菜单的数据上下文不一定直接携带 VIRTUAL_FILE / FILE_EDITOR；
        // 回退到当前选中的编辑器（右键活动标签页时即目标会话）。
        val project = e.project ?: return null
        return com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).selectedEditor?.file
            as? TerminalSessionVirtualFile
    }

    override fun actionPerformed(e: AnActionEvent) {
        val file = terminalFile(e) ?: return
        file.controller.dockSessionFromEditor(file.session)
    }

    override fun update(e: AnActionEvent) {
        val file = terminalFile(e)
        e.presentation.text = "拆分到右侧栏（嵌入终端）"
        e.presentation.description = "将该终端会话停靠回右侧 Embedded Windows Terminal 工具窗口，恢复为嵌入终端"
        e.presentation.icon = file?.let { TerminalIcons.forKind(it.session.kind) }
        e.presentation.isEnabledAndVisible = file != null && file.isValid
    }
}
