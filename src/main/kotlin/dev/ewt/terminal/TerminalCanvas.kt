package dev.ewt.terminal

import com.intellij.openapi.diagnostic.logger
import dev.ewt.terminal.win32.Win32
import java.awt.Canvas
import java.awt.Color
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent

/**
 * 整个工具窗口共享的唯一重量级宿主 Canvas。
 *
 * 所有终端会话的 Windows Terminal 原生窗口都成为这个 Canvas 的子窗口，会话切换只显示/隐藏对应的原生子窗口，
 * 不在创建/关闭会话时向 AWT 容器增删重量级组件，从而避免每次新建或关闭终端时整个 IDEA 窗口重绘闪烁。
 *
 * JBR 25 不再向插件公开 Component.getPeer()，因此通过 addNotify 前后当前进程 SunAwtCanvas 集合差定位 HWND。
 */
class TerminalCanvas(private val listener: Listener) : Canvas() {
    companion object {
        // 仅 EDT 访问。拆分、停靠或重建 peer 后，旧 HWND 不再对应可聚焦的组件。
        private val hosts = mutableMapOf<Long, TerminalCanvas>()

        internal fun focusHost(hwnd: Long): Boolean {
            val canvas = hosts[hwnd] ?: return false
            if (!canvas.isShowing || canvas.isFocusOwner) return false
            return canvas.requestFocusInWindow()
        }
    }

    interface Listener {
        fun onTerminalCanvasAvailable(hwnd: Long)
        fun onTerminalCanvasResized()
        fun onTerminalCanvasFocusGained()

        /**
         * 宿主 Canvas 的 peer 即将销毁（removeNotify）前同步回调。
         * 监听者必须在返回前把仍挂在该 HWND 下的 WT 子窗口迁走，否则 Windows 会随父窗口一并销毁它们。
         */
        fun onTerminalCanvasDetaching(hwnd: Long)
    }

    private val log = logger<TerminalCanvas>()

    @Volatile
    private var canvasHwnd: Long = 0L

    init {
        background = Color(12, 12, 12)
        isFocusable = true
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                Win32.shapeRounded(canvasHwnd)
                listener.onTerminalCanvasResized()
            }

            override fun componentShown(e: ComponentEvent) {
                Win32.shapeRounded(canvasHwnd)
                listener.onTerminalCanvasResized()
            }
        })
        addFocusListener(object : FocusAdapter() {
            override fun focusGained(e: FocusEvent) {
                listener.onTerminalCanvasFocusGained()
            }
        })
    }

    override fun addNotify() {
        val pid = ProcessHandle.current().pid().toInt()
        val before = Win32.findAwtCanvasWindows(pid)
        super.addNotify()
        val after = Win32.findAwtCanvasWindows(pid)
        val created = after - before
        val hwnd = created.singleOrNull()
        if (hwnd == null) {
            log.warn("EWT could not resolve a unique AWT Canvas HWND. before=$before after=$after created=$created")
            return
        }
        log.info("EWT shared AWT Canvas peer resolved: hwnd=0x${java.lang.Long.toHexString(hwnd)}")
        canvasHwnd = hwnd
        hosts[hwnd] = this
        // 把宿主 Canvas 本身裁剪为四角圆角卡片；WT 子窗口作为子窗口被同一形状裁剪，
        // 四角缺口露出下方工具窗口/编辑器背景，形成统一的圆角卡片外观。
        Win32.shapeRounded(hwnd)
        listener.onTerminalCanvasAvailable(hwnd)
    }

    override fun removeNotify() {
        val hwnd = canvasHwnd
        canvasHwnd = 0L
        if (hwnd != 0L) {
            hosts.remove(hwnd, this)
            try {
                listener.onTerminalCanvasDetaching(hwnd)
            } catch (t: Throwable) {
                log.warn("EWT failed to detach sessions from canvas 0x${java.lang.Long.toHexString(hwnd)}", t)
            }
        }
        super.removeNotify()
    }
}
