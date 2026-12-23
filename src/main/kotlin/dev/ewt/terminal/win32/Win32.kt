package dev.ewt.terminal.win32

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.GDI32
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.ptr.IntByReference

/**
 * 对 Win32 的最小封装。所有跨进程窗口操作都只针对“本次启动并用唯一令牌识别出的” HWND。
 */
object Win32 {
    const val WT_WINDOW_CLASS = "CASCADIA_HOSTING_WINDOW_CLASS"
    private const val AWT_CANVAS_CLASS = "SunAwtCanvas"

    interface CursorUser32 : Library {
        fun GetCursorInfo(pci: Pointer): Boolean
    }

    private val cursorApi: CursorUser32? by lazy {
        try {
            Native.load("user32", CursorUser32::class.java)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 当前系统鼠标指针是否处于显示状态（CURSORINFO.dwFlags & CURSOR_SHOWING）。
     * 无法读取时保守返回 true，避免误触发恢复逻辑。
     */
    fun isCursorShowing(): Boolean {
        val api = cursorApi ?: return true
        return try {
            val size = if (Native.POINTER_SIZE == 8) 24 else 20
            val buffer = Memory(size.toLong())
            buffer.setInt(0, size)
            if (!api.GetCursorInfo(buffer)) return true
            (buffer.getInt(4) and 0x0001) != 0
        } catch (_: Throwable) {
            true
        }
    }

    private const val GWL_STYLE = -16
    private const val GWL_EXSTYLE = -20

    // 目标子窗口样式：WS_CHILD | WS_VISIBLE | WS_CLIPSIBLINGS | WS_CLIPCHILDREN
    private const val CHILD_STYLE = 0x56000000L

    private const val WS_EX_DLGMODALFRAME = 0x00000001L
    private const val WS_EX_TOOLWINDOW = 0x00000080L
    private const val WS_EX_WINDOWEDGE = 0x00000100L
    private const val WS_EX_CLIENTEDGE = 0x00000200L
    private const val WS_EX_APPWINDOW = 0x00040000L

    // WS_EX_NOREDIRECTIONBITMAP 是 Windows Terminal 初始化时设置的，运行期无法移除，
    // 嵌入后继续保留；实测在 Windows 11 26300 + Per-Monitor V2 下可正常合成。
    private const val WS_EX_STRIP_MASK = WS_EX_DLGMODALFRAME or WS_EX_TOOLWINDOW or WS_EX_WINDOWEDGE or
        WS_EX_CLIENTEDGE or WS_EX_APPWINDOW

    private const val GA_ROOT = 2
    private const val WS_CHILD_STYLE_BIT = 0x40000000L
    private const val WS_POPUP_STYLE_BIT = 0x80000000L

    data class WindowInfo(
        val hwnd: Long,
        val pid: Int,
        val className: String,
        val title: String,
        val visible: Boolean,
    )

    data class Size(val width: Int, val height: Int)

    class Win32Exception(message: String) : RuntimeException(message)

    // ---------------------------------------------------------------------
    // 基本窗口信息
    // ---------------------------------------------------------------------

    private fun hwnd(value: Long): WinDef.HWND = WinDef.HWND(Pointer.createConstant(value))

    private fun raw(hwnd: WinDef.HWND): Long = Pointer.nativeValue(hwnd.pointer)

    private fun className(hwnd: WinDef.HWND): String {
        val buf = CharArray(256)
        val len = User32.INSTANCE.GetClassName(hwnd, buf, buf.size)
        return if (len <= 0) "" else String(buf, 0, len)
    }

    private fun windowText(hwnd: WinDef.HWND): String {
        val buf = CharArray(1024)
        val len = User32.INSTANCE.GetWindowText(hwnd, buf, buf.size)
        return if (len <= 0) "" else String(buf, 0, len)
    }

    private fun pidOf(hwnd: WinDef.HWND): Int {
        val pid = IntByReference(0)
        User32.INSTANCE.GetWindowThreadProcessId(hwnd, pid)
        return pid.value
    }

    private fun info(hwnd: WinDef.HWND): WindowInfo = WindowInfo(
        hwnd = raw(hwnd),
        pid = pidOf(hwnd),
        className = className(hwnd),
        title = windowText(hwnd),
        visible = User32.INSTANCE.IsWindowVisible(hwnd),
    )

    fun isWindow(hwnd: Long): Boolean = hwnd != 0L && User32.INSTANCE.IsWindow(hwnd(hwnd))

    /** 当前桌面上所有 Windows Terminal 顶层窗口。 */
    fun listTerminalWindows(): List<WindowInfo> {
        val result = ArrayList<WindowInfo>()
        val callback = object : WinUser.WNDENUMPROC {
            override fun callback(hwnd: WinDef.HWND?, data: Pointer?): Boolean {
                if (hwnd != null && className(hwnd) == WT_WINDOW_CLASS) {
                    result.add(info(hwnd))
                }
                return true
            }
        }
        User32.INSTANCE.EnumWindows(callback, null)
        return result
    }

    /**
     * 启动期发现：在 [beforeHwnds] 之外，查找类名精确为 CASCADIA_HOSTING_WINDOW_CLASS
     * 且标题精确等于 [titleToken] 的顶层窗口。只用于启动时定位本次创建的唯一窗口，
     * 嵌入后不再轮询窗口位置或大小。
     */
    fun findNewTerminalWindow(
        beforeHwnds: Set<Long>,
        titleToken: String,
        timeoutMillis: Long,
        cancelled: () -> Boolean,
    ): WindowInfo? {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (cancelled()) return null
            val found = listTerminalWindows().firstOrNull {
                it.hwnd !in beforeHwnds && it.title == titleToken
            }
            if (found != null) return found
            try {
                Thread.sleep(35)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return null
    }

    /** 仅在关闭/校验时使用：HWND、PID、窗口类、唯一标题全部匹配才算本次会话的窗口。 */
    fun isExpectedTerminalWindow(hwnd: Long, expectedPid: Int, titleToken: String): Boolean {
        if (!isWindow(hwnd)) return false
        val h = hwnd(hwnd)
        return className(h) == WT_WINDOW_CLASS && pidOf(h) == expectedPid && windowText(h) == titleToken
    }

    // ---------------------------------------------------------------------
    // 隐藏启动 wt.exe（SW_HIDE），避免悬浮窗口闪烁和抢占前台焦点
    // ---------------------------------------------------------------------

    fun launchWindowsTerminalHidden(wtExe: String, arguments: List<String>): Int {
        val commandLine = buildString {
            append(quoteWindowsArgument(wtExe))
            for (arg in arguments) {
                append(' ')
                append(quoteWindowsArgument(arg))
            }
        }
        // CreateProcessW 可能改写命令行缓冲区，传入以 NUL 结尾的可写 char[]。
        val mutableCommandLine = (commandLine + "\u0000").toCharArray()
        val startupInfo = WinBase.STARTUPINFO()
        startupInfo.cb = WinDef.DWORD(startupInfo.size().toLong())
        startupInfo.dwFlags = WinBase.STARTF_USESHOWWINDOW
        startupInfo.wShowWindow = WinDef.WORD(0) // SW_HIDE
        val processInfo = WinBase.PROCESS_INFORMATION()
        val ok = Kernel32.INSTANCE.CreateProcessW(
            wtExe,
            mutableCommandLine,
            null,
            null,
            false,
            WinDef.DWORD(0),
            null,
            null,
            startupInfo,
            processInfo,
        )
        if (!ok) {
            throw Win32Exception("CreateProcessW(wt.exe, SW_HIDE) 失败，GetLastError=${Native.getLastError()}")
        }
        try {
            return processInfo.dwProcessId.toInt()
        } finally {
            Kernel32.INSTANCE.CloseHandle(processInfo.hThread)
            Kernel32.INSTANCE.CloseHandle(processInfo.hProcess)
        }
    }

    /** 标准 Windows 命令行参数转义（CommandLineToArgvW 规则）。 */
    fun quoteWindowsArgument(arg: String): String {
        if (arg.isNotEmpty() && arg.none { it == ' ' || it == '\t' || it == '\n' || it == '\u000b' || it == '"' }) {
            return arg
        }
        val sb = StringBuilder("\"")
        var backslashes = 0
        for (ch in arg) {
            if (ch == '\\') {
                backslashes++
            } else if (ch == '"') {
                repeat(backslashes * 2 + 1) { sb.append('\\') }
                sb.append('"')
                backslashes = 0
            } else {
                repeat(backslashes) { sb.append('\\') }
                sb.append(ch)
                backslashes = 0
            }
        }
        repeat(backslashes * 2) { sb.append('\\') }
        sb.append('"')
        return sb.toString()
    }

    // ---------------------------------------------------------------------
    // 宿主 Canvas 的 HWND 定位
    // ---------------------------------------------------------------------

    /** 当前进程内所有 AWT 重量级 Canvas 的原生 HWND。 */
    fun findAwtCanvasWindows(pid: Int): Set<Long> {
        val result = LinkedHashSet<Long>()
        val childCallback = object : WinUser.WNDENUMPROC {
            override fun callback(hwnd: WinDef.HWND?, data: Pointer?): Boolean {
                if (hwnd != null && pidOf(hwnd) == pid && className(hwnd) == AWT_CANVAS_CLASS) {
                    result.add(raw(hwnd))
                }
                return true
            }
        }
        val topCallback = object : WinUser.WNDENUMPROC {
            override fun callback(hwnd: WinDef.HWND?, data: Pointer?): Boolean {
                if (hwnd != null && pidOf(hwnd) == pid) {
                    User32.INSTANCE.EnumChildWindows(hwnd, childCallback, null)
                }
                return true
            }
        }
        User32.INSTANCE.EnumWindows(topCallback, null)
        return result
    }

    // ---------------------------------------------------------------------
    // 嵌入、样式、尺寸、焦点
    // ---------------------------------------------------------------------

    fun getClientSize(hwndValue: Long): Size? {
        if (!isWindow(hwndValue)) return null
        val rect = WinDef.RECT()
        if (!User32.INSTANCE.GetClientRect(hwnd(hwndValue), rect)) return null
        val width = rect.right - rect.left
        val height = rect.bottom - rect.top
        return if (width > 0 && height > 0) Size(width, height) else null
    }

    /**
     * 把 Windows Terminal 顶层窗口变成宿主 Canvas 的原生子窗口，并同步为宿主客户区大小。
     * 必须只在后台线程调用；不得在 IDEA EDT 上执行跨进程窗口调用。
     */
    fun embedInHost(wtHwnd: Long, hostHwnd: Long) {
        if (!isWindow(wtHwnd)) throw Win32Exception("Windows Terminal 窗口已不存在：$wtHwnd")
        if (!isWindow(hostHwnd)) throw Win32Exception("宿主 Canvas 窗口已不存在：$hostHwnd")
        val wt = hwnd(wtHwnd)
        val host = hwnd(hostHwnd)

        // 1. 重新设置父窗口。旧父窗口是桌面时返回 NULL 且 lastError=0，因此结合后续校验判断。
        val oldParent = User32.INSTANCE.SetParent(wt, host)
        val setParentError = Native.getLastError()
        if (oldParent == null && setParentError != 0) {
            throw Win32Exception("SetParent 失败，GetLastError=$setParentError")
        }

        // 2. 去掉标题栏/边框/弹出窗口样式，改为 WS_CHILD。
        User32.INSTANCE.SetWindowLongPtr(wt, GWL_STYLE, Pointer.createConstant(CHILD_STYLE))
        val styleAfter = User32.INSTANCE.GetWindowLongPtr(wt, GWL_STYLE).toLong()
        if ((styleAfter and WS_CHILD_STYLE_BIT) == 0L || (styleAfter and WS_POPUP_STYLE_BIT) != 0L) {
            throw Win32Exception("设置 WS_CHILD 样式失败，style=0x${java.lang.Long.toHexString(styleAfter)}")
        }

        // 3. 去掉扩展边框样式，但保留 Windows Terminal 的 WS_EX_NOREDIRECTIONBITMAP。
        val exBefore = User32.INSTANCE.GetWindowLongPtr(wt, GWL_EXSTYLE).toLong()
        val exDesired = exBefore and WS_EX_STRIP_MASK.inv()
        if (exDesired != exBefore) {
            User32.INSTANCE.SetWindowLongPtr(wt, GWL_EXSTYLE, Pointer.createConstant(exDesired))
        }
        val exAfter = User32.INSTANCE.GetWindowLongPtr(wt, GWL_EXSTYLE).toLong()
        if ((exAfter and WS_EX_STRIP_MASK) != 0L) {
            User32.INSTANCE.SetWindowLongPtr(wt, GWL_EXSTYLE, Pointer.createConstant(exAfter and WS_EX_STRIP_MASK.inv()))
        }

        // 4. 初始尺寸直接取宿主客户区的物理像素（宽度额外加上被裁掉的 WT 滚动条列），避免 DPI 缩放误差。
        val size = getClientSize(hostHwnd) ?: Size(1, 1)
        val ok = User32.INSTANCE.SetWindowPos(
            wt,
            null,
            0,
            0,
            size.width + scrollbarReservePx(),
            size.height,
            WinUserFlags.SWP_RESIZE_FLAGS,
        )
        if (!ok) {
            throw Win32Exception("SetWindowPos 失败，GetLastError=${Native.getLastError()}")
        }

        // 5. 校验父子关系（样式切换后 Windows 才会完成内部挂接）。
        var parentOk = false
        val deadline = System.nanoTime() + 500_000_000L
        while (System.nanoTime() < deadline) {
            val parent = User32.INSTANCE.GetParent(wt)
            if (parent != null && raw(parent) == hostHwnd) {
                parentOk = true
                break
            }
            try {
                Thread.sleep(15)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        if (!parentOk) {
            throw Win32Exception("SetParent 后父窗口校验失败，期望 0x${java.lang.Long.toHexString(hostHwnd)}")
        }
        // 首次嵌入即套用圆角裁剪，避免方形 WT 窗口盖住 Canvas 的圆角；同时裁掉右侧滚动条列。
        shapeWtVisible(wtHwnd)
    }

    // ---------------------------------------------------------------------
    // 停靠中转窗口：在宿主 Canvas peer 即将销毁前临时接收 WT 子窗口
    // ---------------------------------------------------------------------

    @Volatile
    private var parkingHwnd: Long = 0L

    /**
     * 本进程内的隐藏顶层窗口，只用于在宿主 Canvas 销毁/重建间隙临时挂接 WT 子窗口，
     * 避免子窗口随旧父 HWND 一起被 DestroyWindow。首次调用时创建。
     */
    fun parkingWindow(): Long {
        val existing = parkingHwnd
        if (existing != 0L && isWindow(existing)) return existing
        synchronized(this) {
            val again = parkingHwnd
            if (again != 0L && isWindow(again)) return again
            val hInstance = Kernel32.INSTANCE.GetModuleHandle(null)
            val created = User32.INSTANCE.CreateWindowEx(
                0,
                "STATIC",
                "EWT-Parking",
                WinUser.WS_POPUP,
                0,
                0,
                1,
                1,
                null,
                null,
                hInstance,
                null,
            ) ?: return 0L
            parkingHwnd = raw(created)
            return parkingHwnd
        }
    }

    /** 把 WT 子窗口隐藏并挂到隐藏中转窗口（保留 WS_CHILD 与终端进程/内容）。 */
    fun parkChild(wtHwnd: Long): Boolean {
        if (!isWindow(wtHwnd)) return false
        val park = parkingWindow()
        if (park == 0L) return false
        val wt = hwnd(wtHwnd)
        User32.INSTANCE.ShowWindow(wt, 0) // SW_HIDE
        User32.INSTANCE.SetParent(wt, hwnd(park))
        // 保留 WS_CHILD 样式但不含 WS_VISIBLE，避免成为可见顶层窗口。
        val parkedStyle = CHILD_STYLE and 0x10000000L.inv()
        User32.INSTANCE.SetWindowLongPtr(wt, GWL_STYLE, Pointer.createConstant(parkedStyle))
        val parent = User32.INSTANCE.GetParent(wt)
        return parent != null && raw(parent) == park
    }

    /** 隐藏共享宿主中的终端子窗口（保留窗口与进程，仅取消可见）。 */
    fun hideChild(wtHwnd: Long): Boolean {
        if (!isWindow(wtHwnd)) return false
        return User32.INSTANCE.ShowWindow(hwnd(wtHwnd), 0) // SW_HIDE
    }

    // ---------------------------------------------------------------------
    // 终端卡片外观：统一留白 + 四角圆角（由 Swing 边距 + 原生窗口 Region 共同实现）
    // ---------------------------------------------------------------------

    /** 终端卡片四周的统一留白（逻辑像素，与 DPI 无关，由 JBUI 缩放）。 */
    const val CARD_MARGIN_DP = 8

    /** 终端卡片四角的圆角半径（逻辑像素）。 */
    const val CARD_CORNER_RADIUS_DP = 8.0

    /** Windows Terminal 滚动条列宽度（与 WT 源码 ScrollBarSize=16 一致，逻辑像素）。 */
    private const val WT_SCROLLBAR_DP = 16.0

    /** 当前屏幕 DPI（96 = 100%）。 */
    private fun screenDpi(): Int {
        return try {
            val dc = User32.INSTANCE.GetDC(null)
            if (dc != null) {
                try {
                    GDI32.INSTANCE.GetDeviceCaps(dc, 88 /* LOGPIXELSX */).let { if (it > 0) it else 96 }
                } finally {
                    User32.INSTANCE.ReleaseDC(null, dc)
                }
            } else {
                96
            }
        } catch (_: Throwable) {
            96
        }
    }

    private fun dpiScale(): Double {
        val dpi = screenDpi().toDouble()
        return if (dpi > 0.0) dpi / 96.0 else 1.0
    }

    /** 按当前屏幕 DPI 计算圆角半径（物理像素）。 */
    fun scaledCornerRadius(hwndValue: Long): Int {
        return Math.round(CARD_CORNER_RADIUS_DP * dpiScale()).toInt().coerceAtLeast(1)
    }

    /**
     * Windows Terminal 滚动条在窗口右侧固定占用的宽度（物理像素）。
     *
     * 不改用户 Windows Terminal 的 settings.json 就无法关闭它；这里把 WT 窗口本身向右多留出这段宽度，
     * 让滚动条落在宿主 Canvas 之外被父窗口/圆角 Region 裁掉，而终端文本区宽度仍等于可见卡片宽度。
     */
    private fun scrollbarReservePx(): Int =
        Math.round(WT_SCROLLBAR_DP * dpiScale()).toInt().coerceAtLeast(1)

    /** 把窗口（Canvas 或 WT 子窗口）裁剪为四角圆角矩形；尺寸变化时需重新调用。 */
    fun shapeRounded(hwndValue: Long): Boolean {
        if (!isWindow(hwndValue)) return false
        val size = getClientSize(hwndValue) ?: return false
        val radius = scaledCornerRadius(hwndValue).coerceAtMost(minOf(size.width, size.height) / 2)
        val region = GDI32.INSTANCE.CreateRoundRectRgn(
            0,
            0,
            size.width + 1,
            size.height + 1,
            radius * 2,
            radius * 2,
        ) ?: return false
        val ok = User32.INSTANCE.SetWindowRgn(hwnd(hwndValue), region, true) != 0
        if (!ok) {
            GDI32.INSTANCE.DeleteObject(region)
        }
        return ok
    }

    /**
     * 裁剪 WT 子窗口：右侧多出的滚动条列整体裁掉，只保留与宿主等宽的圆角可见区域。
     * 这样 WT 自己的滚动条与右侧箭头不会显示，而终端文本区宽度仍与卡片可见宽度一致。
     */
    private fun shapeWtVisible(wtHwnd: Long) {
        if (!isWindow(wtHwnd)) return
        val size = getClientSize(wtHwnd) ?: return
        val reserve = scrollbarReservePx()
        val visibleWidth = (size.width - reserve).coerceAtLeast(1)
        val radius = scaledCornerRadius(wtHwnd).coerceAtMost(minOf(visibleWidth, size.height) / 2)
        val region = GDI32.INSTANCE.CreateRoundRectRgn(
            0,
            0,
            visibleWidth + 1,
            size.height + 1,
            radius * 2,
            radius * 2,
        ) ?: return
        val ok = User32.INSTANCE.SetWindowRgn(hwnd(wtHwnd), region, true) != 0
        if (!ok) {
            GDI32.INSTANCE.DeleteObject(region)
        }
    }

    fun resizeChild(wtHwnd: Long, width: Int, height: Int): Boolean {
        if (!isWindow(wtHwnd) || width <= 0 || height <= 0) return false
        // 宽度多加一列滚动条宽度并裁掉，从而不显示 WT 滚动条且文本区宽度不变。
        val ok = User32.INSTANCE.SetWindowPos(
            hwnd(wtHwnd),
            null,
            0,
            0,
            width + scrollbarReservePx(),
            height,
            WinUserFlags.SWP_RESIZE_FLAGS,
        )
        if (ok) shapeWtVisible(wtHwnd)
        return ok
    }

    // ---------------------------------------------------------------------
    // 焦点桥接：IDEA UI 线程 <-> Windows Terminal InputSite 线程
    // ---------------------------------------------------------------------

    private const val GA_PARENT = 1

    data class FocusBridgeResult(
        val attached: Boolean,
        val ideaThread: Long,
        val inputThread: Long,
        val foregroundOk: Boolean,
        val inputFocused: Boolean,
    )

    fun rootAncestor(hwndValue: Long): Long? {
        if (!isWindow(hwndValue)) return null
        val ancestor = User32.INSTANCE.GetAncestor(hwnd(hwndValue), GA_ROOT) ?: return null
        return raw(ancestor)
    }

    fun parentOf(hwndValue: Long): Long {
        val parent = User32.INSTANCE.GetParent(hwnd(hwndValue)) ?: return 0L
        return raw(parent)
    }

    /** hwnd 是否等于 ancestor 或位于其子树中（沿父链向上，最多 12 层）。 */
    fun isDescendantOf(hwndValue: Long, ancestorValue: Long): Boolean {
        var current = hwndValue
        repeat(12) {
            if (current == 0L) return false
            if (current == ancestorValue) return true
            current = parentOf(current)
        }
        return false
    }

    fun foregroundWindow(): Long {
        val hwnd = User32.INSTANCE.GetForegroundWindow() ?: return 0L
        return raw(hwnd)
    }

    fun threadIdOfWindow(hwndValue: Long): Long =
        User32.INSTANCE.GetWindowThreadProcessId(hwnd(hwndValue), null).toLong()

    fun focusedWindowOfThread(threadId: Long): Long {
        if (threadId == 0L) return 0L
        val info = WinUser.GUITHREADINFO()
        info.cbSize = info.size()
        if (!User32.INSTANCE.GetGUIThreadInfo(threadId.toInt(), info)) return 0L
        val focus = info.hwndFocus ?: return 0L
        return raw(focus)
    }

    /** Windows Terminal 中真正接收键盘/TSF 输入的 CoreInput 子窗口。 */
    fun findInputSite(wtHwnd: Long): Long? {
        if (!isWindow(wtHwnd)) return null
        val wt = hwnd(wtHwnd)
        val ownerPid = pidOf(wt)
        var result: Long = 0L
        val callback = object : WinUser.WNDENUMPROC {
            override fun callback(hwnd: WinDef.HWND?, data: Pointer?): Boolean {
                if (hwnd != null && result == 0L) {
                    if (className(hwnd) == "Windows.UI.Input.InputSite.WindowClass" && pidOf(hwnd) == ownerPid) {
                        result = raw(hwnd)
                    }
                }
                return true
            }
        }
        User32.INSTANCE.EnumChildWindows(wt, callback, null)
        return if (result != 0L) result else null
    }

    private fun attachInputQueue(fromThread: Long, toThread: Long, attach: Boolean): Boolean {
        if (fromThread == 0L || toThread == 0L) return false
        return User32.INSTANCE.AttachThreadInput(
            WinDef.DWORD(fromThread),
            WinDef.DWORD(toThread),
            attach,
        )
    }

    /**
     * 在后台线程调用。做两件事：
     * 1) 若前台是 0 / IDEA / 已嵌入的 WT，则把 IDEA 顶层窗口恢复为前台；
     * 2) 将 IDEA UI 线程与 WT InputSite 线程的输入队列持久挂接，聚焦 InputSite，
     *    然后只解除调用线程自身的临时挂接。
     *
     * 该状态是微软拼音等 TSF 输入法在嵌入窗口内正常工作的必要条件，已用独立探针验证：
     * 仅 SetFocus(WT) 只能输入 ASCII，TSF 不会激活；持久挂接后候选框与中文上屏正常。
     */
    fun attachFocusBridge(
        rootHwnd: Long,
        wtHwnd: Long,
        hostHwnd: Long,
        inputHwnd: Long,
        alreadyAttached: Boolean,
    ): FocusBridgeResult {
        if (!isWindow(rootHwnd) || !isWindow(wtHwnd) || !isWindow(inputHwnd)) {
            return FocusBridgeResult(false, 0L, 0L, false, false)
        }
        val root = hwnd(rootHwnd)
        val site = hwnd(inputHwnd)
        val currentThread = Kernel32.INSTANCE.GetCurrentThreadId().toLong()
        val ideaThread = threadIdOfWindow(rootHwnd)
        val inputThread = threadIdOfWindow(inputHwnd)

        // 阶段 1：必要时把 IDEA 顶层窗口恢复为前台。若真正的前台是其他应用，则不抢焦点。
        val foregroundBefore = foregroundWindow()
        if (foregroundBefore != rootHwnd) {
            val allowed = foregroundBefore == 0L || foregroundBefore == wtHwnd || foregroundBefore == hostHwnd ||
                isDescendantOf(foregroundBefore, rootHwnd)
            if (!allowed) {
                return FocusBridgeResult(false, ideaThread, inputThread, false, false)
            }
            val fgThread = if (foregroundBefore != 0L) threadIdOfWindow(foregroundBefore) else 0L
            val attachedFg = attachInputQueue(currentThread, fgThread, true)
            val attachedRoot = attachInputQueue(currentThread, ideaThread, true)
            try {
                User32.INSTANCE.BringWindowToTop(root)
                User32.INSTANCE.SetForegroundWindow(root)
            } finally {
                if (attachedRoot) attachInputQueue(currentThread, ideaThread, false)
                if (attachedFg) attachInputQueue(currentThread, fgThread, false)
            }
            try {
                Thread.sleep(50)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        // 阶段 2：持久挂接 ideaThread <-> inputThread，聚焦 InputSite，再断开调用线程。
        val attachedCallerToIdea = attachInputQueue(currentThread, ideaThread, true)
        val queuesAttached = alreadyAttached || attachInputQueue(ideaThread, inputThread, true)
        try {
            User32.INSTANCE.SetFocus(site)
        } finally {
            if (attachedCallerToIdea) attachInputQueue(currentThread, ideaThread, false)
        }
        try {
            Thread.sleep(120)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        val foregroundAfter = foregroundWindow()
        val foregroundOk = foregroundAfter == rootHwnd || foregroundAfter == wtHwnd
        val inputFocused = focusedWindowOfThread(inputThread) == inputHwnd
        return FocusBridgeResult(queuesAttached && inputFocused, ideaThread, inputThread, foregroundOk, inputFocused)
    }

    fun detachFocusBridge(ideaThread: Long, inputThread: Long): Boolean {
        if (attachInputQueue(ideaThread, inputThread, false)) return true
        // 少数情况下直接解除会失败：先让当前线程并入 idea 输入队列，再解除并恢复。
        val currentThread = Kernel32.INSTANCE.GetCurrentThreadId().toLong()
        val attached = attachInputQueue(currentThread, ideaThread, true)
        val detached = attachInputQueue(ideaThread, inputThread, false)
        if (attached) attachInputQueue(currentThread, ideaThread, false)
        return detached
    }

    fun isInputSiteFocused(inputHwnd: Long): Boolean =
        inputHwnd != 0L && focusedWindowOfThread(threadIdOfWindow(inputHwnd)) == inputHwnd

    /**
     * 在 IDEA UI 线程（EDT）上调用：AttachThreadInput(false) 后如果 IDEA 线程的键盘焦点被清空，
     * 把焦点恢复到原先属于 IDEA 自己的窗口（编辑器/对话框），避免编辑器无法输入。
     */
    fun restoreFocusIfLost(threadId: Long, focusHwnd: Long): Boolean {
        if (threadId == 0L || !isWindow(focusHwnd)) return false
        if (threadIdOfWindow(focusHwnd) != threadId) return false
        if (focusedWindowOfThread(threadId) != 0L) return false
        val root = rootAncestor(focusHwnd) ?: return false
        val foreground = foregroundWindow()
        if (foreground != 0L && foreground != root) return false
        return try {
            User32.INSTANCE.SetFocus(hwnd(focusHwnd)) != null
        } catch (_: Throwable) {
            false
        }
    }

    /** 桌面上的顶层窗口 + 所有后代窗口中，属于指定进程的 CASCADIA 窗口数量（用于安全清理判断）。 */
    fun countTerminalWindowsForPid(pid: Int): Int {
        var count = 0
        val childCallback = object : WinUser.WNDENUMPROC {
            override fun callback(hwnd: WinDef.HWND?, data: Pointer?): Boolean {
                if (hwnd != null && pidOf(hwnd) == pid && className(hwnd) == WT_WINDOW_CLASS) count++
                return true
            }
        }
        val topCallback = object : WinUser.WNDENUMPROC {
            override fun callback(hwnd: WinDef.HWND?, data: Pointer?): Boolean {
                if (hwnd != null) {
                    if (pidOf(hwnd) == pid && className(hwnd) == WT_WINDOW_CLASS) count++
                    // 嵌入后的 WT 窗口是其他进程顶层窗口（IDEA 主窗口）的子窗口，因此必须检查每个顶层窗口的子树。
                    User32.INSTANCE.EnumChildWindows(hwnd, childCallback, null)
                }
                return true
            }
        }
        User32.INSTANCE.EnumWindows(topCallback, null)
        return count
    }

    /** 当 IDEA 主窗口位于前台时，把键盘焦点交给已嵌入的终端子窗口。 */
    fun focusChildIfHostRootIsForeground(hostHwnd: Long, wtHwnd: Long): Boolean {
        if (!isWindow(hostHwnd) || !isWindow(wtHwnd)) return false
        val foreground = User32.INSTANCE.GetForegroundWindow() ?: return false
        val root = User32.INSTANCE.GetAncestor(hwnd(hostHwnd), GA_ROOT) ?: return false
        if (raw(foreground) != raw(root)) return false
        val wt = hwnd(wtHwnd)
        val wtThread = User32.INSTANCE.GetWindowThreadProcessId(wt, null).toLong()
        val currentThread = Kernel32.INSTANCE.GetCurrentThreadId().toLong()
        val attached = User32.INSTANCE.AttachThreadInput(
            WinDef.DWORD(currentThread),
            WinDef.DWORD(wtThread),
            true,
        )
        try {
            User32.INSTANCE.SetFocus(wt)
            return true
        } finally {
            if (attached) {
                User32.INSTANCE.AttachThreadInput(
                    WinDef.DWORD(currentThread),
                    WinDef.DWORD(wtThread),
                    false,
                )
            }
        }
    }

    /** 向 Windows Terminal 补发 WM_ACTIVATE：WT 借此调用 ShowCursor(TRUE) 解除“输入时隐藏鼠标指针”。 */
    fun postWindowActivated(wtHwnd: Long): Boolean {
        if (!isWindow(wtHwnd)) return false
        User32.INSTANCE.PostMessage(
            hwnd(wtHwnd),
            WinUserFlags.WM_ACTIVATE,
            WinDef.WPARAM(WinUserFlags.WA_ACTIVE.toLong()),
            WinDef.LPARAM(0),
        )
        return true
    }

    /** 只投递 WM_CLOSE，不阻塞调用线程。 */
    fun postClose(hwndValue: Long): Boolean {
        if (!isWindow(hwndValue)) return false
        User32.INSTANCE.PostMessage(hwnd(hwndValue), WinUserFlags.WM_CLOSE, WinDef.WPARAM(0), WinDef.LPARAM(0))
        return true
    }

    /** 仅用于日志/诊断。 */
    fun styleOf(hwndValue: Long): Long =
        if (isWindow(hwndValue)) User32.INSTANCE.GetWindowLongPtr(hwnd(hwndValue), GWL_STYLE).toLong() else 0L
}

/** 使用显式常量，避免不同 JNA 版本中 WinUser 常量符号/可见性差异。 */
private object WinUserFlags {
    const val WM_ACTIVATE = 0x0006
    const val WA_ACTIVE = 1
    const val WM_CLOSE = 0x0010
    const val SWP_NOSIZE = 0x0001
    const val SWP_NOMOVE = 0x0002
    const val SWP_NOZORDER = 0x0004
    const val SWP_NOACTIVATE = 0x0010
    const val SWP_FRAMECHANGED = 0x0020
    const val SWP_SHOWWINDOW = 0x0040
    const val SWP_NOOWNERZORDER = 0x0200

    const val SWP_RESIZE_FLAGS = SWP_NOACTIVATE or SWP_NOOWNERZORDER or
        SWP_FRAMECHANGED or SWP_SHOWWINDOW
}
