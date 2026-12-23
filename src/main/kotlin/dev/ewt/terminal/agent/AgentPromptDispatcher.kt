package dev.ewt.terminal.agent

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import dev.ewt.terminal.TerminalSession
import dev.ewt.terminal.win32.Win32Input
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * 智能体提示词投递器（全局单线程队列）：
 *
 * 1. 等待目标会话切换/布局生效；
 * 2. 通过 [TerminalSession.ensureInputFocusForSend] 复用焦点桥接聚焦 WT InputSite；
 * 3. 保存剪贴板 → 写入提示词 → 发送 Ctrl+V（只填入，不自动回车）→ 按序列号校验后恢复剪贴板；
 * 4. 用非模态通知告知结果；失败时把提示词留在剪贴板中并提示用户手动粘贴。
 *
 * 提示词内容不写入日志，只记录任务类型、目标智能体与字符数。
 */
object AgentPromptDispatcher {
    private val log = logger<AgentPromptDispatcher>()

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EWT-Agent-Dispatch").apply { isDaemon = true }
    }

    private const val NOTIFY_GROUP = "EWT Agent"
    private const val REVEAL_SETTLE_MS = 320L
    private const val FOCUS_TIMEOUT_MS = 1800L
    private const val PASTE_SETTLE_MS = 700L

    fun submit(project: Project, target: TerminalSession, prompt: String, task: AgentTask, revealed: Boolean) {
        try {
            executor.execute {
                try {
                    deliver(project, target, prompt, task, revealed)
                } catch (t: Throwable) {
                    log.warn("EWT agent dispatch failed: task=$task", t)
                    notifyUser(
                        project,
                        "发送失败",
                        "把上下文填入智能体终端时发生错误：${t.message ?: t.javaClass.simpleName}",
                        NotificationType.ERROR,
                    )
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    /** 没有可用智能体会话时的回退：把完整提示词复制到剪贴板并提示用户手动粘贴。 */
    fun submitCopyFallback(project: Project, prompt: String, reason: String) {
        try {
            executor.execute {
                try {
                    val copied = Win32Input.writeClipboardText(prompt)
                    if (copied) {
                        notifyUser(
                            project,
                            "没有可用的智能体会话",
                            "$reason。已将上下文提示词（${prompt.length} 字符）复制到剪贴板；请先新建 Codex / Claude / OpenCode 会话，再点击终端输入框按 Ctrl+V 粘贴（不会自动回车）。",
                            NotificationType.INFORMATION,
                        )
                        log.info("EWT agent prompt copied to clipboard (no agent session): chars=${prompt.length}")
                    } else {
                        notifyUser(
                            project,
                            "没有可用的智能体会话",
                            "$reason，且剪贴板当前被占用，无法复制提示词；请新建智能体会话后重试。",
                            NotificationType.WARNING,
                        )
                    }
                } catch (t: Throwable) {
                    log.warn("EWT agent clipboard fallback failed", t)
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    /** 在 EDT 上显示非模态通知（可从任意线程调用）。 */
    fun notifyUser(project: Project, title: String, content: String, type: NotificationType) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            try {
                NotificationGroupManager.getInstance()
                    .getNotificationGroup(NOTIFY_GROUP)
                    .createNotification(title, content, type)
                    .notify(project)
            } catch (t: Throwable) {
                log.warn("EWT agent notification failed: $title", t)
            }
        }
    }

    private fun deliver(
        project: Project,
        target: TerminalSession,
        prompt: String,
        task: AgentTask,
        revealed: Boolean,
    ) {
        if (revealed) sleepQuietly(REVEAL_SETTLE_MS) else sleepQuietly(150L)
        if (project.isDisposed) return
        if (target.isClosed) {
            notifyUser(
                project,
                "发送失败",
                "目标智能体会话已关闭，请重新打开智能体会话后再试。",
                NotificationType.WARNING,
            )
            log.info("EWT agent prompt not delivered (session closed): task=$task, kind=${target.kind}")
            return
        }

        val focused = target.ensureInputFocusForSend(FOCUS_TIMEOUT_MS)
        if (!focused) {
            val copied = Win32Input.writeClipboardText(prompt)
            if (copied) {
                notifyUser(
                    project,
                    "未能聚焦智能体终端",
                    "已将提示词（${prompt.length} 字符）复制到剪贴板。请点击 ${target.kind.displayName} 终端输入框后按 Ctrl+V 粘贴（不会自动回车）。",
                    NotificationType.WARNING,
                )
            } else {
                notifyUser(
                    project,
                    "未能聚焦智能体终端",
                    "无法自动聚焦终端，剪贴板当前也被占用；请点击 ${target.kind.displayName} 终端后重试。",
                    NotificationType.WARNING,
                )
            }
            log.info("EWT agent prompt not delivered (focus failed): task=$task, kind=${target.kind}, chars=${prompt.length}, copied=$copied")
            return
        }

        val clipboardBefore = try {
            Win32Input.snapshotClipboard()
        } catch (_: Throwable) {
            null
        }
        if (!Win32Input.writeClipboardText(prompt)) {
            notifyUser(
                project,
                "剪贴板被占用",
                "无法写入剪贴板，提示词未填入 ${target.kind.displayName}；请稍后重试。",
                NotificationType.WARNING,
            )
            log.info("EWT agent prompt not delivered (clipboard write failed): task=$task, kind=${target.kind}")
            return
        }
        val seqAfterWrite = Win32Input.clipboardSequenceNumber()

        val sent = Win32Input.sendCtrlV()
        if (!sent) {
            // 提示词留在剪贴板供手动粘贴
            notifyUser(
                project,
                "无法自动粘贴",
                "发送 Ctrl+V 失败，提示词仍保留在剪贴板中；请点击 ${target.kind.displayName} 终端输入框按 Ctrl+V 粘贴（不会自动回车）。",
                NotificationType.WARNING,
            )
            log.warn("EWT agent prompt not delivered (sendCtrlV failed): task=$task, kind=${target.kind}")
            return
        }

        sleepQuietly(PASTE_SETTLE_MS)
        restoreClipboardIfUnchanged(clipboardBefore, prompt, seqAfterWrite)

        notifyUser(
            project,
            "已填入 ${target.kind.displayName} 输入框",
            "已填入智能体上下文（${prompt.length} 字符），未自动回车。请审阅后按 Enter 发送。",
            NotificationType.INFORMATION,
        )
        log.info("EWT agent prompt filled: task=$task, kind=${target.kind}, chars=${prompt.length}")
    }

    private fun restoreClipboardIfUnchanged(before: Win32Input.ClipboardSnapshot?, prompt: String, seqAfterWrite: Int) {
        try {
            val seqNow = Win32Input.clipboardSequenceNumber()
            if (before == null || seqAfterWrite < 0 || seqNow != seqAfterWrite) return
            if (Win32Input.readClipboardText() != prompt) return
            if (before.hasText) {
                val old = before.text
                if (old != null) {
                    Win32Input.writeClipboardText(old)
                } else {
                    Win32Input.clearClipboard()
                }
            } else {
                // 原剪贴板没有文本（可能是图片/文件）；文本无法恢复非文本格式，直接清空以免遗留提示词。
                Win32Input.clearClipboard()
            }
        } catch (_: Throwable) {
        }
    }

    private fun sleepQuietly(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
