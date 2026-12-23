package dev.ewt.terminal

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import dev.ewt.terminal.agent.AgentComposerPanel
import dev.ewt.terminal.agent.AgentContextSnapshot
import dev.ewt.terminal.agent.AgentTask
import dev.ewt.terminal.win32.Win32
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Font
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * 工具窗口唯一 Content 的根面板：
 * - NORTH：自绘会话标签栏 + 「交给智能体」上下文输入区（仅在有草稿时显示）；
 * - CENTER：CardLayout 只在“空状态”和“唯一共享 Canvas 宿主”之间切换。
 *
 * 宿主 Canvas 始终是同一个 AWT 重量级组件，会话的新建/关闭只增删它与 Windows Terminal 子窗口的关联，
 * 不会向 IDEA 主窗口增删重量级 AWT 组件，从而避免整个 IDE 窗口闪烁。
 */
class TerminalWorkspacePanel(private val controller: ToolWindowController) : JPanel(BorderLayout()) {
    private val cards = JPanel(CardLayout())
    private val tabStrip = SessionTabStrip(
        onSelect = { session -> controller.selectSession(session) },
        onClose = { session -> controller.closeSession(session) },
        onOpenInEditor = { session -> controller.openSessionInEditor(session) },
        onPopup = { session, component, x, y -> controller.showSessionTabPopup(session, component, x, y) },
    )
    private val composer = AgentComposerPanel(
        onSubmit = { submission -> controller.submitAgentDraft(submission) },
        onCancel = { controller.onAgentDraftCancelled() },
        onNavigate = { chip -> controller.navigateToAgentContext(chip) },
    )
    // 外层面板保持透明，让工具窗口背景在终端卡片四周形成统一留白（边距由 hostPanel 统一设置）。
    private val hostPanel = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.empty(Win32.CARD_MARGIN_DP)
        add(TerminalCanvas(controller), BorderLayout.CENTER)
    }
    private val emptyState = createEmptyState()

    init {
        isOpaque = false
        val top = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(tabStrip, BorderLayout.NORTH)
            add(composer, BorderLayout.SOUTH)
        }
        add(top, BorderLayout.NORTH)

        cards.isOpaque = false
        cards.add(emptyState, EMPTY_CARD)
        cards.add(hostPanel, HOST_CARD)
        add(cards, BorderLayout.CENTER)

        isFocusable = true
        addFocusListener(object : FocusAdapter() {
            override fun focusGained(e: FocusEvent) {
                controller.focusActiveSession()
            }
        })
        setActiveSession(null)
    }

    fun showAgentDraft(task: AgentTask, snapshot: AgentContextSnapshot) {
        composer.showDraft(task, snapshot)
        revalidate()
        repaint()
    }

    fun dismissAgentDraft() {
        composer.dismissDraftUi()
        revalidate()
        repaint()
    }

    private fun createEmptyState(): JPanel {
        val panel = JPanel(BorderLayout())
        panel.isOpaque = false
        val label = JLabel("暂无终端会话，点击标题栏「新建会话」开始", SwingConstants.CENTER)
        label.foreground = JBColor(Color(140, 144, 154), Color(120, 124, 134))
        label.font = label.font.deriveFont(Font.PLAIN, 13f)
        panel.add(label, BorderLayout.CENTER)
        return panel
    }

    fun addTab(session: TerminalSession, kind: SessionKind, title: String) {
        tabStrip.addTab(session, kind, title)
    }

    fun removeTab(session: TerminalSession) {
        tabStrip.removeTab(session)
    }

    fun setActiveSession(session: TerminalSession?) {
        val layout = cards.layout as CardLayout
        if (session != null) {
            layout.show(cards, HOST_CARD)
            tabStrip.setSelected(session)
        } else {
            layout.show(cards, EMPTY_CARD)
            tabStrip.setSelected(null)
        }
        cards.revalidate()
        cards.repaint()
    }

    fun disposeUi() {
        composer.disposeUi()
        tabStrip.removeAll()
    }

    companion object {
        private const val EMPTY_CARD = "__ewt_empty__"
        private const val HOST_CARD = "__ewt_host__"
    }
}
