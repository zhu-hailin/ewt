package dev.ewt.terminal.agent

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.JBPopupMenu
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.InputEvent
import java.awt.event.InputMethodEvent
import java.awt.event.InputMethodListener
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.awt.event.MouseWheelEvent
import java.awt.event.MouseWheelListener
import java.awt.geom.RoundRectangle2D
import javax.swing.AbstractAction
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.Scrollable
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.UIManager
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/** 用户点击发送时交给控制器的完整草稿。 */
data class AgentComposerSubmission(
    val task: AgentTask,
    val snapshot: AgentContextSnapshot,
    val includedKeys: Set<String>,
    val note: String,
)

/**
 * 右侧栏的「交给智能体」上下文输入面板（放在 [AgentComposerDialog] 弹窗中）：
 * - 顶部：可横向滚动的上下文 chip（文件 / 符号 / 选区或光标位置 / 警告位置），
 *   点击 chip 跳转编辑器，× 移除；左上「+」可重新加入被移除的上下文；
 * - 中间：多行补充说明输入框（Enter 发送、Shift+Enter 换行、Esc 取消，支持中文输入法组合态保护）；
 * - 底部：常用任务快捷胶囊（解释 / 重构 / 审查）、更多任务「⋯」菜单与发送按钮。
 *
 * 面板只负责收集草稿；真正的提示词装配、目标会话解析与粘贴仍由 ToolWindowController / AgentPromptDispatcher 完成。
 */
class AgentComposerPanel(
    private val onSubmit: (AgentComposerSubmission) -> Unit,
    private val onCancel: () -> Unit,
    private val onNavigate: (AgentContextChip) -> Unit,
) : JPanel(BorderLayout()) {

    private class Draft(
        var task: AgentTask,
        val snapshot: AgentContextSnapshot,
        val includedKeys: MutableSet<String>,
    )

    private var draft: Draft? = null
    private var composerPopup: JPopupMenu? = null

    /** 输入框因换行增高时通知宿主窗口（弹窗可据此重新 pack 自适应高度）。 */
    var onPreferredHeightChanged: (() -> Unit)? = null

    /** 弹窗显示时优先聚焦的组件。 */
    val preferredFocusComponent: JComponent
        get() = noteArea

    private val chipsRow = ScrollableRow()
    private val chipsScroll = HorizontalScroll(chipsRow, CHIP_HEIGHT)
    private val noteArea = NoteTextArea()
    private val noteField = NoteField(noteArea) { focusInput() }
    private val pillsRow = TaskRow()
    private val addButton = GlyphButton(Glyph.PLUS, "添加更多上下文") { showAddMenu() }
    private val moreButton = GlyphButton(Glyph.MORE, "更多任务") { showTaskMenu() }
    private val sendButton = SendButton { submit() }

    init {
        isOpaque = false
        border = JBUI.Borders.empty(6, 10, 10, 10)

        val content = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(chipsScroll, BorderLayout.NORTH)

            val noteWrap = JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.empty(6, 0, 7, 0)
                add(noteField, BorderLayout.CENTER)
            }
            add(noteWrap, BorderLayout.CENTER)

            val bottom = JPanel(BorderLayout(6, 0)).apply {
                isOpaque = false
                val addWrap = JPanel(GridBagLayout()).apply {
                    isOpaque = false
                    add(addButton)
                }
                add(addWrap, BorderLayout.WEST)
                add(pillsRow, BorderLayout.CENTER)
                val actions = JPanel().apply {
                    isOpaque = false
                    layout = BoxLayout(this, BoxLayout.X_AXIS)
                    add(moreButton)
                    add(Box.createHorizontalStrut(JBUI.scale(6)))
                    add(sendButton)
                }
                add(actions, BorderLayout.EAST)
            }
            add(bottom, BorderLayout.SOUTH)
        }
        add(content, BorderLayout.CENTER)

        noteArea.bindSubmit { submit() }
        noteArea.onHeightChanged = {
            revalidateComposer()
            onPreferredHeightChanged?.invoke()
        }

        getInputMap(WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
            .put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "ewt-composer-cancel")
        actionMap.put("ewt-composer-cancel", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) = cancel()
        })

        isVisible = false
    }

    // ------------------------------------------------------------------ 对外操作

    fun showDraft(task: AgentTask, snapshot: AgentContextSnapshot) {
        closePopup()
        val all = AgentContextChips.build(snapshot)
        draft = Draft(task, snapshot, all.mapTo(LinkedHashSet()) { it.key })
        noteArea.text = ""
        noteArea.rows = 1
        rebuildChips()
        rebuildPills()
        isVisible = true
        chipsScroll.horizontalScrollBar.value = 0
        revalidateComposer()
        SwingUtilities.invokeLater { focusInput() }
        // 工具窗口 show() 后焦点可能稍晚才落到 IDEA，补一次延迟聚焦。
        Timer(140) { focusInput() }.apply {
            isRepeats = false
            start()
        }
    }

    fun disposeUi() {
        closePopup()
        if (draft != null) dismissDraft()
        draft = null
    }

    /** 由外层面板收起草稿（不触发取消回调）。 */
    fun dismissDraftUi() {
        if (draft != null) dismissDraft()
    }

    // ------------------------------------------------------------------ 草稿操作

    private fun focusInput() {
        if (draft != null && isVisible && isShowing) {
            noteArea.requestFocusInWindow()
        }
    }

    private fun revalidateComposer() {
        noteField.revalidate()
        revalidate()
        parent?.revalidate()
        repaint()
    }

    private fun submit() {
        val current = draft ?: return
        if (current.task == AgentTask.REFERENCE && noteArea.text.isBlank() &&
            visibleChips(current).none { it.key in current.includedKeys }
        ) {
            showAddMenu()
            return
        }
        val submission = AgentComposerSubmission(
            task = current.task,
            snapshot = current.snapshot,
            includedKeys = current.includedKeys.toSet(),
            note = noteArea.text,
        )
        onSubmit(submission) // 保存失败时保留草稿，成功后随弹窗销毁。
    }

    private fun cancel() {
        if (draft == null) return
        dismissDraft()
        onCancel()
    }

    private fun dismissDraft() {
        closePopup()
        draft = null
        noteArea.text = ""
        noteArea.rows = 1
        chipsRow.removeAll()
        pillsRow.removeAll()
        chipsRow.revalidate()
        chipsRow.repaint()
        pillsRow.revalidate()
        pillsRow.repaint()
        isVisible = false
        revalidateComposer()
    }

    private fun removeChip(key: String) {
        val current = draft ?: return
        if (current.includedKeys.remove(key)) rebuildChips()
    }

    private fun addChip(key: String) {
        val current = draft ?: return
        if (current.includedKeys.add(key)) rebuildChips()
    }

    private fun restoreAllChips() {
        val current = draft ?: return
        current.includedKeys.clear()
        current.includedKeys.addAll(AgentContextChips.build(current.snapshot).map { it.key })
        rebuildChips()
    }

    private fun selectTask(task: AgentTask) {
        val current = draft ?: return
        if (!isTaskAvailable(task, current.snapshot) || current.task == task) return
        current.task = task
        rebuildChips()
        rebuildPills()
    }

    private fun isTaskAvailable(task: AgentTask, snapshot: AgentContextSnapshot): Boolean =
        task != AgentTask.FIX_WARNING || snapshot.caretWarnings.isNotEmpty() || snapshot.scopeWarnings.isNotEmpty()

    // ------------------------------------------------------------------ chips / pills 刷新

    private fun visibleChips(current: Draft) = AgentContextChips.build(current.snapshot).filter {
        it.kind != AgentChipKind.WARNINGS || current.task == AgentTask.FIX_WARNING
    }

    private fun rebuildChips() {
        val current = draft ?: return
        val all = visibleChips(current)
        val included = all.filter { it.key in current.includedKeys }
        chipsRow.removeAll()
        if (included.isEmpty()) {
            val empty = JLabel("未包含上下文，点击 + 添加")
            empty.font = uiFont(12f)
            empty.foreground = ComposerColors.secondaryText
            empty.border = JBUI.Borders.emptyLeft(4)
            empty.alignmentY = Component.CENTER_ALIGNMENT
            chipsRow.add(empty)
        } else {
            for ((index, chip) in included.withIndex()) {
                if (index > 0) chipsRow.add(Box.createHorizontalStrut(JBUI.scale(CHIP_GAP)))
                val component = Chip(
                    chip = chip,
                    onRemove = { removeChip(chip.key) },
                    onNavigate = { onNavigate(chip) },
                )
                component.alignmentY = Component.CENTER_ALIGNMENT
                chipsRow.add(component)
            }
        }
        chipsRow.add(Box.createHorizontalGlue())
        chipsRow.revalidate()
        chipsRow.repaint()
    }

    private fun rebuildPills() {
        val current = draft ?: return
        pillsRow.removeAll()
        val displayed = ArrayList<AgentTask>()
        displayed.addAll(PRIMARY_TASKS)
        if (current.task !in PRIMARY_TASKS) displayed.add(current.task)
        for (task in displayed) {
            val pill = TaskPill(
                label = task.menuTitle,
                selected = task == current.task,
                enabled = isTaskAvailable(task, current.snapshot),
                onClick = { selectTask(task) },
            )
            pill.toolTipText = taskTooltip(task, current.snapshot)
            pill.alignmentY = Component.CENTER_ALIGNMENT
            pillsRow.add(pill)
        }
        pillsRow.revalidate()
        pillsRow.repaint()
    }

    /** 为当前任务预留完整宽度，其余操作按顺序放入，溢出的操作仍在「更多」中。 */
    private class TaskRow : JPanel(null) {
        init { isOpaque = false }

        override fun getPreferredSize() = Dimension(JBUI.scale(180), JBUI.scale(CONTROL_HEIGHT))

        override fun doLayout() {
            val gap = JBUI.scale(PILL_GAP)
            val buttons = components.filterIsInstance<TaskPill>()
            val selected = buttons.firstOrNull { it.selected }
            var reserve = selected?.let { it.preferredSize.width + gap } ?: 0
            var x = 0
            for (button in buttons) {
                if (button === selected) reserve = 0
                val size = button.preferredSize
                button.isVisible = x + size.width + reserve <= width
                if (!button.isVisible) continue
                button.setBounds(x, (height - size.height) / 2, size.width, size.height)
                x += size.width + gap
            }
        }
    }

    private fun taskTooltip(task: AgentTask, snapshot: AgentContextSnapshot): String =
        if (!isTaskAvailable(task, snapshot)) {
            "当前上下文没有 IDE 警告"
        } else {
            htmlTooltip(task.description)
        }

    // ------------------------------------------------------------------ 弹出菜单

    private fun showTaskMenu() {
        val current = draft ?: return
        val entries = AgentTask.entries.map { task ->
            val title = if (current.snapshot.selections.isNotEmpty() && task.selectedMenuTitle != null) {
                task.selectedMenuTitle
            } else {
                task.menuTitle
            }
            ComposerMenuEntry.Item(
                text = title,
                selected = current.task == task,
                enabled = isTaskAvailable(task, current.snapshot),
                onClick = { selectTask(task) },
            )
        }
        showMenu(moreButton, entries, MENU_WIDTH_DP)
    }

    private fun showAddMenu() {
        val current = draft ?: return
        val all = visibleChips(current)
        val excluded = all.filter { it.key !in current.includedKeys }
        val entries = ArrayList<ComposerMenuEntry>()
        if (excluded.isEmpty()) {
            entries.add(ComposerMenuEntry.Item(text = "已包含全部上下文", enabled = false))
        } else {
            for (chip in excluded) {
                entries.add(
                    ComposerMenuEntry.Item(
                        text = chip.label,
                        icon = iconForChip(chip),
                        onClick = { addChip(chip.key) },
                    ),
                )
            }
            if (excluded.size > 1) {
                entries.add(ComposerMenuEntry.Separator)
                entries.add(ComposerMenuEntry.Item(text = "还原全部上下文", onClick = { restoreAllChips() }))
            }
        }
        showMenu(addButton, entries, MENU_WIDTH_DP)
    }

    private fun showMenu(anchor: JComponent, entries: List<ComposerMenuEntry>, widthDp: Int) {
        closePopup()
        val popup = ComposerPopupMenu(entries, JBUI.scale(widthDp))
        composerPopup = popup
        JBPopupMenu.showBelow(anchor, popup)
    }

    private fun closePopup() {
        val popup = composerPopup
        composerPopup = null
        if (popup != null && popup.isVisible) popup.isVisible = false
    }

    // ------------------------------------------------------------------ 内部组件

    private class NoteField(
        private val area: NoteTextArea,
        private val onEmptyClick: () -> Unit,
    ) : JPanel(BorderLayout()) {
        init {
            isOpaque = false
            border = JBUI.Borders.empty(6, 8, 6, 8)
            val scroll = JScrollPane(
                area,
                JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                JScrollPane.HORIZONTAL_SCROLLBAR_NEVER,
            ).apply {
                border = null
                isOpaque = false
                viewport.isOpaque = false
                horizontalScrollBar.isOpaque = false
                verticalScrollBar.isOpaque = false
                verticalScrollBar.unitIncrement = JBUI.scale(16)
            }
            add(scroll, BorderLayout.CENTER)
            area.addFocusListener(object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) = repaint()
                override fun focusLost(e: FocusEvent) = repaint()
            })
            addMouseListener(object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) onEmptyClick()
                }
            })
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val r = JBUI.scale(8)
                val w = width
                val h = height
                g2.color = ComposerColors.fieldBg
                g2.fillRoundRect(0, 0, w, h, r, r)
                val focused = area.isFocusOwner
                g2.color = if (focused) ComposerColors.fieldFocusBorder else ComposerColors.fieldBorder
                g2.stroke = BasicStroke(if (focused) 1.5f else 1f)
                val inset = 0.75f
                g2.draw(
                    RoundRectangle2D.Float(
                        inset,
                        inset,
                        w - inset * 2,
                        h - inset * 2,
                        r.toFloat(),
                        r.toFloat(),
                    ),
                )
            } finally {
                g2.dispose()
            }
        }
    }

    private class NoteTextArea : JTextArea() {
        var onHeightChanged: (() -> Unit)? = null
        private var composing = false

        init {
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
            rows = 1
            border = null
            margin = Insets(0, 1, 0, 1)
            font = (UIManager.getFont("TextArea.font")
                ?: UIManager.getFont("Label.font")
                ?: Font("Dialog", Font.PLAIN, 13)).deriveFont(13f)
            foreground = JBColor.foreground()
            caretColor = JBColor.foreground()
            toolTipText = htmlTooltip("可选：补充给智能体的说明。\nEnter 发送，Shift+Enter 换行，Esc 取消")
            addInputMethodListener(object : InputMethodListener {
                override fun inputMethodTextChanged(event: InputMethodEvent) {
                    val iterator = event.text
                    val total = if (iterator == null) 0 else iterator.endIndex - iterator.beginIndex
                    composing = total > event.committedCharacterCount
                }

                override fun caretPositionChanged(event: InputMethodEvent) {
                }
            })
            document.addDocumentListener(object : DocumentListener {
                override fun insertUpdate(e: DocumentEvent) = rowsChanged()
                override fun removeUpdate(e: DocumentEvent) = rowsChanged()
                override fun changedUpdate(e: DocumentEvent) = rowsChanged()
            })
        }

        private fun rowsChanged() {
            val desired = (text.count { it == '\n' } + 1).coerceIn(1, MAX_NOTE_ROWS)
            if (rows != desired) {
                rows = desired
                onHeightChanged?.invoke()
            }
        }

        fun bindSubmit(action: () -> Unit) {
            val key = "ewt-note-submit"
            inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), key)
            inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK),
                javax.swing.text.DefaultEditorKit.insertBreakAction)
            inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.CTRL_DOWN_MASK), key)
            inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.META_DOWN_MASK), key)
            actionMap.put(key, object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) {
                    if (composing) return
                    action()
                }
            })
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            if (text.isEmpty()) {
                val g2 = g.create() as Graphics2D
                try {
                    g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                    g2.font = font
                    g2.color = ComposerColors.placeholder
                    val fm = g2.getFontMetrics(font)
                    val x = insets.left + margin.left
                    val available = width - x - insets.right - margin.right
                    if (available > 0) {
                        val y = insets.top + margin.top + fm.ascent
                        g2.clipRect(x, 0, available, height)
                        g2.drawString(clipText(PLACEHOLDER, fm, available), x, y)
                    }
                } finally {
                    g2.dispose()
                }
            }
        }

        companion object {
            private const val PLACEHOLDER = "补充说明（可选）"
        }
    }

    private class ScrollableRow : JPanel(), Scrollable {
        init {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
        }

        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

        override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
            JBUI.scale(32)

        override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
            maxOf(1, visibleRect.width)

        override fun getScrollableTracksViewportWidth(): Boolean {
            val p = parent
            return p is JViewport && p.width > preferredSize.width
        }

        override fun getScrollableTracksViewportHeight(): Boolean = true
    }

    private class HorizontalScroll(
        content: JComponent,
        private val heightDp: Int,
    ) : JScrollPane(
        content,
        JScrollPane.VERTICAL_SCROLLBAR_NEVER,
        JScrollPane.HORIZONTAL_SCROLLBAR_NEVER,
    ) {
        init {
            border = null
            isOpaque = false
            viewport.isOpaque = false
            horizontalScrollBar.isOpaque = false
            verticalScrollBar.isOpaque = false
            val wheel = MouseWheelListener { e -> forwardWheel(e) }
            addMouseWheelListener(wheel)
            content.addMouseWheelListener(wheel)
        }

        override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(180), JBUI.scale(heightDp))

        override fun getMinimumSize(): Dimension = Dimension(JBUI.scale(40), JBUI.scale(heightDp))

        private fun forwardWheel(e: MouseWheelEvent) {
            val bar = horizontalScrollBar
            val range = bar.maximum - bar.minimum - bar.visibleAmount
            if (range <= 0) return
            val delta = (e.preciseWheelRotation * JBUI.scale(36)).toInt()
            val next = (bar.value + delta).coerceIn(bar.minimum, bar.minimum + range)
            if (next != bar.value) bar.value = next
            e.consume()
        }
    }

    private class Chip(
        private val chip: AgentContextChip,
        private val onRemove: () -> Unit,
        private val onNavigate: () -> Unit,
    ) : JComponent() {
        private val icon = iconForChip(chip)
        private var hovered = false
        private var closeHovered = false
        private val textWidth: Int
        private val displayLabel: String

        init {
            isOpaque = false
            font = uiFont(12f)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            toolTipText = htmlTooltip(chip.tooltip)
            accessibleContext?.accessibleName = chip.label
            val fm = getFontMetrics(font)
            val maxWidth = JBUI.scale(CHIP_MAX_TEXT_WIDTH)
            val fullWidth = fm.stringWidth(chip.label)
            textWidth = minOf(fullWidth, maxWidth)
            displayLabel = if (fullWidth <= maxWidth) chip.label else clipText(chip.label, fm, maxWidth)

            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    hovered = true
                    updateCloseHover(e.point)
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    hovered = false
                    closeHovered = false
                    repaint()
                }

                override fun mousePressed(e: MouseEvent) {
                    if (!SwingUtilities.isLeftMouseButton(e)) return
                    if (closeBounds().contains(e.point)) onRemove() else onNavigate()
                }
            })
            addMouseMotionListener(object : MouseMotionAdapter() {
                override fun mouseMoved(e: MouseEvent) = updateCloseHover(e.point)
            })
        }

        private fun updateCloseHover(point: Point) {
            val now = closeBounds().contains(point)
            if (now != closeHovered) {
                closeHovered = now
                repaint()
            }
        }

        private fun closeBounds(): Rectangle {
            val size = JBUI.scale(CHIP_CLOSE_AREA)
            return Rectangle(
                width - JBUI.scale(CHIP_RIGHT_PAD) - size,
                (height - size) / 2,
                size,
                size,
            )
        }

        override fun getPreferredSize(): Dimension {
            val width = JBUI.scale(CHIP_LEFT_PAD + CHIP_ICON_TO_TEXT + CHIP_TEXT_TO_CLOSE + CHIP_RIGHT_PAD + CHIP_CLOSE_AREA) +
                icon.iconWidth + textWidth
            return Dimension(width, JBUI.scale(CHIP_HEIGHT))
        }

        override fun getMinimumSize(): Dimension = preferredSize

        override fun getMaximumSize(): Dimension = preferredSize

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                val r = JBUI.scale(7)
                g2.color = if (hovered) ComposerColors.chipHoverBg else ComposerColors.chipBg
                g2.fillRoundRect(0, 0, width, height, r, r)
                g2.color = if (hovered) ComposerColors.chipHoverBorder else ComposerColors.chipBorder
                g2.stroke = BasicStroke(1f)
                g2.draw(
                    RoundRectangle2D.Float(
                        0.5f,
                        0.5f,
                        width - 1f,
                        height - 1f,
                        r.toFloat(),
                        r.toFloat(),
                    ),
                )

                val iconX = JBUI.scale(CHIP_LEFT_PAD)
                icon.paintIcon(this, g2, iconX, (height - icon.iconHeight) / 2)

                val textX = iconX + icon.iconWidth + JBUI.scale(CHIP_ICON_TO_TEXT)
                val fm = g2.getFontMetrics(font)
                val baseline = (height - fm.height) / 2 + fm.ascent
                g2.font = font
                g2.color = ComposerColors.chipText
                val oldClip = g2.clip
                g2.clipRect(textX, 0, maxOf(1, textWidth + 1), height)
                g2.drawString(displayLabel, textX, baseline)
                g2.clip = oldClip

                val cb = closeBounds()
                if (closeHovered) {
                    g2.color = ComposerColors.closeHoverBg
                    g2.fillOval(cb.x, cb.y, cb.width, cb.height)
                }
                g2.color = if (closeHovered) ComposerColors.closeHoverGlyph else ComposerColors.closeGlyph
                g2.stroke = BasicStroke(1.25f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                val cx = cb.x + cb.width / 2
                val cy = cb.y + cb.height / 2
                val d = dp(2.5f).coerceAtLeast(2)
                g2.drawLine(cx - d, cy - d, cx + d, cy + d)
                g2.drawLine(cx - d, cy + d, cx + d, cy - d)
            } finally {
                g2.dispose()
            }
        }
    }

    private class TaskPill(
        private val label: String,
        val selected: Boolean,
        private var enabled: Boolean,
        private val onClick: () -> Unit,
    ) : JComponent() {
        private var hovered = false

        init {
            isOpaque = false
            isFocusable = false
            font = uiFont(12f)
            cursor = Cursor.getPredefinedCursor(if (enabled) Cursor.HAND_CURSOR else Cursor.DEFAULT_CURSOR)
            accessibleContext?.accessibleName = label

            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    hovered = true
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    hovered = false
                    repaint()
                }

                override fun mousePressed(e: MouseEvent) {
                    if (enabled && SwingUtilities.isLeftMouseButton(e)) onClick()
                }
            })
        }

        override fun getPreferredSize(): Dimension =
            Dimension(getFontMetrics(font).stringWidth(label) + JBUI.scale(20), JBUI.scale(CONTROL_HEIGHT))

        override fun getMinimumSize(): Dimension = preferredSize

        override fun getMaximumSize(): Dimension = preferredSize

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                val r = JBUI.scale(7)
                val background = when {
                    selected -> ComposerColors.pillSelectedBg
                    !enabled -> ComposerColors.pillBg
                    hovered -> ComposerColors.pillHoverBg
                    else -> ComposerColors.pillBg
                }
                g2.color = background
                g2.fillRoundRect(0, 0, width, height, r, r)
                val border = when {
                    selected -> ComposerColors.pillSelectedBorder
                    !enabled -> ComposerColors.pillDisabledBorder
                    hovered -> ComposerColors.pillHoverBorder
                    else -> ComposerColors.pillBorder
                }
                g2.color = border
                g2.stroke = BasicStroke(if (selected) 1.2f else 1f)
                g2.draw(
                    RoundRectangle2D.Float(
                        0.5f,
                        0.5f,
                        width - 1f,
                        height - 1f,
                        r.toFloat(),
                        r.toFloat(),
                    ),
                )
                val textColor = when {
                    !enabled -> ComposerColors.pillDisabledText
                    selected -> ComposerColors.pillSelectedText
                    else -> ComposerColors.pillText
                }
                val fm = g2.getFontMetrics(font)
                val baseline = (height - fm.height) / 2 + fm.ascent
                g2.font = font
                g2.color = textColor
                val textX = (width - fm.stringWidth(label)) / 2
                g2.drawString(label, maxOf(JBUI.scale(6), textX), baseline)
            } finally {
                g2.dispose()
            }
        }
    }

    private enum class Glyph { PLUS, MORE }

    private class GlyphButton(
        private val glyph: Glyph,
        tooltip: String,
        private val onClick: () -> Unit,
    ) : JComponent() {
        private var hovered = false
        private var pressed = false

        init {
            isOpaque = false
            isFocusable = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            toolTipText = htmlTooltip(tooltip)
            accessibleContext?.accessibleName = tooltip
            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    hovered = true
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    hovered = false
                    pressed = false
                    repaint()
                }

                override fun mousePressed(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) {
                        pressed = true
                        repaint()
                    }
                }

                override fun mouseReleased(e: MouseEvent) {
                    if (!SwingUtilities.isLeftMouseButton(e)) return
                    val fire = pressed && contains(e.point)
                    pressed = false
                    repaint()
                    if (fire) onClick()
                }
            })
        }

        override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(CONTROL_HEIGHT), JBUI.scale(CONTROL_HEIGHT))

        override fun getMinimumSize(): Dimension = preferredSize

        override fun getMaximumSize(): Dimension = preferredSize

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                if (hovered || pressed) {
                    g2.color = if (pressed) ComposerColors.ghostPressedBg else ComposerColors.ghostHoverBg
                    val r = JBUI.scale(6)
                    g2.fillRoundRect(0, 0, width, height, r, r)
                }
                g2.color = if (hovered || pressed) ComposerColors.glyphHover else ComposerColors.glyph
                g2.stroke = BasicStroke(1.7f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                val cx = width / 2
                val cy = height / 2
                when (glyph) {
                    Glyph.PLUS -> {
                        val arm = dp(4.5f).coerceAtLeast(4)
                        g2.drawLine(cx - arm, cy, cx + arm, cy)
                        g2.drawLine(cx, cy - arm, cx, cy + arm)
                    }
                    Glyph.MORE -> {
                        val r = dp(1.3f).coerceAtLeast(2)
                        val gap = dp(4.2f).coerceAtLeast(4)
                        for (i in -1..1) {
                            val x = cx + (i * gap).toInt()
                            g2.fillOval((x - r).toInt(), (cy - r).toInt(), (r * 2 + 0.5f).toInt(), (r * 2 + 0.5f).toInt())
                        }
                    }
                }
            } finally {
                g2.dispose()
            }
        }
    }

    private class SendButton(private val onClick: () -> Unit) : JComponent() {
        private var hovered = false
        private var pressed = false

        init {
            isOpaque = false
            isFocusable = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            toolTipText = htmlTooltip("发送给智能体会话（只填入输入框，不自动回车）\nEnter 发送，Shift+Enter 换行，Esc 取消")
            accessibleContext?.accessibleName = "发送"
            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    hovered = true
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    hovered = false
                    pressed = false
                    repaint()
                }

                override fun mousePressed(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) {
                        pressed = true
                        repaint()
                    }
                }

                override fun mouseReleased(e: MouseEvent) {
                    if (!SwingUtilities.isLeftMouseButton(e)) return
                    val fire = pressed && contains(e.point)
                    pressed = false
                    repaint()
                    if (fire) onClick()
                }
            })
        }

        override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(CONTROL_HEIGHT), JBUI.scale(CONTROL_HEIGHT))

        override fun getMinimumSize(): Dimension = preferredSize

        override fun getMaximumSize(): Dimension = preferredSize

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val r = JBUI.scale(7)
                g2.color = when {
                    pressed -> ComposerColors.accentPressed
                    hovered -> ComposerColors.accentHover
                    else -> ComposerColors.accent
                }
                g2.fillRoundRect(0, 0, width, height, r, r)

                val cx = width / 2
                val shaftTop = height / 2 - dp(4.5f).coerceAtLeast(4)
                val shaftBottom = height / 2 + dp(4.5f).coerceAtLeast(4)
                val head = dp(3.6f).coerceAtLeast(3)
                g2.color = ComposerColors.accentGlyph
                g2.stroke = BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                g2.drawLine(cx, shaftBottom, cx, shaftTop)
                g2.drawLine(cx - head, shaftTop + head, cx, shaftTop)
                g2.drawLine(cx + head, shaftTop + head, cx, shaftTop)
            } finally {
                g2.dispose()
            }
        }
    }

    companion object {
        private const val CHIP_HEIGHT = 24
        private const val CONTROL_HEIGHT = 28
        private const val CHIP_GAP = 6
        private const val PILL_GAP = 5
        private const val CHIP_LEFT_PAD = 7
        private const val CHIP_RIGHT_PAD = 2
        private const val CHIP_ICON_TO_TEXT = 5
        private const val CHIP_TEXT_TO_CLOSE = 2
        private const val CHIP_CLOSE_AREA = 16
        private const val CHIP_MAX_TEXT_WIDTH = 210
        private const val MENU_WIDTH_DP = 216
        private const val MAX_NOTE_ROWS = 4
        private val PRIMARY_TASKS = listOf(AgentTask.REFERENCE, AgentTask.EXPLAIN, AgentTask.REVIEW, AgentTask.REFACTOR)
    }
}

// ---------------------------------------------------------------------- 弹出菜单

private sealed class ComposerMenuEntry {
    data class Item(
        val text: String,
        val icon: Icon? = null,
        val selected: Boolean = false,
        val enabled: Boolean = true,
        val onClick: (() -> Unit)? = null,
    ) : ComposerMenuEntry()

    object Separator : ComposerMenuEntry()
}

private class ComposerPopupMenu(
    entries: List<ComposerMenuEntry>,
    private val popupWidth: Int,
) : JPopupMenu() {
    init {
        isOpaque = false
        border = null
        isBorderPainted = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        add(Box.createVerticalStrut(JBUI.scale(5)))
        for (entry in entries) {
            when (entry) {
                is ComposerMenuEntry.Item -> add(PopupRow(entry, popupWidth) { isVisible = false })
                ComposerMenuEntry.Separator -> add(PopupSeparator(popupWidth))
            }
        }
        add(Box.createVerticalStrut(JBUI.scale(5)))
    }

    override fun getPreferredSize(): Dimension {
        var height = 0
        for (component in components) height += component.preferredSize.height
        return Dimension(popupWidth, height)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val radius = JBUI.scale(8)
            g2.color = ComposerColors.popupBg
            g2.fillRoundRect(0, 0, width, height, radius, radius)
            g2.color = ComposerColors.popupBorder
            g2.stroke = BasicStroke(1f)
            g2.draw(
                RoundRectangle2D.Float(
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
}

private class PopupRow(
    private val entry: ComposerMenuEntry.Item,
    private val popupWidth: Int,
    private val dismiss: () -> Unit,
) : JComponent() {
    private var hovered = false

    init {
        isOpaque = false
        alignmentX = Component.CENTER_ALIGNMENT
        font = uiFont(13f)
        cursor = Cursor.getPredefinedCursor(if (entry.enabled) Cursor.HAND_CURSOR else Cursor.DEFAULT_CURSOR)
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                if (entry.enabled) {
                    hovered = true
                    repaint()
                }
            }

            override fun mouseExited(e: MouseEvent) {
                hovered = false
                repaint()
            }

            override fun mouseReleased(e: MouseEvent) {
                if (!entry.enabled || !SwingUtilities.isLeftMouseButton(e) || !contains(e.point)) return
                dismiss()
                entry.onClick?.invoke()
            }
        })
    }

    override fun getPreferredSize(): Dimension = Dimension(popupWidth, JBUI.scale(30))

    override fun getMinimumSize(): Dimension = preferredSize

    override fun getMaximumSize(): Dimension = preferredSize

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            val inset = JBUI.scale(4)
            if (hovered) {
                g2.color = ComposerColors.popupHoverBg
                g2.fillRoundRect(inset, 0, width - inset * 2, height, JBUI.scale(5), JBUI.scale(5))
            }
            val icon = entry.icon
            var textX = JBUI.scale(12)
            if (icon != null) {
                icon.paintIcon(this, g2, textX, (height - icon.iconHeight) / 2)
                textX += icon.iconWidth + JBUI.scale(8)
            }
            val textColor = if (entry.enabled) JBColor.foreground() else ComposerColors.popupDisabledText
            g2.font = font
            g2.color = textColor
            val fm = g2.getFontMetrics(font)
            val baseline = (height - fm.height) / 2 + fm.ascent
            val rightReserve = JBUI.scale(if (entry.selected) 30 else 12)
            val available = width - textX - rightReserve
            if (available > 0) {
                val text = clipText(entry.text, fm, available)
                g2.drawString(text, textX, baseline)
            }
            if (entry.selected) {
                val checkCenterX = width - JBUI.scale(18)
                val checkCenterY = height / 2
                g2.color = if (entry.enabled) JBColor.foreground() else ComposerColors.popupDisabledText
                g2.stroke = BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                g2.drawLine(checkCenterX - JBUI.scale(4), checkCenterY, checkCenterX - JBUI.scale(1), checkCenterY + JBUI.scale(3))
                g2.drawLine(checkCenterX - JBUI.scale(1), checkCenterY + JBUI.scale(3), checkCenterX + JBUI.scale(4), checkCenterY - JBUI.scale(3))
            }
        } finally {
            g2.dispose()
        }
    }
}

private class PopupSeparator(popupWidth: Int) : JComponent() {
    private val rowWidth = popupWidth

    init {
        isOpaque = false
        alignmentX = Component.CENTER_ALIGNMENT
    }

    override fun getPreferredSize(): Dimension = Dimension(rowWidth, JBUI.scale(9))

    override fun getMinimumSize(): Dimension = preferredSize

    override fun getMaximumSize(): Dimension = preferredSize

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            val y = height / 2
            val inset = JBUI.scale(10)
            g2.color = ComposerColors.popupSeparator
            g2.drawLine(inset, y, width - inset, y)
        } finally {
            g2.dispose()
        }
    }
}

// ---------------------------------------------------------------------- 配色与工具

private object ComposerColors {
    val fieldBg = JBColor(Color(248, 249, 251), Color(33, 35, 39))
    val fieldBorder = JBColor(Color(214, 217, 224), Color(64, 67, 74))
    val fieldFocusBorder = JBColor(Color(53, 116, 240), Color(74, 132, 255))
    val placeholder = JBColor(Color(145, 149, 158), Color(112, 116, 124))
    val secondaryText = JBColor(Color(130, 134, 142), Color(120, 124, 134))

    val chipBg = JBColor(Color(238, 240, 244), Color(43, 45, 50))
    val chipHoverBg = JBColor(Color(228, 231, 237), Color(53, 56, 62))
    val chipBorder = JBColor(Color(219, 222, 228), Color(60, 63, 70))
    val chipHoverBorder = JBColor(Color(198, 202, 210), Color(76, 80, 88))
    val chipText = JBColor(Color(44, 48, 56), Color(214, 217, 224))
    val closeGlyph = JBColor(Color(104, 108, 118), Color(152, 156, 166))
    val closeHoverBg = JBColor(Color(0, 0, 0, 24), Color(255, 255, 255, 28))
    val closeHoverGlyph = JBColor(Color(32, 36, 44), Color(238, 240, 244))

    val pillBg = JBColor(Color(247, 248, 250), Color(38, 40, 45))
    val pillHoverBg = JBColor(Color(238, 241, 246), Color(48, 51, 57))
    val pillBorder = JBColor(Color(216, 219, 225), Color(62, 65, 72))
    val pillHoverBorder = JBColor(Color(198, 202, 210), Color(78, 82, 90))
    val pillText = JBColor(Color(70, 74, 82), Color(190, 194, 204))
    val pillSelectedBg = JBColor(Color(228, 238, 255), Color(39, 61, 96))
    val pillSelectedBorder = JBColor(Color(120, 160, 240), Color(82, 126, 214))
    val pillSelectedText = JBColor(Color(26, 74, 170), Color(208, 224, 255))
    val pillDisabledText = JBColor(Color(158, 162, 170), Color(100, 104, 112))
    val pillDisabledBorder = JBColor(Color(226, 228, 233), Color(52, 54, 60))

    val glyph = JBColor(Color(86, 90, 98), Color(170, 174, 184))
    val glyphHover = JBColor(Color(38, 42, 50), Color(224, 227, 234))
    val ghostHoverBg = JBColor(Color(0, 0, 0, 18), Color(255, 255, 255, 22))
    val ghostPressedBg = JBColor(Color(0, 0, 0, 32), Color(255, 255, 255, 34))

    val accent = JBColor(Color(53, 116, 240), Color(53, 116, 240))
    val accentHover = JBColor(Color(74, 132, 248), Color(74, 132, 248))
    val accentPressed = JBColor(Color(43, 99, 214), Color(43, 99, 214))
    val accentGlyph = Color(255, 255, 255)

    val popupBg = JBColor(Color(247, 248, 250), Color(43, 45, 49))
    val popupBorder = JBColor(Color(205, 208, 214), Color(67, 70, 76))
    val popupHoverBg = JBColor(Color(214, 228, 250), Color(52, 84, 132))
    val popupSeparator = JBColor(Color(218, 221, 226), Color(66, 69, 75))
    val popupDisabledText = JBColor(Color(155, 159, 168), Color(104, 108, 116))
}

private fun uiFont(size: Float): Font =
    (UIManager.getFont("Label.font") ?: Font("Dialog", Font.PLAIN, 13)).deriveFont(size)

private fun dp(value: Float): Int = JBUI.scale(value).toInt()

private fun iconForChip(chip: AgentContextChip): Icon = when (chip.icon) {
    AgentChipIcon.JAVA -> AllIcons.FileTypes.Java
    AgentChipIcon.XML -> AllIcons.FileTypes.Xml
    AgentChipIcon.JSON -> AllIcons.FileTypes.Json
    AgentChipIcon.YAML -> AllIcons.FileTypes.Yaml
    AgentChipIcon.PROPERTIES -> AllIcons.FileTypes.Properties
    AgentChipIcon.FILE -> AllIcons.FileTypes.Text
    AgentChipIcon.CLASS -> AllIcons.Nodes.Class
    AgentChipIcon.INTERFACE -> AllIcons.Nodes.Interface
    AgentChipIcon.ENUM -> AllIcons.Nodes.Enum
    AgentChipIcon.METHOD -> AllIcons.Nodes.Method
    AgentChipIcon.FIELD -> AllIcons.Nodes.Field
    AgentChipIcon.CONSTANT -> AllIcons.Nodes.Constant
    AgentChipIcon.VARIABLE -> AllIcons.Nodes.Variable
    AgentChipIcon.PARAMETER -> AllIcons.Nodes.Parameter
    AgentChipIcon.SELECTION -> AllIcons.FileTypes.Text
    AgentChipIcon.WARNING -> AllIcons.General.Warning
}

private fun clipText(text: String, fm: java.awt.FontMetrics, maxWidth: Int): String {
    if (maxWidth <= 0) return ""
    if (fm.stringWidth(text) <= maxWidth) return text
    val ellipsis = "…"
    val ellipsisWidth = fm.stringWidth(ellipsis)
    if (ellipsisWidth > maxWidth) return ""
    val budget = maxWidth - ellipsisWidth
    var end = text.length
    while (end > 0 && fm.stringWidth(text.substring(0, end)) > budget) {
        end--
    }
    return text.substring(0, end).trimEnd() + ellipsis
}

private fun htmlTooltip(text: String): String =
    "<html>" + text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\n", "<br>") + "</html>"
