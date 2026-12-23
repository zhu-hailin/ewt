package dev.ewt.terminal.agent

/** 菜单保留中文；actionName 只描述所选操作，纯引用不附任务。 */
enum class AgentTask(
    val actionName: String?,
    val menuTitle: String,
    val selectedMenuTitle: String?,
    val description: String,
) {
    REFERENCE(
        actionName = null,
        menuTitle = "引用代码",
        selectedMenuTitle = "引用所选代码",
        description = "仅引用当前文件和位置，不附源码或任务",
    ),
    EXPLAIN(
        actionName = "Code explanation",
        menuTitle = "解释代码",
        selectedMenuTitle = "解释所选代码",
        description = "把当前选区/位置交给智能体解释（不会自动回车）",
    ),
    REVIEW(
        actionName = "Code review",
        menuTitle = "审查代码",
        selectedMenuTitle = "审查所选代码",
        description = "把当前选区/位置交给智能体审查（不会自动回车）",
    ),
    REFACTOR(
        actionName = "Refactoring",
        menuTitle = "重构代码",
        selectedMenuTitle = "重构所选代码",
        description = "把当前选区/位置交给智能体重构（不会自动回车）",
    ),
    TESTS(
        actionName = "Unit test generation",
        menuTitle = "生成单元测试",
        selectedMenuTitle = "为所选代码生成测试",
        description = "把当前选区/位置交给智能体生成单元测试（不会自动回车）",
    ),
    COMPLETE(
        actionName = "Code completion or implementation",
        menuTitle = "补全/实现代码",
        selectedMenuTitle = null,
        description = "把当前选区/位置交给智能体补全或实现（不会自动回车）",
    ),
    FIX_WARNING(
        actionName = "IDE warning fix",
        menuTitle = "修复当前警告",
        selectedMenuTitle = null,
        description = "把光标/选区处的 IDE 警告交给智能体修复（不会自动回车）",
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
    /** 有选区时仅引用这些编号的选区；null 表示全部选区。 */
    val includedSelections: Set<Int>? = null,
    val includeWarnings: Boolean = true,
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
)
