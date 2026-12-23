# Embedded Windows Terminal

在 IntelliJ IDEA 右侧工具窗口中原生嵌入真正的 Windows Terminal —— 基于 Win32 `SetParent` 嵌入原生窗口，不是 xterm.js、不是截图流。

![Embedded Windows Terminal](docs/screenshot.png)

## 功能

- **原生嵌入**：把真正的 Windows Terminal 窗口嵌入 IDEA 工具窗口，保留 WT 的字体、配色和渲染；默认打开 PowerShell 7 会话
- **多会话标签**：新建 / 切换 / 关闭会话，支持 PowerShell、Codex、Claude、OpenCode（终端版 CLI）
- **新建会话分段按钮**：标题栏「新建会话」下拉菜单显示官方智能体图标，并跨重启记住上次选择
- **编辑器标签页**：双击会话标签或右键在编辑器标签页中打开，支持 IDEA 原生拆分 / 关闭；右键菜单「拆分到右侧栏（嵌入终端）」可停靠回右侧栏
- **文件同步**：进入 EWT 时保存当前本地编辑文件，返回时异步刷新本项目已打开的本地文件。发送引用前保存原文档并更新行列；无法保存时保留草稿，磁盘冲突由 IDEA 处理。
- **交给智能体**：右键菜单首项为「引用代码」。仅引用当前文件、光标或所选行列（支持多选区），可附符号行范围。其他任务用英文标注所选操作，修复警告时标注诊断位置。补充说明保留原语言。不附源码、警告原文或其他打开文件。弹窗中 Enter 或发送按钮会保存引用并填入终端，Shift+Enter 换行。任务栏只显示完整按钮，更多操作在「…」中。投递前核对终端焦点，不自动回车；无法聚焦时提示手动粘贴。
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
