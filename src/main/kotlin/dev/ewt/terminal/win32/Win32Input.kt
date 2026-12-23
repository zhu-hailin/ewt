package dev.ewt.terminal.win32

import com.intellij.openapi.diagnostic.logger
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer

/**
 * 最小化的 Windows 剪贴板 + 键盘输入封装（JNA 直接映射 user32/kernel32）。
 *
 * 用途：把智能体提示词写入剪贴板后向当前聚焦的 Windows Terminal InputSite 发送 Ctrl+V。
 * 不复用 AWT 剪贴板，是因为需要在后台调度线程中读取/恢复并获取剪贴板序列号。
 */
object Win32Input {
    data class ClipboardSnapshot(val hasText: Boolean, val text: String?, val sequence: Int)

    interface InputUser32 : Library {
        fun OpenClipboard(hWndNewOwner: Pointer?): Boolean
        fun CloseClipboard(): Boolean
        fun EmptyClipboard(): Boolean
        fun GetClipboardData(uFormat: Int): Pointer?
        fun SetClipboardData(uFormat: Int, hMem: Pointer?): Pointer?
        fun IsClipboardFormatAvailable(format: Int): Boolean
        fun GetClipboardSequenceNumber(): Int
        fun keybd_event(bVk: Byte, bScan: Byte, dwFlags: Int, dwExtraInfo: Pointer?)
        fun MapVirtualKey(uCode: Int, uMapType: Int): Int
    }

    interface MemoryKernel32 : Library {
        fun GlobalAlloc(uFlags: Int, dwBytes: Long): Pointer?
        fun GlobalLock(hMem: Pointer): Pointer?
        fun GlobalUnlock(hMem: Pointer): Boolean
        fun GlobalFree(hMem: Pointer?): Pointer?
    }

    private val log = logger<Win32Input>()
    private const val CF_UNICODETEXT = 13
    private const val GMEM_MOVEABLE = 0x0002
    private const val KEYEVENTF_KEYUP = 0x0002
    private const val VK_CONTROL = 0x11
    private const val VK_V = 0x56

    private val user32: InputUser32? by lazy {
        try {
            Native.load("user32", InputUser32::class.java)
        } catch (t: Throwable) {
            log.warn("EWT cannot load user32 for clipboard/input", t)
            null
        }
    }

    private val kernel32: MemoryKernel32? by lazy {
        try {
            Native.load("kernel32", MemoryKernel32::class.java)
        } catch (t: Throwable) {
            log.warn("EWT cannot load kernel32 for clipboard memory", t)
            null
        }
    }

    private fun <T> withClipboard(block: (InputUser32) -> T): T? {
        val api = user32 ?: return null
        var attempts = 0
        while (attempts < 12) {
            try {
                if (api.OpenClipboard(null)) {
                    try {
                        return block(api)
                    } finally {
                        try {
                            api.CloseClipboard()
                        } catch (_: Throwable) {
                        }
                    }
                }
            } catch (t: Throwable) {
                log.warn("EWT clipboard access failed", t)
                return null
            }
            attempts++
            try {
                Thread.sleep(25)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return null
    }

    fun clipboardSequenceNumber(): Int = try {
        user32?.GetClipboardSequenceNumber() ?: -1
    } catch (_: Throwable) {
        -1
    }

    /** 读取当前剪贴板文本快照；剪贴板被占用/无权限时返回 null。 */
    fun snapshotClipboard(): ClipboardSnapshot? = withClipboard { api ->
        val seq = api.GetClipboardSequenceNumber()
        val hasText = api.IsClipboardFormatAvailable(CF_UNICODETEXT)
        var text: String? = null
        if (hasText) {
            val handle = api.GetClipboardData(CF_UNICODETEXT)
            val mem = kernel32
            if (handle != null && mem != null) {
                val p = mem.GlobalLock(handle)
                try {
                    if (p != null) text = p.getWideString(0)
                } finally {
                    if (p != null) mem.GlobalUnlock(handle)
                }
            }
        }
        ClipboardSnapshot(hasText, text, seq)
    }

    fun readClipboardText(): String? = snapshotClipboard()?.text

    /** 用指定文本覆盖剪贴板（CF_UNICODETEXT）。 */
    fun writeClipboardText(text: String): Boolean = withClipboard { api ->
        val mem = kernel32 ?: return@withClipboard false
        if (!api.EmptyClipboard()) return@withClipboard false
        if (text.isEmpty()) return@withClipboard true
        val bytes = (text.length + 1).toLong() * 2L
        val handle = mem.GlobalAlloc(GMEM_MOVEABLE, bytes) ?: return@withClipboard false
        var transferred = false
        try {
            val p = mem.GlobalLock(handle) ?: return@withClipboard false
            val written = try {
                p.setWideString(0, text)
                true
            } finally {
                mem.GlobalUnlock(handle)
            }
            if (!written) return@withClipboard false
            transferred = api.SetClipboardData(CF_UNICODETEXT, handle) != null
            transferred
        } finally {
            if (!transferred) {
                try {
                    mem.GlobalFree(handle)
                } catch (_: Throwable) {
                }
            }
        }
    } ?: false

    /** 清空剪贴板（当原来的剪贴板没有文本可恢复时，用它避免把提示词留在用户的剪贴板里）。 */
    fun clearClipboard(): Boolean = withClipboard { api ->
        api.EmptyClipboard()
    } ?: false

    private fun keyEvent(vk: Int, keyUp: Boolean) {
        val api = user32 ?: return
        val scan = try {
            api.MapVirtualKey(vk, 0) and 0xFF
        } catch (_: Throwable) {
            0
        }
        api.keybd_event(vk.toByte(), scan.toByte(), if (keyUp) KEYEVENTF_KEYUP else 0, null)
    }

    /** 向当前前台焦点窗口发送 Ctrl+V（按下/抬起之间留有短暂间隔）。 */
    fun sendCtrlV(): Boolean {
        if (user32 == null) return false
        return try {
            keyEvent(VK_CONTROL, false)
            Thread.sleep(25)
            keyEvent(VK_V, false)
            Thread.sleep(35)
            keyEvent(VK_V, true)
            Thread.sleep(25)
            keyEvent(VK_CONTROL, true)
            true
        } catch (t: Throwable) {
            log.warn("EWT sendCtrlV failed", t)
            // 尽力释放 Ctrl，避免按键卡住
            try {
                keyEvent(VK_CONTROL, true)
            } catch (_: Throwable) {
            }
            false
        }
    }
}
