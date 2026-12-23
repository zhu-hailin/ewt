package dev.ewt.terminal

import com.intellij.openapi.diagnostic.logger
import dev.ewt.terminal.win32.Win32
import java.util.concurrent.ConcurrentHashMap

/** 只在前台宿主中检测隐藏状态，每轮隐藏最多通知同一 WT 线程两次。 */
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
        val attempts = mutableMapOf<Long, Int>()
        var lastTick: Int? = null
        var lastAttempt = 0L
        while (true) {
            try {
                Thread.sleep(POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            if (sessions.isEmpty() || Win32.isCursorShowing()) {
                attempts.clear()
                continue
            }
            // 连续打字可能在两次采样间完成显示和再次隐藏。仅在有新输入时重新允许恢复。
            val now = System.nanoTime()
            if (attempts.isNotEmpty() && now - lastAttempt < 100_000_000L) continue
            val tick = Win32.lastInputTick()
            if (tick != lastTick) attempts.clear()
            lastTick = tick
            val foreground = Win32.foregroundWindow()
            val threads = sessions.map { it.cursorThread(foreground) }.filter { it != 0L }.toSet()
            for (thread in threads) {
                val sent = attempts[thread] ?: 0
                if (sent >= 2 || Win32.foregroundWindow() != foreground) continue
                attempts[thread] = sent + 1
                lastAttempt = now
                if (!Win32.wakeCursorThread(thread) && sent == 0) {
                    logger<TerminalCursorGuard>().debug("EWT cursor thread notification failed: $thread")
                }
            }
        }
    }

    private const val POLL_MS = 30L
}
