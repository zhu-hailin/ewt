# Embedded Windows Terminal

在 IntelliJ IDEA 右侧工具窗口中原生嵌入真正的 Windows Terminal —— 基于 Win32 `SetParent` 嵌入原生窗口，不是 xterm.js、不是截图流。

![Embedded Windows Terminal](docs/screenshot.png)

## 功能

- **原生嵌入**：把真正的 Windows Terminal 窗口嵌入 IDEA 工具窗口，保留 WT 的字体、配色和渲染；默认打开 PowerShell 7 会话
- **多会话标签**：新建 / 切换 / 关闭会话，支持 PowerShell、Codex、Claude、OpenCode（终端版 CLI）
- **新建会话分段按钮**：标题栏「新建会话」下拉菜单显示官方智能体图标，并跨重启记住上次选择
- **编辑器标签页**：双击会话标签或右键在编辑器标签页中打开，支持 IDEA 原生拆分 / 关闭；右键菜单「拆分到右侧栏（嵌入终端）」可停靠回右侧栏
- **交给智能体**：编辑器右键菜单把当前文件、选区（支持多选区）、光标位置、当前符号（类/方法/字段/常量/变量）、IDE 警告与其他打开文件装配成简短上下文。点击任意任务后弹出「交给智能体」窗口：可增删/跳转上下文 chip、切换任务、输入补充说明后发送（窗口非模态，查看代码时不会丢失输入）；提供解释、审查、重构、生成测试、补全/实现、修复警告、仅引用 7 个任务。提示词只包含「用户要求」、用户补充说明、上下文定位信息与用户明确选中的代码，不写任务指令或行为指导语；未选中代码时不内联源码。只填入不自动回车，没有可用智能体会话时复制到剪贴板提示手动粘贴
- **中文输入法**：通过 `AttachThreadInput` + 聚焦 Windows Terminal InputSite 支持微软拼音等 TSF 输入法。点击内嵌终端时直接聚焦当前会话的 InputSite，不经过 Canvas 中转。会话保留输入法挂接，点击编辑器时若原生键盘焦点仍在嵌入终端，则交还给 IDEA。指针隐藏时只向 WT 消息线程发送有限次通知，不激活终端窗口。
- **外观**：四周等宽留白、四角圆角的终端卡片，隐藏 WT 自带的滚动条，新建/关闭会话不会导致整个 IDE 闪烁

## 环境要求

- Windows 11
- IntelliJ IDEA 2026.3（build 263）
- Windows Terminal（已安装 `wt.exe`）

## 构建

```powershell
$env:JAVA_HOME = 'C:\Program Files\JetBrains\IntelliJ IDEA Community Edition 2025.1.3\jbr'
.\gradlew.bat buildPlugin
```

产物：`build\distributions\embedded-windows-terminal-0.2.15.zip`（文件名随 `version` 变化）

`build.gradle.kts` 默认使用本机已安装的 IDEA 目录，可通过 `-PideaLocalPath="<IDEA 安装目录>"` 指定其他路径。

## 安装

IDEA → `Settings` → `Plugins` → 齿轮菜单 → `Install Plugin from Disk...` → 选择构建出的 ZIP，重启 IDEA 即可在右侧工具栏看到 `Embedded Windows Terminal`。

## 说明

- 仅支持 Windows 平台
- 适配版本：IntelliJ IDEA 2026.3.1、Windows Terminal 1.25.3521.0

## 自动发布（维护者）

1. 在 JetBrains Marketplace 创建插件并生成 `PUBLISH_TOKEN`，添加到 GitHub 仓库 `Settings → Secrets and variables → Actions`（名称 `PUBLISH_TOKEN`）。
2. 递增 `build.gradle.kts` 中的 `version`，提交并推送 tag：
   ```powershell
   git tag v0.1.1
   git push origin v0.1.1
   ```
3. GitHub Actions 会自动构建插件、发布到 JetBrains Marketplace，并创建附带 ZIP 的 GitHub Release。

## License

[MIT](LICENSE)
