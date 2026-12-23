package dev.ewt.terminal

import dev.ewt.terminal.win32.Win32
import java.util.concurrent.ConcurrentHashMap

/**
 * 修复 Windows Terminal 隐藏系统鼠标指针后不恢复的问题。
 *
 * WT 在系统开启“打字时隐藏指针”时，会对输入按键调用 ShowCursor(FALSE)，
 * 并且只在收到 WM_ACTIVATE 或指针在 WT 内移动时才调用 ShowCursor(TRUE)。
 * WT 作为 IDEA 子窗口嵌入后，用户按 Tab（或其他按键）或鼠标停在标签/工具窗口上时，
 * 指针可能一直保持隐藏。
 *
 * 这里用轻量后台轮询 GetCursorInfo：一旦发现指针不可见，就让当前活动的 EWT 会话向 WT 补发
 * WM_ACTIVATE，使 WT 自己执行 ShowCursor(TRUE) 恢复指针。只隐藏时轮询，显示时只做一次 GetCursorInfo。
 */
object TerminalCursorGuard {
    private val sessions: MutableSet<TerminalSession> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var thread: Thread? = null

    fun register(session: TerminalSession) {
        sessions.add(session)
        ensureStarted()
    }

    fun unregister(session: TerminalSession) {
        sessions.remove(session)
    }

    private fun ensureStarted() {
        if (thread?.isAlive == true) return
        synchronized(this) {
            if (thread?.isAlive == true) return
            val worker = Thread({ loop() }, "EWT-Cursor-Guard").apply { isDaemon = true }
            thread = worker
            worker.start()
        }
    }

    private fun loop() {
        var hiddenPolls = 0
        while (true) {
            try {
                Thread.sleep(POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            if (sessions.isEmpty()) {
                hiddenPolls = 0
                continue
            }
            if (Win32.isCursorShowing()) {
                hiddenPolls = 0
                continue
            }
            if (hiddenPolls >= MAX_RESTORE_POLLS) continue
            hiddenPolls++
            var requested = false
            for (session in sessions) {
                if (session.restoreMouseCursor()) requested = true
            }
            // 当前没有活动的 EWT 会话（指针可能由其他程序隐藏）：不累计次数，也不反复发送。
            if (!requested) hiddenPolls = 0
        }
    }

    private const val POLL_MS = 30L
    private const val MAX_RESTORE_POLLS = 12
}
