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
        instruction = "请解释上面上下文中的作用、关键流程与需要注意的边界条件。使用简洁的中文，先给一句话结论，再分点说明。不要修改任何文件。",
    ),
    REVIEW(
        menuTitle = "审查代码",
        selectedMenuTitle = "审查所选代码",
        description = "把当前代码与 IDE 警告交给智能体审查（不会自动回车）",
        instruction = "请审查上面上下文中的代码，按严重程度从高到低列出问题（正确性、空值/边界、并发、性能、安全、可维护性），每条给出原因与具体修改建议；如果没有发现问题请明确说明。先不要修改文件。请同时参考“IDE 警告”部分的提示，但不要把它当作唯一依据。",
    ),
    REFACTOR(
        menuTitle = "重构代码",
        selectedMenuTitle = "重构所选代码",
        description = "让智能体在保持行为不变的前提下重构当前代码（不会自动回车）",
        instruction = "请在保持行为不变的前提下重构上面的代码，重点改善可读性、重复与结构。先简要说明重构方案，再给出修改后的完整代码；如果可以直接编辑文件，只在相关范围内做最小修改并说明改动。",
    ),
    TESTS(
        menuTitle = "生成单元测试",
        selectedMenuTitle = "为所选代码生成测试",
        description = "让智能体为当前代码生成单元测试（不会自动回车）",
        instruction = "请为上面的代码生成单元测试，覆盖正常路径、边界条件和异常路径。优先沿用项目现有的测试框架、命名风格和断言库；先说明需要新增的依赖（如有），再给出完整测试代码。",
    ),
    COMPLETE(
        menuTitle = "补全/实现代码",
        selectedMenuTitle = null,
        description = "让智能体补全或实现光标处的代码（不会自动回车）",
        instruction = "请根据上下文补全/实现光标处的代码。保持现有代码风格，不要改动无关代码；只给出需要插入或替换的片段（并标明位置），或者仅做最小必要的文件修改。",
    ),
    FIX_WARNING(
        menuTitle = "修复当前警告",
        selectedMenuTitle = null,
        description = "把光标/选区处的 IDE 警告交给智能体修复（不会自动回车）",
        instruction = "请修复上面列出的 IDE 警告，保持行为不变并说明修改原因；只修改与该警告相关的代码。",
    ),
    REFERENCE(
        menuTitle = "仅引用当前上下文",
        selectedMenuTitle = "仅引用所选代码",
        description = "只把当前代码上下文填入智能体输入框，不附任务指令（不会自动回车）",
        instruction = "请阅读上面的上下文，不要修改任何文件。我接下来会补充具体问题；在收到我的下一条消息前，只需确认你已理解这些上下文。",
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
