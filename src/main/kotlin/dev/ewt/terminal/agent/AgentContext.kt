package dev.ewt.terminal.agent

/**
 * 编辑器右键「交给智能体」中可选的固定任务。
 *
 * 发送给智能体的提示词只写用户要求（任务文案 + 可选补充说明）与上下文定位信息，
 * 不写任何任务指令或“如何做”的指导语；只有用户显式选中的代码才内联。
 *
 * @property menuTitle 无选区时显示的菜单文案（中文 UI，也是发给智能体的用户要求文案）
 * @property selectedMenuTitle 有选区时显示的菜单文案（null 表示沿用 menuTitle）
 * @property description 菜单项描述（仅 UI 提示，不发送给智能体）
 */
enum class AgentTask(
    val menuTitle: String,
    val selectedMenuTitle: String?,
    val description: String,
) {
    EXPLAIN(
        menuTitle = "解释代码",
        selectedMenuTitle = "解释所选代码",
        description = "把当前选区/位置交给智能体解释（不会自动回车）",
    ),
    REVIEW(
        menuTitle = "审查代码",
        selectedMenuTitle = "审查所选代码",
        description = "把当前选区/位置与 IDE 警告交给智能体审查（不会自动回车）",
    ),
    REFACTOR(
        menuTitle = "重构代码",
        selectedMenuTitle = "重构所选代码",
        description = "把当前选区/位置交给智能体重构（不会自动回车）",
    ),
    TESTS(
        menuTitle = "生成单元测试",
        selectedMenuTitle = "为所选代码生成测试",
        description = "把当前选区/位置交给智能体生成单元测试（不会自动回车）",
    ),
    COMPLETE(
        menuTitle = "补全/实现代码",
        selectedMenuTitle = null,
        description = "把当前选区/位置交给智能体补全或实现（不会自动回车）",
    ),
    FIX_WARNING(
        menuTitle = "修复当前警告",
        selectedMenuTitle = null,
        description = "把光标/选区处的 IDE 警告交给智能体修复（不会自动回车）",
    ),
    REFERENCE(
        menuTitle = "仅引用当前上下文",
        selectedMenuTitle = "仅引用所选代码",
        description = "只把当前代码上下文填入智能体输入框，不附任务（不会自动回车）",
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
    val selections: List<AgentSelection>,
    val symbol: AgentSymbol?,
    /** 光标位置处的 IDE 警告（按严重度、范围从近到远排序）。 */
    val caretWarnings: List<AgentWarning>,
    /** 选区范围内（无选区时为整个文件）的 IDE 警告，最多 20 条。 */
    val scopeWarnings: List<AgentWarning>,
    /** 其他已打开的可读本地文件（仅文件引用）。 */
    val otherOpenFiles: List<AgentFileRef>,
)
