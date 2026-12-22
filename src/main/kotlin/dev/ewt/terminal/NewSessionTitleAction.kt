package dev.ewt.terminal

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.ex.CustomComponentAction
import com.intellij.openapi.ui.JBPopupMenu
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities
import javax.swing.UIManager

/**
 * 工具窗口标题栏的「新建会话」分段按钮。
 *
 * - 主按钮：使用上次选择的智能体新建终端会话；从未选择过时点击主按钮打开下拉菜单。
 * - 主按钮图标：显示上次选择的智能体官方图标；从未选择过时不显示图标。
 * - 右侧箭头 / 无选择时点击主按钮：弹出 Codex / Claude / OpenCode 终端版 CLI 菜单（分隔线下保留 PowerShell）。
 * - 菜单中当前选择的智能体在右侧显示 ✓；点击任意项会把它记为默认并立即新建对应终端会话。
 */
class NewSessionTitleAction(private val controller: ToolWindowController) : AnAction(), CustomComponentAction {
    private var button: NewSessionSplitButton? = null

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun actionPerformed(e: AnActionEvent) {
        controller.openDefaultSession()
    }

    override fun update(e: AnActionEvent) {
        val agent = controller.defaultAgent
        e.presentation.text = TITLE
        e.presentation.description = if (agent != null) {
            "使用 ${agent.displayName} 新建终端会话"
        } else {
            "选择智能体并新建终端会话"
        }
        // 主按钮图标跟随上次选择的智能体；从未选择时不显示图标。
        e.presentation.icon = agent?.let { TerminalIcons.forKind(it) }
        e.presentation.isEnabledAndVisible = true
    }

    override fun createCustomComponent(presentation: Presentation, place: String): JComponent {
        val component = NewSessionSplitButton(controller)
        button = component
        return component
    }

    override fun updateCustomComponent(component: JComponent, presentation: Presentation) {
        (component as? NewSessionSplitButton)?.isEnabled = presentation.isEnabled
    }

    fun refresh() {
        button?.refreshState()
    }

    fun showMenu() {
        button?.showMenu()
    }

    companion object {
        const val TITLE = "新建会话"
    }
}

/**
 * 自绘分段按钮：上次选择智能体的官方图标（可选）+ “新建会话” + 竖分隔线 + 下拉箭头。
 */
private class NewSessionSplitButton(
    private val controller: ToolWindowController,
) : JComponent() {
    private val popup = NewSessionPopupMenu(controller)
    private var hovered = false
    private var pressedMain = false
    private var pressedPopup = false

    init {
        isOpaque = false
        alignmentY = Component.CENTER_ALIGNMENT
        font = UIManager.getFont("Label.font") ?: Font("Dialog", Font.PLAIN, 13)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        accessibleContext?.accessibleName = NewSessionTitleAction.TITLE
        refreshState()

        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                hovered = true
                refreshState()
                repaint()
            }

            override fun mouseExited(e: MouseEvent) {
                hovered = false
                pressedMain = false
                pressedPopup = false
                repaint()
            }

            override fun mousePressed(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e) || !isEnabled) return
                if (inPopupZone(e.x)) pressedPopup = true else pressedMain = true
                repaint()
            }

            override fun mouseReleased(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e) || !isEnabled) return
                val main = pressedMain
                val popupClick = pressedPopup
                pressedMain = false
                pressedPopup = false
                repaint()
                if (!contains(e.point)) return
                if (popupClick && inPopupZone(e.x)) {
                    showMenu()
                } else if (main && !inPopupZone(e.x)) {
                    if (controller.defaultAgent == null) showMenu() else controller.openDefaultSession()
                }
            }
        })
    }

    override fun addNotify() {
        super.addNotify()
        // 标题栏工具栏异步重建按钮后，强制向上重验证，确保首次显示时即包含自定义按钮宽度。
        SwingUtilities.invokeLater { revalidateAncestors() }
        javax.swing.Timer(350) {
            if (isShowing) revalidateAncestors()
        }.apply {
            isRepeats = false
            start()
        }
        for (delay in intArrayOf(300, 1500, 4000)) {
            javax.swing.Timer(delay) { revalidateAncestors() }.apply {
                isRepeats = false
                start()
            }
        }
    }

    private fun revalidateAncestors() {
        var c: Component? = this
        var depth = 0
        while (c != null && depth < 6) {
            c.revalidate()
            c = c.parent
            depth++
        }
    }

    fun refreshState() {
        val agent = controller.defaultAgent
        toolTipText = if (agent != null) {
            "使用 ${agent.displayName} 新建终端会话"
        } else {
            "选择智能体并新建终端会话"
        }
        revalidate()
        parent?.revalidate()
        repaint()
    }

    fun showMenu() {
        popup.showBelow(this)
    }

    private fun selectedIcon(): javax.swing.Icon? =
        controller.defaultAgent?.let { TerminalIcons.forKind(it) }

    private fun popupZoneStart(): Int = separatorX() - JBUI.scale(3)

    private fun inPopupZone(x: Int): Boolean = x >= popupZoneStart()

    private fun separatorX(): Int =
        width - JBUI.scale(RIGHT_PAD + CHEVRON_ZONE + SEP_TO_CHEVRON)

    override fun getPreferredSize(): Dimension {
        val fm = getFontMetrics(font)
        val iconPart = if (selectedIcon() != null) ICON_SIZE + ICON_GAP else 0
        val width = JBUI.scale(LEFT_PAD + iconPart + TEXT_TO_SEP + 1 + SEP_TO_CHEVRON + CHEVRON_ZONE + RIGHT_PAD) +
            fm.stringWidth(NewSessionTitleAction.TITLE)
        return Dimension(width, JBUI.scale(BUTTON_HEIGHT))
    }

    override fun getMinimumSize(): Dimension = preferredSize
    override fun getMaximumSize(): Dimension = preferredSize

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)

            val radius = JBUI.scale(6)
            val pressed = pressedMain || pressedPopup || popup.isVisible
            g2.color = when {
                !isEnabled -> DISABLED_BG
                pressed -> PRESSED_BG
                hovered -> HOVER_BG
                else -> NORMAL_BG
            }
            g2.fillRoundRect(0, 0, width, height, radius, radius)

            g2.color = BORDER
            g2.stroke = BasicStroke(1f)
            // 描边中心放在 0.5 处，避免左/上边框被组件边界裁掉一半而显得缺失。
            g2.draw(
                java.awt.geom.RoundRectangle2D.Float(
                    0.5f,
                    0.5f,
                    width - 1f,
                    height - 1f,
                    radius.toFloat(),
                    radius.toFloat(),
                ),
            )

            val sepX = separatorX()
            g2.color = SEPARATOR
            g2.drawLine(sepX, JBUI.scale(5), sepX, height - JBUI.scale(5))

            val iconX = JBUI.scale(LEFT_PAD)
            val icon = selectedIcon()
            val textX = if (icon != null) {
                val iconY = (height - icon.iconHeight) / 2
                icon.paintIcon(this, g2, iconX, iconY)
                iconX + JBUI.scale(ICON_SIZE + ICON_GAP)
            } else {
                iconX
            }

            val fm = g2.getFontMetrics(font)
            val baseline = (height - fm.height) / 2 + fm.ascent
            g2.font = font
            g2.color = if (isEnabled) JBColor.foreground() else DISABLED_FG
            g2.drawString(NewSessionTitleAction.TITLE, textX, baseline)

            val chevronLeft = sepX + JBUI.scale(SEP_TO_CHEVRON)
            val chevronCenterX = chevronLeft + JBUI.scale(CHEVRON_ZONE) / 2
            val chevronCenterY = height / 2
            val halfWidth = JBUI.scale(3)
            val halfHeight = JBUI.scale(2)
            g2.color = if (isEnabled) JBColor.foreground() else DISABLED_FG
            g2.stroke = BasicStroke(1.35f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g2.drawLine(chevronCenterX - halfWidth, chevronCenterY - halfHeight, chevronCenterX, chevronCenterY + halfHeight)
            g2.drawLine(chevronCenterX, chevronCenterY + halfHeight, chevronCenterX + halfWidth, chevronCenterY - halfHeight)
        } finally {
            g2.dispose()
        }
    }

    companion object {
        private const val BUTTON_HEIGHT = 28
        private const val LEFT_PAD = 9
        private const val ICON_SIZE = 16
        private const val ICON_GAP = 6
        private const val TEXT_TO_SEP = 8
        private const val SEP_TO_CHEVRON = 6
        private const val CHEVRON_ZONE = 24
        private const val RIGHT_PAD = 2

        private val NORMAL_BG = JBColor(Color(242, 243, 245), Color(43, 45, 49))
        private val HOVER_BG = JBColor(Color(232, 235, 240), Color(54, 57, 63))
        private val PRESSED_BG = JBColor(Color(222, 226, 233), Color(64, 68, 76))
        private val DISABLED_BG = JBColor(Color(240, 241, 243), Color(40, 42, 46))
        private val BORDER = JBColor(Color(197, 201, 209), Color(78, 82, 90))
        private val SEPARATOR = JBColor(Color(190, 194, 202), Color(80, 84, 92))
        private val DISABLED_FG = JBColor(Color(160, 163, 170), Color(100, 104, 112))
    }
}

/**
 * 自绘下拉菜单：官方智能体图标 + 名称，当前选择项在最右侧显示 ✓，悬停行整体高亮，
 * 避免 IDEA ToggleAction 菜单项在图标区域出现额外的选中底色块。
 */
private class NewSessionPopupMenu(
    private val controller: ToolWindowController,
) : JPopupMenu() {
    init {
        isOpaque = false
        border = null
        isBorderPainted = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        add(Box.createVerticalStrut(JBUI.scale(5)))
        addChoice(SessionKind.CODEX)
        addChoice(SessionKind.CLAUDE)
        addChoice(SessionKind.OPENCODE)
        add(SeparatorItem())
        addChoice(SessionKind.POWERSHELL)
        add(Box.createVerticalStrut(JBUI.scale(5)))
    }

    private fun addChoice(kind: SessionKind) {
        val item = AgentMenuItem(
            icon = TerminalIcons.forKind(kind),
            title = kind.displayName,
            isSelected = { controller.defaultAgent == kind },
            onChoose = {
                isVisible = false
                controller.selectDefaultAgent(kind)
                controller.openNewSession(kind)
            },
        )
        add(item)
    }

    fun showBelow(anchor: JComponent) {
        if (isVisible) return
        JBPopupMenu.showBelow(anchor, this)
    }

    override fun getPreferredSize(): Dimension {
        var height = 0
        for (component in components) height += component.preferredSize.height
        return Dimension(JBUI.scale(POPUP_WIDTH), height)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val radius = JBUI.scale(8)
            g2.color = POPUP_BG
            g2.fillRoundRect(0, 0, width, height, radius, radius)
            g2.color = POPUP_BORDER
            g2.stroke = BasicStroke(1f)
            g2.draw(
                java.awt.geom.RoundRectangle2D.Float(
                    0.5f,
                    0.5f,
                    width - 1f,
                    height - 1f,
                    radius.toFloat(),
                    radius.toFloat(),
                ),
            )
        } finally {
            g2.dispose()
        }
    }

    companion object {
        const val POPUP_WIDTH = 194
        private val POPUP_BG = JBColor(Color(247, 248, 250), Color(43, 45, 49))
        private val POPUP_BORDER = JBColor(Color(205, 208, 214), Color(67, 70, 76))
    }
}

private class AgentMenuItem(
    private val icon: javax.swing.Icon,
    private val title: String,
    private val isSelected: () -> Boolean,
    private val onChoose: () -> Unit,
) : JComponent() {
    private var hovered = false

    init {
        isOpaque = false
        alignmentX = Component.CENTER_ALIGNMENT
        font = UIManager.getFont("Label.font") ?: Font("Dialog", Font.PLAIN, 13)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                hovered = true
                repaint()
            }

            override fun mouseExited(e: MouseEvent) {
                hovered = false
                repaint()
            }

            override fun mouseReleased(e: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(e) && contains(e.point)) onChoose()
            }
        })
    }

    override fun getPreferredSize(): Dimension =
        Dimension(JBUI.scale(NewSessionPopupMenu.POPUP_WIDTH), JBUI.scale(ITEM_HEIGHT))

    override fun getMaximumSize(): Dimension = preferredSize
    override fun getMinimumSize(): Dimension = preferredSize

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            val inset = JBUI.scale(4)
            if (hovered) {
                g2.color = HOVER_BG
                g2.fillRoundRect(inset, 0, width - inset * 2, height, JBUI.scale(5), JBUI.scale(5))
            }
            val iconX = JBUI.scale(12)
            val iconY = (height - icon.iconHeight) / 2
            icon.paintIcon(this, g2, iconX, iconY)

            val fm = g2.getFontMetrics(font)
            val textX = iconX + JBUI.scale(16 + 10)
            val baseline = (height - fm.height) / 2 + fm.ascent
            g2.font = font
            g2.color = JBColor.foreground()
            g2.drawString(title, textX, baseline)

            if (isSelected()) {
                val checkCenterX = width - JBUI.scale(20)
                val checkCenterY = height / 2
                g2.color = JBColor.foreground()
                g2.stroke = BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                g2.drawLine(checkCenterX - JBUI.scale(4), checkCenterY, checkCenterX - JBUI.scale(1), checkCenterY + JBUI.scale(3))
                g2.drawLine(checkCenterX - JBUI.scale(1), checkCenterY + JBUI.scale(3), checkCenterX + JBUI.scale(4), checkCenterY - JBUI.scale(3))
            }
        } finally {
            g2.dispose()
        }
    }

    companion object {
        private const val ITEM_HEIGHT = 30
        private val HOVER_BG = JBColor(Color(214, 228, 250), Color(52, 84, 132))
    }
}

private class SeparatorItem : JComponent() {
    init {
        isOpaque = false
        alignmentX = Component.CENTER_ALIGNMENT
    }

    override fun getPreferredSize(): Dimension =
        Dimension(JBUI.scale(NewSessionPopupMenu.POPUP_WIDTH), JBUI.scale(9))

    override fun getMaximumSize(): Dimension = preferredSize
    override fun getMinimumSize(): Dimension = preferredSize

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            val y = height / 2
            val inset = JBUI.scale(10)
            g2.color = POPUP_SEPARATOR
            g2.drawLine(inset, y, width - inset, y)
        } finally {
            g2.dispose()
        }
    }

    companion object {
        private val POPUP_SEPARATOR = JBColor(Color(218, 221, 226), Color(66, 69, 75))
    }
}
