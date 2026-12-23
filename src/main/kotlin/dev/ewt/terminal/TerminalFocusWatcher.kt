package dev.ewt.terminal

import com.intellij.openapi.diagnostic.logger
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.platform.win32.WinUser
import dev.ewt.terminal.win32.Win32
import java.awt.AWTEvent
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.MouseEvent
import java.util.concurrent.ConcurrentHashMap

/**
 * 全局 EVENT_OBJECT_FOCUS 监听（事件驱动，不轮询）。
 *
 * 当用户点击已嵌入的 Windows Terminal，或通过 IDEA 工具窗口激活它时，
 * 系统会把焦点交给 WT 的窗口/InputSite。这里捕获该事件并交给对应会话，
 * 由会话后台线程挂接 IDEA UI 与 InputSite 的输入队列，从而激活 TSF/微软拼音。
 *
 * 仅匹配已注册会话的 WT 窗口子树（hwnd 等于 WT 窗口或为其后代），
 * 不会因为用户自行打开的其他 Windows Terminal 窗口而触发。
 */
object TerminalFocusWatcher {
    private val log = logger<TerminalFocusWatcher>()
    private val sessions = ConcurrentHashMap<Long, TerminalSession>()

    // 同一子树内的 UIA 焦点通知不代表用户重新进入终端。
    @Volatile
    private var activeSession: TerminalSession? = null

    @Volatile
    private var hookThread: Thread? = null

    @Volatile
    private var hookProc: WinUser.WinEventProc? = null

    @Volatile
    private var hookHandle: WinNT.HANDLE? = null

    // Swing 可能仍认为编辑器已聚焦，重复点击同一编辑器时不会再收到 focusGained。
    // 使用实际 AWT 按下事件，避免快速点击落在两次鼠标采样之间。
    private val ideaPress = AWTEventListener { event ->
        if (event is MouseEvent && event.id == MouseEvent.MOUSE_PRESSED && event.button == MouseEvent.BUTTON1) {
            val root = Win32.foregroundWindow()
            if (root != 0L && Win32.windowAtPointer() == root) {
                val focus = Win32.foregroundFocus()
                sessions.forEach { (wt, session) ->
                    session.onIdeaPress(root, Win32.isDescendantOf(focus, wt))
                }
            }
        }
    }

    @Synchronized
    fun register(wtHwnd: Long, session: TerminalSession) {
        if (wtHwnd == 0L) return
        if (sessions.isEmpty()) Toolkit.getDefaultToolkit().addAWTEventListener(ideaPress, AWTEvent.MOUSE_EVENT_MASK)
        sessions[wtHwnd] = session
        ensureStarted()
    }

    @Synchronized
    fun unregister(wtHwnd: Long) {
        val removed = sessions.remove(wtHwnd) ?: return
        if (activeSession === removed) activeSession = null
        if (sessions.isEmpty()) Toolkit.getDefaultToolkit().removeAWTEventListener(ideaPress)
    }

    @Synchronized
    private fun ensureStarted() {
        if (hookThread?.isAlive == true) return
        val thread = Thread({ runHookLoop() }, "EWT-Focus-Watcher")
        thread.isDaemon = true
        thread.start()
        hookThread = thread
    }

    private fun runHookLoop() {
        val callback = object : WinUser.WinEventProc {
            override fun callback(
                hWinEventHook: WinNT.HANDLE?,
                event: WinDef.DWORD?,
                hwnd: WinDef.HWND?,
                idObject: WinDef.LONG?,
                idChild: WinDef.LONG?,
                dwEventThread: WinDef.DWORD?,
                dwmsEventTime: WinDef.DWORD?,
            ) {
                if (event == null || (event.toInt() and 0xFFFF) != EVENT_OBJECT_FOCUS) return
                val target = hwnd ?: return
                dispatchFocus(Pointer.nativeValue(target.pointer))
            }
        }
        // 保存强引用，防止 JNA 回调对象被 GC 回收。
        hookProc = callback

        val flags = WINEVENT_OUTOFCONTEXT // 必须接收 IDEA 自己的焦点事件
        val hook = User32.INSTANCE.SetWinEventHook(
            EVENT_OBJECT_FOCUS,
            EVENT_OBJECT_FOCUS,
            null,
            callback,
            0,
            0,
            flags,
        )
        if (hook == null) {
            log.warn("EWT SetWinEventHook(EVENT_OBJECT_FOCUS) failed: GetLastError=${Native.getLastError()}")
            return
        }
        hookHandle = hook
        log.info("EWT focus watcher started (event-driven WinEvent hook)")

        val msg = WinUser.MSG()
        while (true) {
            val result = User32.INSTANCE.GetMessage(msg, null, 0, 0)
            if (result <= 0) break
            User32.INSTANCE.TranslateMessage(msg)
            User32.INSTANCE.DispatchMessage(msg)
        }
        log.info("EWT focus watcher message loop ended")
    }

    // 先作废上一次点击尚未执行的请求，包括点击编辑器但原生焦点 HWND 没有变化的情况。
    @Volatile
    var pressSerial = 0L
        private set

    internal fun onPrimaryPress() {
        val serial = ++pressSerial
        val foreground = Win32.foregroundWindow()
        if (foreground == 0L || sessions.keys.none { it == foreground || Win32.rootAncestor(it) == foreground }) return
        val hit = Win32.windowAtPointer()
        sessions.entries.firstOrNull { (wt, session) ->
            session.isAliveForInput && Win32.visible(wt) && Win32.isDescendantOf(hit, wt)
        }?.value?.onNativePress(serial)
    }

    private fun dispatchFocus(focusHwnd: Long) {
        if (sessions.isEmpty()) return
        // 事件可能已排队过时，且辅助功能事件的 HWND 不一定是键盘焦点。
        val current = Win32.foregroundFocus()
        val target = sessions.entries.firstOrNull { (wt, _) ->
            Win32.isDescendantOf(current, wt) && Win32.isDescendantOf(focusHwnd, wt)
        }?.value
        if (target == null && sessions.keys.any { Win32.isDescendantOf(current, it) }) return
        if (activeSession === target) return
        val previous = activeSession
        activeSession = target
        if (current != 0L && previous?.fileSync !== target?.fileSync) previous?.fileSync?.leave(previous)
        target?.requestFocusRepair()
    }

    private const val EVENT_OBJECT_FOCUS = 0x8005
    private const val WINEVENT_OUTOFCONTEXT = 0x0000
}
