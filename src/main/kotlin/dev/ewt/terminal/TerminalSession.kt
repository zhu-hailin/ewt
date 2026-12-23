package dev.ewt.terminal

import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.logger
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import dev.ewt.terminal.win32.Win32
import java.awt.KeyboardFocusManager
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class SessionKind(val displayName: String, val agentCommand: String?) {
    POWERSHELL("PowerShell", null),
    CODEX("Codex", "codex"),
    CLAUDE("Claude", "claude"),
    OPENCODE("OpenCode", "opencode"),
}

/**
 * 记录由本插件启动的 WindowsTerminal.exe 进程 PID。
 *
 * Windows Terminal 是单实例应用：无论用户是否已经打开别的 WT 窗口，还是插件自己打开了多个嵌入会话，
 * 所有窗口通常都在同一个 WindowsTerminal.exe 进程里。因此不能按会话判断“进程是否归我所有”，
 * 必须在插件级别记录哪些 PID 是插件首次启动的，并且只在“该 PID 已无任何 WT 窗口（包括嵌入子窗口）”时
 * 才清理进程，否则绝不影响用户自行打开的窗口。
 */
private object TerminalProcessRegistry {
    private val ownedPids: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    fun markOwned(pid: Int) {
        if (pid != 0) ownedPids.add(pid)
    }

    fun isOwned(pid: Int): Boolean = pid in ownedPids

    fun forget(pid: Int) {
        ownedPids.remove(pid)
    }
}

/**
 * 一个终端会话对应一个独立的 Windows Terminal 窗口（通过 -w 唯一名称创建），
 * 并被嵌入到所属的 AWT Canvas 中。
 *
 * 线程模型：
 * - 公开方法可从 EDT / WinEvent 监听线程调用，只做标记和提交任务；
 * - 所有启动、识别、SetParent、SetWindowPos、输入队列挂接、关闭等待都在单线程后台执行器上完成。
 */
class TerminalSession(
    val kind: SessionKind,
    val workingDirectory: String,
    private val onError: (String) -> Unit,
) : Disposable {
    private val log = logger<TerminalSession>()
    internal var fileSync: TerminalFileSync? = null
    private val executorThread = AtomicReference<Thread?>(null)
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EWT-${kind.name.lowercase()}-${id.take(8)}").apply {
            isDaemon = true
            executorThread.set(this)
        }
    }

    val id: String = UUID.randomUUID().toString()

    val isClosed: Boolean get() = closed

    @Volatile
    private var closed = false
    private val started = AtomicBoolean(false)

    @Volatile
    private var hostHwnd: Long = 0L

    @Volatile
    private var windowHwnd: Long = 0L

    @Volatile
    private var windowPid: Int = 0

    @Volatile
    private var titleToken: String = ""

    @Volatile
    private var embedded = false

    /** 当前是否在可见宿主中处于激活状态（右侧栏标签切换时只有 active 会话可见）。 */
    @Volatile
    private var active = false

    /** 是否临时停放在隐藏中转窗口中，等待新的宿主 Canvas。 */
    @Volatile
    private var parked = false

    // 仅由会话线程改变。TSF 挂接与当前键盘焦点是两种独立状态。
    @Volatile
    private var bridge: Win32.InputBridge? = null
    private val focusVersion = AtomicLong()

    private val resizeVersion = AtomicLong(0)
    private val resizeScheduled = AtomicBoolean(false)
    private var appliedResizeVersion = 0L

    /** 串行化对同一 WT 子窗口的原生 SetParent/SetWindowPos/ShowWindow 操作（EDT 同步贴合 vs 后台重挂）。 */
    private val nativeLock = Any()

    /**
     * 设置/切换原生宿主 Canvas（EDT）。第一次设置会启动终端；之后宿主变化（Canvas peer 重建、
     * 会话从右侧栏移动到编辑器标签或反向移动）会把同一个 WT 窗口重新 SetParent 到新宿主，保留会话内容。
     */
    fun setHost(hwnd: Long) {
        if (closed || hwnd == 0L) return
        val previous = hostHwnd
        if (hwnd == previous && started.get() && !parked) return
        focusVersion.incrementAndGet()
        hostHwnd = hwnd
        parked = false
        if (started.compareAndSet(false, true)) {
            submit("start") { startAndEmbed() }
        } else {
            submit("reattach") { reattachIfNeeded() }
        }
    }

    /**
     * 同步把已嵌入的 WT 窗口改挂到 [hwnd]（另一个 Canvas 或隐藏中转窗口），
     * 供宿主 Canvas peer 即将销毁、或会话从编辑器标签停靠回右侧栏时在 EDT 上调用：
     * 必须等 WT 子窗口真正离开旧父 HWND 后，旧 Canvas 才能被销毁，否则子窗口会被连带销毁。
     */
    fun rehostNow(hwnd: Long, park: Boolean = false) {
        if (closed || hwnd == 0L) return
        focusVersion.incrementAndGet()
        hostHwnd = hwnd
        parked = park
        val wt = windowHwnd
        if (!embedded || wt == 0L) return
        val task = Runnable {
            if (closed) return@Runnable
            synchronized(nativeLock) {
                val w = windowHwnd
                if (w == 0L || !Win32.isExpectedTerminalWindow(w, windowPid, titleToken)) return@Runnable
                try {
                    if (park) {
                        Win32.parkChild(w)
                    } else {
                        Win32.embedInHost(w, hwnd)
                        if (!active) Win32.hideChild(w)
                    }
                } catch (t: Throwable) {
                    log.warn("EWT rehost failed: hwnd=0x${java.lang.Long.toHexString(hwnd)}, park=$park", t)
                }
            }
        }
        if (Thread.currentThread() === executorThread.get()) {
            task.run()
            return
        }
        val latch = CountDownLatch(1)
        try {
            executor.execute {
                try {
                    task.run()
                } finally {
                    latch.countDown()
                }
            }
            latch.await(800, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** 把本会话的 WT 窗口隐藏并停放到隐藏中转窗口（若当前正由 [hwnd] 承载）。 */
    fun parkIfHostedBy(hwnd: Long) {
        if (closed || hwnd == 0L || hostHwnd != hwnd) return
        val parkHwnd = Win32.parkingWindow()
        if (parkHwnd == 0L) return
        rehostNow(parkHwnd, park = true)
    }

    /** 无条件停放到隐藏中转窗口，等待新的宿主 Canvas（addNotify 回调）再重新挂接。 */
    fun parkNow() {
        if (closed) return
        val parkHwnd = Win32.parkingWindow()
        if (parkHwnd == 0L) return
        rehostNow(parkHwnd, park = true)
    }

    /**
     * 立即把 WT 子窗口同步为宿主当前客户区大小并显示（在调用线程直接 SetWindowPos，不经过后台队列）。
     * 返回是否已同步（未嵌入/未激活/已停放时返回 false，交给后台流程）。
     * 这样在拖动窗口/分隔条/标签切换时，WT 子窗口在同一轮 EDT 内贴合宿主，不再落后于宿主 Canvas 造成露边和拖影。
     */
    fun syncSizeNow(): Boolean {
        if (closed || !embedded || !active || parked) return false
        synchronized(nativeLock) {
            if (closed || !embedded || !active || parked) return false
            val wt = windowHwnd
            val host = hostHwnd
            if (wt == 0L || host == 0L) return false
            if (!Win32.isExpectedTerminalWindow(wt, windowPid, titleToken)) return false
            val size = Win32.getClientSize(host) ?: return false
            if (!Win32.resizeChild(wt, size.width, size.height)) {
                log.warn("EWT resizeChild failed: hwnd=0x${java.lang.Long.toHexString(wt)} size=${size.width}x${size.height}")
                return false
            }
            return true
        }
    }

    /** 在所属宿主中显示并激活（右侧栏切换标签或进入编辑器标签时调用，EDT）。 */
    fun activate(requestFocus: Boolean = true) {
        if (closed) return
        active = true
        // 先在 EDT 上同步显示并贴合宿主尺寸，避免等待后台队列造成拖影/空边；焦点桥接仍在后台执行。
        syncSizeNow()
        submit("activate") { applyActiveState() }
        if (requestFocus) requestFocusFromHost()
    }

    /** 在共享宿主中隐藏（切换到其他右侧栏标签，或会话移入编辑器标签前调用，EDT）。 */
    fun deactivate() {
        if (closed) return
        focusVersion.incrementAndGet()
        active = false
        // 同步隐藏，避免切走瞬间旧终端还停留一帧。
        synchronized(nativeLock) {
            if (embedded) {
                val wt = windowHwnd
                if (wt != 0L && Win32.isExpectedTerminalWindow(wt, windowPid, titleToken)) {
                    Win32.hideChild(wt)
                }
            }
        }
        submit("deactivate") { applyInactiveState() }
    }

    /** 组件尺寸或可见性变化时调用（EDT）。 */
    fun requestResize() {
        if (closed || !active) return
        // 同步贴合优先；未嵌入等无法同步的情况再交给后台版本号兜底。
        if (syncSizeNow()) return
        resizeVersion.incrementAndGet()
        scheduleResizeDrain()
    }

    private fun applyActiveState() {
        if (closed || !active || !embedded || parked) return
        val wt = windowHwnd
        val host = hostHwnd
        if (wt == 0L || host == 0L || !Win32.isExpectedTerminalWindow(wt, windowPid, titleToken)) return
        // 显示并提升到共享 Canvas 子窗口的最上层，同时同步物理像素尺寸。
        resizeVersion.incrementAndGet()
        drainResizes()
    }

    internal fun cursorThread(foreground: Long): Long {
        val wt = windowHwnd
        if (closed || foreground == 0L || !embedded) return 0L
        if (foreground != wt && Win32.rootAncestor(hostHwnd) != foreground) return 0L
        if (bridge == null && !isAliveForInput) return 0L
        if (!Win32.isExpectedTerminalWindow(wt, windowPid, titleToken)) return 0L
        return Win32.threadIdOfWindow(wt)
    }

    private fun applyInactiveState() {
        if (closed || active) return
        synchronized(nativeLock) {
            val wt = windowHwnd
            if (wt != 0L && embedded && Win32.isExpectedTerminalWindow(wt, windowPid, titleToken)) {
                Win32.hideChild(wt)
            }
        }
    }

    // IDEA 编辑器是轻量级组件，原生键盘目标是所属 AWT 顶层窗口。
    internal fun onIdeaPress(root: Long, ownsFocus: Boolean) {
        if (closed || Win32.rootAncestor(hostHwnd) != root) return
        fileSync?.leave(this)
        val version = focusVersion.incrementAndGet()
        if (!ownsFocus) return
        val wt = windowHwnd
        submit("idea-press") {
            fun current() = !closed && version == focusVersion.get() && windowHwnd == wt &&
                Win32.foregroundWindow() == root && Win32.rootAncestor(wt) == root &&
                Win32.isDescendantOf(Win32.foregroundFocus(), wt)
            if (!current() || !Win32.isExpectedTerminalWindow(wt, windowPid, titleToken)) return@submit
            val ok = Win32.focusOnQueue(Win32.threadIdOfWindow(root), root, ::current)
            if (!ok && current()) log.warn("EWT failed to return keyboard focus to IDEA: wt=$wt root=$root")
        }
    }

    // 跨进程点击直接交给当前 InputSite。不要先让 Canvas 抢焦点，也不等待 AWT 回调。
    internal fun onNativePress(serial: Long) {
        val version = focusVersion.incrementAndGet()
        val wt = windowHwnd
        val host = hostHwnd
        val before = Win32.foregroundFocus()
        val started = System.nanoTime()
        submit("native-press") {
            fun current() = serial == TerminalFocusWatcher.pressSerial && version == focusVersion.get() &&
                host == hostHwnd && wt == windowHwnd && isAliveForInput &&
                System.nanoTime() - started < 250_000_000L
            if (!current()) return@submit
            val ok = repairTerminalFocus {
                val focus = Win32.foregroundFocus()
                current() && (focus == before || focus == host || Win32.isDescendantOf(focus, wt) ||
                    ((focus == 0L || focus == Win32.rootAncestor(host)) && Win32.isDescendantOf(Win32.windowAtPointer(), wt)))
            }
            if (!ok && current()) {
                log.info("EWT native click focus failed: wt=$wt host=$host before=$before " +
                    "after=${Win32.foregroundFocus()} foreground=${Win32.foregroundWindow()} attached=${bridge != null}")
            }
        }
    }

    /** 选中标签或宿主取得焦点时才允许主动聚焦。后台任务排队期间用户可能已经离开。 */
    fun requestFocusFromHost() {
        if (closed) return
        val version = focusVersion.incrementAndGet()
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        val before = Win32.foregroundFocus()
        submit("focus") {
            repairTerminalFocus {
                val current = Win32.foregroundFocus()
                version == focusVersion.get() &&
                    owner === KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner &&
                    (current == before || Win32.isDescendantOf(current, windowHwnd))
            }
        }
    }

    fun requestFocusRepair() {
        if (closed) return
        val version = focusVersion.get()
        submit("focus-repair") {
            repairTerminalFocus { version == focusVersion.get() && Win32.isDescendantOf(Win32.foregroundFocus(), windowHwnd) }
        }
    }

    private fun scheduleResizeDrain() {
        if (closed || !resizeScheduled.compareAndSet(false, true)) return
        try {
            executor.execute { drainResizes() }
        } catch (e: RejectedExecutionException) {
            resizeScheduled.set(false)
        }
    }

    private fun drainResizes() {
        try {
            while (!closed) {
                val target = resizeVersion.get()
                if (target == appliedResizeVersion) break
                val wt = windowHwnd
                val host = hostHwnd
                if (wt != 0L && host != 0L && embedded && active && !parked) {
                    synchronized(nativeLock) {
                        if (!closed && active && !parked && embedded && windowHwnd == wt && hostHwnd == host &&
                            Win32.isExpectedTerminalWindow(wt, windowPid, titleToken)
                        ) {
                            val size = Win32.getClientSize(host)
                            if (size != null) {
                                if (!Win32.resizeChild(wt, size.width, size.height)) {
                                    log.warn("EWT resizeChild failed: hwnd=0x${java.lang.Long.toHexString(wt)} size=${size.width}x${size.height}")
                                }
                            }
                        }
                    }
                }
                // 即使当前未激活/已停放也记录已处理版本，避免激活状态切换时 finally 反复重排造成空转。
                appliedResizeVersion = target
            }
        } finally {
            resizeScheduled.set(false)
            if (!closed && active && resizeVersion.get() != appliedResizeVersion) {
                scheduleResizeDrain()
            }
        }
    }

    private fun submit(what: String, block: () -> Unit) {
        try {
            executor.execute {
                if (!closed) {
                    try {
                        block()
                    } catch (t: Throwable) {
                        handleFailure("$what 失败", t)
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            // 会话已经关闭。
        }
    }

    private fun startAndEmbed() {
        if (closed) return
        val wtExe = locateWindowsTerminal()
        val beforeHwnds = Win32.listTerminalWindows().mapTo(HashSet()) { it.hwnd }
        val beforePids = runningTerminalPids()

        val token = "ewt-${UUID.randomUUID()}"
        titleToken = token
        val args = buildArguments(token)

        log.info("EWT launching: kind=$kind, cwd=$workingDirectory, wt=$wtExe, args=$args")
        Win32.launchWindowsTerminalHidden(wtExe, args)

        val found = Win32.findNewTerminalWindow(
            beforeHwnds = beforeHwnds,
            titleToken = token,
            timeoutMillis = LAUNCH_TIMEOUT_MS,
            cancelled = { false },
        )
        if (found == null) {
            if (!closed) {
                throw Win32.Win32Exception("在 ${LAUNCH_TIMEOUT_MS}ms 内未找到本次创建的 Windows Terminal 窗口（标题令牌未匹配）")
            }
            return
        }

        // 再次核对唯一标识，绝不操作其他 Windows Terminal 窗口。
        if (!Win32.isExpectedTerminalWindow(found.hwnd, found.pid, token)) {
            throw Win32.Win32Exception("识别到的 Windows Terminal 窗口校验失败，已放弃嵌入")
        }

        windowHwnd = found.hwnd
        windowPid = found.pid
        if (found.pid !in beforePids) {
            TerminalProcessRegistry.markOwned(found.pid)
        }
        log.info(
            "EWT identified window: hwnd=0x${java.lang.Long.toHexString(found.hwnd)}, pid=${found.pid}, " +
                "ownedByPlugin=${TerminalProcessRegistry.isOwned(found.pid)}, class=${found.className}, title=$token, visible=${found.visible}"
        )

        // 等 Windows Terminal 的 XAML 内容完成初始化，避免在窗口刚创建时立即重设父窗口。
        sleepQuietly(INITIALIZE_DELAY_MS)
        if (closed) {
            closeWindowAndCleanup()
            return
        }

        val host = hostHwnd
        if (host == 0L) throw Win32.Win32Exception("宿主 Canvas 句柄为空")
        synchronized(nativeLock) {
            Win32.embedInHost(found.hwnd, host)
            embedded = true
        }
        log.info("EWT embedded: wt=0x${java.lang.Long.toHexString(found.hwnd)} -> host=0x${java.lang.Long.toHexString(host)}")
        TerminalCursorGuard.register(this)

        // 注册焦点监听后再做首次焦点桥接；后续用户点击 / 切回终端由 WinEvent 事件驱动。
        TerminalFocusWatcher.register(found.hwnd, this)

        // 如果启动期间宿主 Canvas 已改变，重新挂接；否则按当前激活状态显示或隐藏。
        if (hostHwnd != host) {
            reattachIfNeeded()
        } else if (parked) {
            synchronized(nativeLock) { Win32.parkChild(found.hwnd) }
        } else if (active) {
            applyActiveState()
        } else {
            synchronized(nativeLock) { Win32.hideChild(found.hwnd) }
        }

        log.info("EWT session ready: id=$id, active=$active, host=0x${java.lang.Long.toHexString(host)}")
    }

    private fun reattachIfNeeded() {
        if (closed || !embedded) return
        val wt = windowHwnd
        val host = hostHwnd
        if (wt == 0L || host == 0L || !Win32.isExpectedTerminalWindow(wt, windowPid, titleToken)) return
        synchronized(nativeLock) {
            if (closed || !embedded) return
            val latestHost = hostHwnd
            if (latestHost == 0L) return
            if (parked || latestHost == Win32.parkingWindow()) {
                Win32.parkChild(wt)
                return
            }
            Win32.embedInHost(wt, latestHost)
            if (!active) {
                Win32.hideChild(wt)
            }
        }
        if (active) {
            applyActiveState()
        }
    }

    /** 当前是否存活、已嵌入并处于激活可见状态，可作为输入投递目标。 */
    val isAliveForInput: Boolean
        get() = !closed && embedded && active && !parked

    /**
     * 供智能体提示词投递使用：在会话后台线程确认目标窗口可见并聚焦到 WT InputSite。
     * 返回是否已确认「IDEA 在根窗口前台 + InputSite 已聚焦」；可由后台线程调用并等待结果。
     */
    fun ensureInputFocusForSend(timeoutMs: Long = 1800L, press: Long = TerminalFocusWatcher.pressSerial): Boolean {
        // 弹窗关闭、宿主激活和原生焦点变更并非同时完成。仅在投递线程等待，不阻塞 EDT 或会话队列。
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        fun pending() = !closed && press == TerminalFocusWatcher.pressSerial && System.nanoTime() < deadline
        try {
            while (pending()) {
                val root = Win32.rootAncestor(hostHwnd)
                val foreground = Win32.foregroundWindow()
                if (isAliveForInput && root != null && (foreground == root || foreground == windowHwnd) &&
                    Win32.visible(windowHwnd) && Win32.parentOf(windowHwnd) == hostHwnd) break
                Thread.sleep(30)
            }
            if (!pending()) return false
            val latch = CountDownLatch(1)
            val version = focusVersion.get()
            val before = Win32.foregroundFocus()
            executor.execute {
                try {
                    if (pending() && !hasInputFocus()) repairTerminalFocus {
                        val focus = Win32.foregroundFocus()
                        pending() && version == focusVersion.get() &&
                            (focus == before || focus == hostHwnd || Win32.isDescendantOf(focus, windowHwnd))
                    }
                } catch (t: Throwable) {
                    log.warn("EWT focus for send failed", t)
                } finally {
                    latch.countDown()
                }
            }
            if (!latch.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) return false
            // 等待已提交的焦点请求生效，绝不循环 SetFocus。
            while (pending()) {
                if (hasInputFocus()) return true
                if (version != focusVersion.get()) break
                Thread.sleep(30)
            }
            log.info("EWT input not ready: wt=$windowHwnd root=${Win32.rootAncestor(hostHwnd)} " +
                "foreground=${Win32.foregroundWindow()} focus=${Win32.foregroundFocus()} site=${Win32.findInputSite(windowHwnd)}")
            return false
        } catch (_: RejectedExecutionException) {
            return false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
    }

    /**
     * 仅在后台会话线程执行。把 IDEA UI 线程与 WT InputSite 线程的输入队列挂接并聚焦 InputSite，
     * 使 TSF 输入法（微软拼音等）和普通键盘输入在跨进程嵌入的终端中正常工作。
     *
     * @return 当前是否已确认 IDEA 根窗口在前台、WT InputSite 已获得键盘焦点。
     */
    private fun repairTerminalFocus(wanted: () -> Boolean): Boolean {
        val wt = windowHwnd
        val host = hostHwnd
        if (!isAliveForInput || !Win32.isExpectedTerminalWindow(wt, windowPid, titleToken)) return false
        val root = Win32.rootAncestor(host) ?: return false
        val site = Win32.findInputSite(wt) ?: return false
        fun valid(): Boolean {
            if (!isAliveForInput || hostHwnd != host || Win32.parentOf(wt) != host || !Win32.visible(wt)) return false
            val foreground = Win32.foregroundWindow()
            return (foreground == root || foreground == wt) && wanted()
        }
        if (!valid()) return false
        val pair = Win32.InputBridge(Win32.threadIdOfWindow(root), Win32.threadIdOfWindow(site))
        if (bridge != pair) {
            releaseBridge()
            if (!valid()) return false
            if (!Win32.acquireBridge(pair)) {
                log.warn("EWT could not attach TSF bridge: $pair")
                return false
            }
            bridge = pair
            log.info("EWT TSF bridge attached: $pair")
        }
        val focused = Win32.foregroundFocus() == site || (valid() && Win32.focusOnQueue(pair.idea, site, ::valid))
        if (focused) fileSync?.enter(this)
        return focused
    }

    internal fun hasInputFocus(): Boolean {
        val wt = windowHwnd
        val foreground = Win32.foregroundWindow()
        return isAliveForInput && Win32.visible(wt) && Win32.parentOf(wt) == hostHwnd &&
            (foreground == Win32.rootAncestor(hostHwnd) || foreground == wt) &&
            Win32.isExpectedTerminalWindow(wt, windowPid, titleToken) &&
            Win32.findInputSite(wt) == Win32.foregroundFocus()
    }

    private fun releaseBridge() {
        val pair = bridge ?: return
        bridge = null
        if (!Win32.releaseBridge(pair)) log.debug("EWT TSF bridge already gone or detach failed: $pair")
    }

    private fun buildArguments(token: String): List<String> {
        val args = ArrayList<String>()
        args += "-f" // 焦点模式：隐藏 Windows Terminal 自己的标题栏、标签栏与工具栏
        args += "-w"
        args += token // 唯一窗口名：即使已有其他 Windows Terminal 窗口也强制新建，不复用用户窗口
        args += "new-tab"
        args += "--title"
        args += token // 唯一标题：配合 --suppressApplicationTitle 作为精确识别令牌
        args += "--suppressApplicationTitle"
        args += "-p"
        args += PROFILE_NAME
        args += "-d"
        args += workingDirectory
        val command = kind.agentCommand
        if (command != null) {
            // 三个智能体均使用终端版 CLI：codex / claude / opencode（在 PowerShell 7 中解析 PATH 里的命令）
            args += "pwsh.exe"
            args += "-NoLogo"
            args += "-NoExit"
            args += "-Command"
            args += command
        } else {
            // PowerShell：使用用户的 PowerShell 配置文件启动 pwsh 7
        }
        return args
    }

    private fun locateWindowsTerminal(): String {
        // JBR 25 的 Files.exists 无法访问 wt.exe 应用执行别名（0 字节重解析点），
        // 所以先读注册表 App Paths / 包仓库，得到 WindowsApps 中真实 wt.exe 的路径。
        findWindowsTerminalFromRegistry()?.let { path ->
            if (Files.isRegularFile(Path.of(path))) return path
        }
        // 兜底：完整别名路径即使 Files.exists=false 也可被 CreateProcessW 执行。
        val localAppData = System.getenv("LOCALAPPDATA")
        if (!localAppData.isNullOrBlank()) {
            return Path.of(localAppData, "Microsoft", "WindowsApps", "wt.exe").toString()
        }
        return "wt.exe"
    }

    private fun findWindowsTerminalFromRegistry(): String? {
        val appPaths = "Software\\Microsoft\\Windows\\CurrentVersion\\App Paths\\wt.exe"
        for (hive in listOf(WinReg.HKEY_CURRENT_USER, WinReg.HKEY_LOCAL_MACHINE)) {
            try {
                val value = Advapi32Util.registryGetStringValue(hive, appPaths, "")
                if (!value.isNullOrBlank()) return value
            } catch (_: Throwable) {
                // 尝试下一个位置
            }
        }
        val packageRepo = "Software\\Classes\\Local Settings\\Software\\Microsoft\\Windows\\CurrentVersion\\AppModel\\Repository\\Packages"
        try {
            for (subKey in Advapi32Util.registryGetKeys(WinReg.HKEY_CURRENT_USER, packageRepo)) {
                if (!subKey.startsWith("Microsoft.WindowsTerminal", ignoreCase = true)) continue
                val root = Advapi32Util.registryGetStringValue(
                    WinReg.HKEY_CURRENT_USER,
                    "$packageRepo\\$subKey",
                    "PackageRootFolder",
                )
                if (!root.isNullOrBlank()) {
                    val candidate = Path.of(root, "wt.exe").toString()
                    if (Files.isRegularFile(Path.of(candidate))) return candidate
                }
            }
        } catch (_: Throwable) {
            // 使用别名兜底
        }
        return null
    }

    private fun handleFailure(prefix: String, t: Throwable) {
        if (closed) return
        val detail = "$prefix：${t.message ?: t.javaClass.simpleName}"
        log.warn("EWT $detail", t)
        // 嵌入失败时清理本次启动的窗口/进程，避免留下孤立窗口。
        try {
            closeWindowAndCleanup()
        } catch (cleanupError: Throwable) {
            log.warn("EWT cleanup after failure failed", cleanupError)
        }
        onError(detail)
    }

    /** 可从 EDT 调用。幂等。 */
    override fun dispose() {
        close()
    }

    fun close() {
        if (closed) return
        focusVersion.incrementAndGet()
        closed = true
        fileSync?.leave(this)
        TerminalCursorGuard.unregister(this)
        val wt = windowHwnd
        if (wt != 0L) TerminalFocusWatcher.unregister(wt)
        // 由会话线程按顺序释放挂接、关闭窗口，避免窗口先被销毁后线程 ID 被复用。
        try {
            executor.execute { closeWindowAndCleanup() }
        } catch (e: RejectedExecutionException) {
            // 执行器已经结束。
        }
    }

    private fun closeWindowAndCleanup() {
        try {
            val wt = windowHwnd
            if (wt != 0L) TerminalFocusWatcher.unregister(wt)
            TerminalCursorGuard.unregister(this)
            releaseBridge()

            if (wt != 0L && Win32.isExpectedTerminalWindow(wt, windowPid, titleToken)) {
                Win32.postClose(wt)
                val deadline = System.nanoTime() + CLOSE_WAIT_MS * 1_000_000L
                while (System.nanoTime() < deadline && Win32.isWindow(wt)) {
                    sleepQuietly(25L)
                }
                if (Win32.isWindow(wt)) {
                    log.warn("EWT window still alive after WM_CLOSE: hwnd=0x${java.lang.Long.toHexString(wt)}")
                }
            }

            val pid = windowPid
            if (pid != 0 && TerminalProcessRegistry.isOwned(pid)) {
                // 给 WindowsTerminal.exe 一点时间在最后一个窗口关闭后自行退出。
                val exitDeadline = System.nanoTime() + PROCESS_EXIT_WAIT_MS * 1_000_000L
                while (System.nanoTime() < exitDeadline && isProcessAlive(pid)) {
                    sleepQuietly(40L)
                }
                if (!isProcessAlive(pid)) {
                    TerminalProcessRegistry.forget(pid)
                } else {
                    // 必须统计该 PID 的所有 CASCADIA 窗口：包括桌面顶层窗口和其他进程窗口内的嵌入子窗口。
                    val remainingWindows = Win32.countTerminalWindowsForPid(pid)
                    if (remainingWindows == 0) {
                        // 该进程由插件启动，且当前已无任何 WT 窗口（含用户窗口或其他嵌入会话），可以安全结束。
                        log.info("EWT stopping headless WindowsTerminal process owned by plugin: pid=$pid")
                        val handle = ProcessHandle.of(pid.toLong())
                        if (handle.isPresent) {
                            handle.get().destroy()
                            val killDeadline = System.nanoTime() + 500_000_000L
                            while (System.nanoTime() < killDeadline && handle.get().isAlive) {
                                sleepQuietly(25L)
                            }
                            if (handle.get().isAlive) handle.get().destroyForcibly()
                        }
                        if (!isProcessAlive(pid)) TerminalProcessRegistry.forget(pid)
                    } else {
                        log.info("EWT leaving WindowsTerminal process alive: pid=$pid still has $remainingWindows WT window(s)")
                    }
                }
            }
        } finally {
            executor.shutdown()
        }
    }

    private fun runningTerminalPids(): Set<Int> {
        return try {
            ProcessHandle.allProcesses().use { stream ->
                stream
                    .filter { handle ->
                        handle.info().command().map { it.endsWith("WindowsTerminal.exe", ignoreCase = true) }.orElse(false)
                    }
                    .map { it.pid().toInt() }
                    .toList()
                    .toSet()
            }
        } catch (_: Throwable) {
            emptySet()
        }
    }

    private fun isProcessAlive(pid: Int): Boolean =
        ProcessHandle.of(pid.toLong()).map { it.isAlive }.orElse(false)

    private fun sleepQuietly(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        private const val PROFILE_NAME = "PowerShell"
        private const val LAUNCH_TIMEOUT_MS = 15_000L
        private const val INITIALIZE_DELAY_MS = 800L
        private const val CLOSE_WAIT_MS = 2_000L
        private const val PROCESS_EXIT_WAIT_MS = 1_500L
    }
}
