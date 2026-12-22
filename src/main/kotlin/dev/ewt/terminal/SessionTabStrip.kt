package dev.ewt.terminal

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.awt.event.MouseWheelEvent
import java.awt.event.MouseWheelListener
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JViewport
import javax.swing.Scrollable
import javax.swing.ScrollPaneConstants
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.UIManager

/**
 * 会话标签栏：位于工具窗口内容区顶部（替换原来的 +PowerShell / +OpenCode / 关闭 按钮行）。
 * 仅负责绘制与交互，所有增删/选择操作都回调给 ToolWindowController（EDT）。
 */
class SessionTabStrip(
    private val onSelect: (TerminalSession) -> Unit,
    private val onClose: (TerminalSession) -> Unit,
    private val onOpenInEditor: (TerminalSession) -> Unit,
    private val onPopup: (TerminalSession, Component, Int, Int) -> Unit,
) : JPanel(BorderLayout()) {
    private val row = TabRow()
    private val scrollPane = JScrollPane(
        row,
        ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER,
        ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
    )
    private val tabs = LinkedHashMap<TerminalSession, SessionTab>()
    private var selected: TerminalSession? = null

    init {
        isOpaque = true
        background = UIUtil.getPanelBackground()
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(0, 0, 1, 0, JBColor.border()),
            JBUI.Borders.empty(4, 4),
        )
        scrollPane.border = null
        scrollPane.isOpaque = false
        scrollPane.viewport.isOpaque = false
        scrollPane.horizontalScrollBar.isOpaque = false
        scrollPane.verticalScrollBar.isOpaque = false
        row.border = JBUI.Borders.empty(0, 2)
        row.add(Box.createHorizontalGlue())
        add(scrollPane, BorderLayout.CENTER)
    }

    override fun getPreferredSize(): Dimension {
        val insets = insets
        return Dimension(0, JBUI.scale(TAB_HEIGHT) + insets.top + insets.bottom + 1)
    }

    override fun getMinimumSize(): Dimension = Dimension(0, preferredSize.height)

    fun addTab(session: TerminalSession, kind: SessionKind, title: String) {
        val tab = SessionTab(
            kind = kind,
            title = title,
            onSelect = { onSelect(session) },
            onOpenInEditor = { onOpenInEditor(session) },
            onClose = { onClose(session) },
            onPopup = { component, x, y -> onPopup(session, component, x, y) },
        )
        tabs[session] = tab
        // 插在末尾的 glue 之前
        row.add(tab, row.componentCount - 1)
        row.revalidate()
        row.repaint()
    }

    fun removeTab(session: TerminalSession) {
        val tab = tabs.remove(session) ?: return
        if (selected === session) selected = null
        row.remove(tab)
        row.revalidate()
        row.repaint()
    }

    fun setSelected(session: TerminalSession?) {
        selected = session
        tabs.forEach { (key, tab) -> tab.setSelectedState(key === session) }
        val active = session?.let { tabs[it] } ?: return
        SwingUtilities.invokeLater {
            if (active.parent === row) {
                active.scrollRectToVisible(Rectangle(active.x - JBUI.scale(8), 0, active.width + JBUI.scale(24), active.height))
            }
        }
    }

    private inner class TabRow : JPanel(), Scrollable {
        init {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
            val wheelListener = MouseWheelListener { e -> forwardWheel(e) }
            addMouseWheelListener(wheelListener)
        }

        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = JBUI.scale(24)
        override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = maxOf(1, visibleRect.width)
        override fun getScrollableTracksViewportWidth(): Boolean {
            val p = parent
            return p is JViewport && p.width > preferredSize.width
        }

        override fun getScrollableTracksViewportHeight(): Boolean = true

        private fun forwardWheel(e: MouseWheelEvent) {
            val bar = scrollPane.horizontalScrollBar
            val range = bar.maximum - bar.minimum - bar.visibleAmount
            if (range <= 0) return
            val delta = (e.preciseWheelRotation * JBUI.scale(42)).toInt()
            val next = (bar.value + delta).coerceIn(bar.minimum, bar.minimum + range)
            if (next != bar.value) bar.value = next
            e.consume()
        }
    }

    private class SessionTab(
        kind: SessionKind,
        private val title: String,
        private val onSelect: () -> Unit,
        private val onOpenInEditor: () -> Unit,
        private val onClose: () -> Unit,
        private val onPopup: (Component, Int, Int) -> Unit,
    ) : JComponent() {
        private val icon = TerminalIcons.forKind(kind)
        private var selected = false
        private var hovered = false
        private var closeHovered = false

        init {
            isOpaque = false
            alignmentY = Component.CENTER_ALIGNMENT
            font = UIManager.getFont("Label.font") ?: Font("Dialog", Font.PLAIN, 13)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            toolTipText = "$title（单击切换，双击在编辑器标签页中打开，右键更多，× 关闭）"
            accessibleContext?.accessibleName = title

            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    hovered = true
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    hovered = false
                    closeHovered = false
                    repaint()
                }

                override fun mousePressed(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) {
                        if (closeBounds().contains(e.point)) {
                            onClose()
                        } else if (e.clickCount >= 2) {
                            onOpenInEditor()
                        } else {
                            onSelect()
                        }
                    } else if (SwingUtilities.isMiddleMouseButton(e)) {
                        onClose()
                    } else if (SwingUtilities.isRightMouseButton(e)) {
                        onPopup(this@SessionTab, e.x, e.y)
                    }
                }
            })
            addMouseMotionListener(object : MouseMotionAdapter() {
                override fun mouseMoved(e: MouseEvent) {
                    val now = closeBounds().contains(e.point)
                    if (now != closeHovered) {
                        closeHovered = now
                        repaint()
                    }
                }
            })
        }

        fun setSelectedState(value: Boolean) {
            if (selected != value) {
                selected = value
                repaint()
            }
        }

        override fun getPreferredSize(): Dimension {
            val textWidth = getFontMetrics(font).stringWidth(title)
            val width = JBUI.scale(10 + 16 + 6 + 6 + 18 + 8 + TAB_GAP) + textWidth
            return Dimension(width, JBUI.scale(28))
        }

        override fun getMinimumSize(): Dimension = preferredSize
        override fun getMaximumSize(): Dimension = preferredSize

        /** 卡片本体矩形：左右各内缩半个 TAB_GAP，使相邻标签之间出现一致的间隔（参考 IDEA 编辑器标签）。 */
        private fun cardRect(): Rectangle {
            val gap = JBUI.scale(TAB_GAP)
            val left = gap / 2
            val right = gap - left
            return Rectangle(left, 0, maxOf(1, width - left - right), height)
        }

        private fun closeBounds(): Rectangle {
            val size = JBUI.scale(18)
            val card = cardRect()
            return Rectangle(card.x + card.width - JBUI.scale(8) - size, (height - size) / 2, size, size)
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)

                val radius = JBUI.scale(7)
                val card = cardRect()
                g2.color = when {
                    selected -> ACTIVE_TAB_BG
                    hovered -> HOVER_TAB_BG
                    else -> INACTIVE_TAB_BG
                }
                g2.fillRoundRect(card.x, card.y, card.width, card.height, radius, radius)
                if (selected) {
                    // 活动标签加细描边，与未活动标签的纯色卡片区分（与编辑器活动标签一致）。
                    g2.color = ACTIVE_TAB_BORDER
                    g2.stroke = BasicStroke(1f)
                    g2.draw(
                        java.awt.geom.RoundRectangle2D.Float(
                            card.x + 0.5f,
                            card.y + 0.5f,
                            card.width - 1f,
                            card.height - 1f,
                            radius.toFloat(),
                            radius.toFloat(),
                        ),
                    )
                }

                val textColor = if (selected) JBColor.foreground() else INACTIVE_TAB_TEXT
                val iconX = card.x + JBUI.scale(10)
                val iconY = (height - icon.iconHeight) / 2
                icon.paintIcon(this, g2, iconX, iconY)

                val fm = g2.getFontMetrics(font)
                val textX = iconX + icon.iconWidth + JBUI.scale(6)
                val baseline = (height - fm.height) / 2 + fm.ascent
                g2.font = font
                g2.color = textColor
                val oldClip = g2.clip
                g2.clipRect(textX, 0, maxOf(0, card.x + card.width - textX - JBUI.scale(26)), height)
                g2.drawString(title, textX, baseline)
                g2.clip = oldClip

                val cb = closeBounds()
                if (closeHovered) {
                    g2.color = CLOSE_HOVER_BG
                    g2.fillOval(cb.x, cb.y, cb.width, cb.height)
                }
                g2.color = if (closeHovered) JBColor.foreground() else textColor
                g2.stroke = BasicStroke(1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                val cx = cb.x + cb.width / 2
                val cy = cb.y + cb.height / 2
                val d = JBUI.scale(3)
                g2.drawLine(cx - d, cy - d, cx + d, cy + d)
                g2.drawLine(cx - d, cy + d, cx + d, cy - d)
            } finally {
                g2.dispose()
            }
        }
    }

    companion object {
        private const val TAB_HEIGHT = 28

        /** 相邻会话标签之间的水平间距（逻辑像素），参考 IDEA 编辑器标签的间隔。 */
        private const val TAB_GAP = 8

        private val ACTIVE_TAB_BG = JBColor(Color(255, 255, 255), Color(64, 67, 74))
        private val ACTIVE_TAB_BORDER = JBColor(Color(196, 200, 208), Color(92, 96, 106))
        private val INACTIVE_TAB_BG = JBColor(Color(236, 238, 242), Color(49, 51, 57))
        private val HOVER_TAB_BG = JBColor(Color(228, 231, 236), Color(56, 59, 65))
        private val INACTIVE_TAB_TEXT = JBColor(Color(92, 96, 104), Color(170, 174, 184))
        private val CLOSE_HOVER_BG = JBColor(Color(0, 0, 0, 24), Color(255, 255, 255, 30))
    }
}
