package dev.ewt.terminal.agent

/**
 * 编辑器右键「交给智能体」中可选的固定任务。
 *
 * @property menuTitle 无选区时显示的菜单文案
 * @property selectedMenuTitle 有选区时显示的菜单文案（null 表示沿用 menuTitle）
 * @property description 菜单项描述
 * @property instruction 发送给智能体的任务指令（放在 prompt 的「## 任务」段）
 */
enum class AgentTask(
    val menuTitle: String,
    val selectedMenuTitle: String?,
    val description: String,
    val instruction: String,
) {
    EXPLAIN(
        menuTitle = "解释代码",
        selectedMenuTitle = "解释所选代码",
        description = "把当前选区/符号/文件交给智能体解释（不会自动回车）",
        instruction = "Explain the purpose, key flow, and edge cases of the code in the context above. Be concise and do not modify any files.",
    ),
    REVIEW(
        menuTitle = "审查代码",
        selectedMenuTitle = "审查所选代码",
        description = "把当前代码与 IDE 警告交给智能体审查（不会自动回车）",
        instruction = "Review the code in the context above. List issues by severity (correctness, null/boundary handling, concurrency, performance, security, maintainability), with the reason and a concrete fix for each. If no issues are found, say so explicitly. Do not modify files yet. Consider the IDE warnings above as hints, not the only source.",
    ),
    REFACTOR(
        menuTitle = "重构代码",
        selectedMenuTitle = "重构所选代码",
        description = "让智能体在保持行为不变的前提下重构当前代码（不会自动回车）",
        instruction = "Refactor the code in the context above while preserving behavior, focusing on readability, duplication, and structure. Briefly explain the plan, then provide the updated code. If you can edit files directly, make minimal changes in the relevant scope and describe them.",
    ),
    TESTS(
        menuTitle = "生成单元测试",
        selectedMenuTitle = "为所选代码生成测试",
        description = "让智能体为当前代码生成单元测试（不会自动回车）",
        instruction = "Generate unit tests for the code in the context above, covering normal paths, edge cases, and failure paths. Follow the project's existing test framework, naming, and assertion style; mention any new dependencies before giving the full test code.",
    ),
    COMPLETE(
        menuTitle = "补全/实现代码",
        selectedMenuTitle = null,
        description = "让智能体补全或实现光标处的代码（不会自动回车）",
        instruction = "Complete or implement the code at the caret using the context above. Match the existing style, do not touch unrelated code, and return only the code to insert or replace (with its location) or make the minimal edit.",
    ),
    FIX_WARNING(
        menuTitle = "修复当前警告",
        selectedMenuTitle = null,
        description = "把光标/选区处的 IDE 警告交给智能体修复（不会自动回车）",
        instruction = "Fix the IDE warning(s) listed above while preserving behavior. Explain the cause and only modify code related to the warning(s).",
    ),
    REFERENCE(
        menuTitle = "仅引用当前上下文",
        selectedMenuTitle = "仅引用所选代码",
        description = "只把当前代码上下文填入智能体输入框，不附任务指令（不会自动回车）",
        instruction = "Read the context above and do not modify any files. Wait for my next message with specific questions; for now just acknowledge that you understand the context.",
    ),
}

enum class AgentContextKind { FILE, SELECTION, CARET, SYMBOL, WARNING, OPEN_FILE }

enum class SymbolKind { CLASS, INTERFACE, ENUM, METHOD, FIELD, CONSTANT, VARIABLE, PARAMETER, OTHER }

data class AgentFileRef(
    val displayName: String,
    val relativePath: String,
    val absolutePath: String,
    val language: String?,
    val lineCount: Int,
    val unsaved: Boolean,
    val inProject: Boolean,
)

data class AgentSelection(
    val number: Int,
    val startOffset: Int,
    val endOffset: Int,
    val startLine: Int,
    val endLine: Int,
    val startColumn: Int,
    val endColumn: Int,
    val text: String,
)

data class AgentSymbol(
    val label: String,
    val name: String,
    val ownerSimpleName: String?,
    val ownerQualifiedName: String?,
    val kind: SymbolKind,
    val startOffset: Int,
    val endOffset: Int,
    val startLine: Int,
    val endLine: Int,
    val text: String,
)

data class AgentCaret(
    val line: Int,
    val column: Int,
    val offset: Int,
    val lineText: String,
    val beforeText: String,
    val afterText: String,
    val contextText: String,
    val contextStartLine: Int,
    val contextEndLine: Int,
    val wideContextText: String,
    val wideContextStartLine: Int,
    val wideContextEndLine: Int,
)

data class AgentWarning(
    val severity: String,
    val description: String,
    val toolId: String?,
    val startOffset: Int,
    val endOffset: Int,
    val line: Int,
    val column: Int,
    val lineText: String,
)

data class AgentContextSnapshot(
    val projectName: String,
    val basePath: String?,
    val currentFile: AgentFileRef,
    /** 当前文件很小（≤120 行且 ≤12000 字符）时的全文快照；否则为 null。 */
    val smallFileText: String?,
    val caret: AgentCaret,
    val selections: List<AgentSelection>,
    val symbol: AgentSymbol?,
    /** 光标位置处的 IDE 警告（按严重度、范围从近到远排序）。 */
    val caretWarnings: List<AgentWarning>,
    /** 选区范围内（无选区时为整个文件）的 IDE 警告，最多 20 条。 */
    val scopeWarnings: List<AgentWarning>,
    /** 其他已打开的可读本地文件（仅文件引用，不内联全文）。 */
    val otherOpenFiles: List<AgentFileRef>,
)

/** 建议给智能体的上下文条目模型（后续上下文 chips 列表复用；当前用于模型注释与 Prompt 渲染）。 */
data class AgentContextItem(
    val kind: AgentContextKind,
    val label: String,
    val detail: String,
)
