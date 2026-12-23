package dev.ewt.terminal

import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

object TerminalIcons {
    val newSession: Icon by lazy { load("newSession.svg") }
    val embeddedTerminal: Icon by lazy { load("embeddedTerminal.svg") }
    val codex: Icon by lazy { load("agentCodex.svg") }
    val claude: Icon by lazy { load("agentClaude.svg") }
    val openCode: Icon by lazy { load("agentOpenCode.svg") }
    val powerShell: Icon by lazy { load("agentPowerShell.svg") }

    fun forKind(kind: SessionKind): Icon = when (kind) {
        SessionKind.POWERSHELL -> powerShell
        SessionKind.CODEX -> codex
        SessionKind.CLAUDE -> claude
        SessionKind.OPENCODE -> openCode
    }

    private fun load(fileName: String): Icon =
        IconLoader.getIcon("/icons/$fileName", TerminalIcons::class.java)
}
