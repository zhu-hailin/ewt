package dev.ewt.terminal

import com.intellij.openapi.diagnostic.logger
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.platform.win32.WinUser
import dev.ewt.terminal.win32.Win32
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

    // 仅在 WinEvent 监听线程读写：当前持有输入队列挂接的会话。
    private var activeSession: TerminalSession? = null

    @Volatile
    private var hookThread: Thread? = null

    @Volatile
    private var hookProc: WinUser.WinEventProc? = null

    @Volatile
    private var hookHandle: WinNT.HANDLE? = null

    fun register(wtHwnd: Long, session: TerminalSession) {
        if (wtHwnd == 0L) return
        sessions[wtHwnd] = session
        ensureStarted()
    }

    fun unregister(wtHwnd: Long) {
        if (wtHwnd == 0L) return
        val removed = sessions.remove(wtHwnd)
        if (removed != null) {
            synchronized(this) {
                if (activeSession === removed) activeSession = null
            }
        }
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

        val flags = WINEVENT_OUTOFCONTEXT or WINEVENT_SKIPOWNPROCESS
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

    private fun dispatchFocus(focusHwnd: Long) {
        var target: TerminalSession? = null
        for ((wtHwnd, session) in sessions) {
            if (Win32.isDescendantOf(focusHwnd, wtHwnd)) {
                target = session
                break
            }
        }
        if (target == null) {
            // 焦点离开所有嵌入的 WT（例如回到 IDEA 编辑器/对话框）时立即释放输入队列挂接；
            // 否则 IDEA 里的键盘输入仍会经共享队列被 Windows Terminal 看到并触发 ShowCursor(FALSE) 隐藏系统指针。
            val previous = synchronized(this) {
                val old = activeSession
                activeSession = null
                old
            }
            previous?.requestFocusDetach()
            return
        }
        val matched = target
        val previous = synchronized(this) {
            val old = activeSession
            activeSession = matched
            old
        }
        if (previous != null && previous !== matched) {
            // 同一时间只保留一个会话挂接在 IDEA UI 输入队列上，切换终端时释放上一个。
            previous.requestFocusDetach()
        }
        // 回调在监听线程上，只做投递，不阻塞；实际挂接在会话后台线程完成。
        matched.requestFocusRepair()
    }

    private const val EVENT_OBJECT_FOCUS = 0x8005
    private const val WINEVENT_OUTOFCONTEXT = 0x0000
    private const val WINEVENT_SKIPOWNPROCESS = 0x0002
}
