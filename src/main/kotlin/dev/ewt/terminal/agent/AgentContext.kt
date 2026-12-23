package dev.ewt.terminal.agent

/**
 * 编辑器右键「交给智能体」中可选的固定任务。
 *
 * 提示词主体（指令、字段名）统一使用英文；智能体可自行根据文件路径读取项目内容，
 * 因此上下文默认只携带文件路径/位置/符号/警告等元信息，仅对用户显式选中的代码内联片段。
 *
 * @property menuTitle 无选区时显示的菜单文案（中文 UI）
 * @property selectedMenuTitle 有选区时显示的菜单文案（null 表示沿用 menuTitle）
 * @property description 菜单项描述
 * @property instruction 发送给智能体的英文任务指令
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
        description = "把当前选区/位置交给智能体解释（不会自动回车）",
        instruction = "Explain the code in the context above. Read the referenced file(s) if you need more context. Be concise and do not modify any files.",
    ),
    REVIEW(
        menuTitle = "审查代码",
        selectedMenuTitle = "审查所选代码",
        description = "把当前选区/位置与 IDE 警告交给智能体审查（不会自动回车）",
        instruction = "Review the code in the context above (selected code, or the current location in the referenced file). Read the referenced file(s) as needed. List issues by severity (correctness, null/boundary handling, concurrency, performance, security, maintainability), with the reason and a concrete fix for each. If no issues are found, say so explicitly. Do not modify files yet. Consider the IDE warnings above as hints, not the only source.",
    ),
    REFACTOR(
        menuTitle = "重构代码",
        selectedMenuTitle = "重构所选代码",
        description = "让智能体在保持行为不变的前提下重构当前代码（不会自动回车）",
        instruction = "Refactor the code in the context above while preserving behavior, focusing on readability, duplication, and structure. Read the referenced file(s) as needed. Briefly explain the plan, then provide the updated code. If you can edit files directly, make minimal changes in the relevant scope and describe them.",
    ),
    TESTS(
        menuTitle = "生成单元测试",
        selectedMenuTitle = "为所选代码生成测试",
        description = "让智能体为当前代码生成单元测试（不会自动回车）",
        instruction = "Generate unit tests for the code in the context above, covering normal paths, edge cases, and failure paths. Read the referenced file(s) as needed. Follow the project's existing test framework, naming, and assertion style; mention any new dependencies before giving the full test code.",
    ),
    COMPLETE(
        menuTitle = "补全/实现代码",
        selectedMenuTitle = null,
        description = "让智能体补全或实现光标处的代码（不会自动回车）",
        instruction = "Complete or implement the code at the caret location in the context above. Read the referenced file(s) as needed. Match the existing style, do not touch unrelated code, and return only the code to insert or replace (with its location) or make the minimal edit.",
    ),
    FIX_WARNING(
        menuTitle = "修复当前警告",
        selectedMenuTitle = null,
        description = "把光标/选区处的 IDE 警告交给智能体修复（不会自动回车）",
        instruction = "Fix the IDE warning(s) listed in the context above. Read the referenced file(s) as needed. Explain the cause and only modify code related to the warning(s).",
    ),
    REFERENCE(
        menuTitle = "仅引用当前上下文",
        selectedMenuTitle = "仅引用所选代码",
        description = "只把当前代码上下文填入智能体输入框，不附任务指令（不会自动回车）",
        instruction = "Read the context above and do not modify any files. Wait for my next message with specific questions; for now just acknowledge that you understand the context.",
    ),
}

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

/** 当前符号只保留名称/位置等元信息，不内联源码（智能体可自行读取文件）。 */
data class AgentSymbol(
    val label: String,
    val ownerQualifiedName: String?,
    val startLine: Int,
    val endLine: Int,
    val kind: SymbolKind = SymbolKind.OTHER,
    val startOffset: Int = 0,
)

/** 侧栏上下文 chip 条移除/重新加入某个片段时，控制提示词里保留哪些上下文。 */
data class AgentContextMask(
    val includeFile: Boolean = true,
    val includeSymbol: Boolean = true,
    val includeCaretSnippet: Boolean = true,
    /** 有选区时仅内联这些编号的选区；null 表示全部选区。 */
    val includedSelections: Set<Int>? = null,
    val includeWarnings: Boolean = true,
    val includeOtherFiles: Boolean = true,
)

/** 光标只保留位置元信息，不内联周边代码。 */
data class AgentCaret(
    val line: Int,
    val column: Int,
    val offset: Int,
)

/** IDE 警告元信息；不内联所在行代码，智能体可按位置读取文件。 */
data class AgentWarning(
    val severity: String,
    val description: String,
    val toolId: String?,
    val startOffset: Int,
    val endOffset: Int,
    val line: Int,
    val column: Int,
)

data class AgentContextSnapshot(
    val currentFile: AgentFileRef,
    val caret: AgentCaret,
    /** 无选区时附带的光标附近代码片段（有限行数），用于让智能体知道当前位置的代码。 */
    val snippetText: String,
    val snippetStartLine: Int,
    val snippetEndLine: Int,
    val selections: List<AgentSelection>,
    val symbol: AgentSymbol?,
    /** 光标位置处的 IDE 警告（按严重度、范围从近到远排序）。 */
    val caretWarnings: List<AgentWarning>,
    /** 选区范围内（无选区时为整个文件）的 IDE 警告，最多 20 条。 */
    val scopeWarnings: List<AgentWarning>,
    /** 其他已打开的可读本地文件（仅文件引用）。 */
    val otherOpenFiles: List<AgentFileRef>,
)
