# Codex++ Android（Beta）

[中文](README.md) | [English](README.en.md)

**Codex++ Android** 是一个开源测试版 Android 客户端，用来将手机连接到运行 Codex++ 的桌面电脑，并查看、继续桌面上的会话。

本项目基于 MIT 许可的 [OpenCode Mobile](https://github.com/anomalyco/opencode-mobile) 分支开发，并加入 Codex++ 协议适配层。它不是 OpenCode 官方应用，也不是 Codex++ 官方项目。

> **测试版状态**
>
> 连接、会话浏览和部分交互已经可用，但目前仍有许多已知问题，不适合作为稳定版或生产环境客户端。当前实际测试中已经出现发送消息失败、运行中的任务状态不同步、历史消息不完整、Agent/模型选择异常以及界面卡顿等问题。欢迎提交可复现的问题和 Pull Request，一起把它做稳定。

## 为什么做这个项目

Codex++ 在桌面上管理会话和任务，但离开电脑后，很难持续查看正在运行的工作并及时继续对话。Codex++ Android 希望提供一个轻量的移动端入口：

- 在手机上安全配对一个 Codex++ 桌面端。
- 查看桌面端会话列表和历史消息。
- 继续现有对话，并支持停止、审批等必要操作。
- 在手机和桌面之间保持一致的任务状态。
- 保留普通 OpenCode 服务器的原有行为，不破坏上游能力。

我们的原则是先完成最有价值的核心流程：**配对、查看、继续对话、同步状态**。通知、声音和其他附加能力在核心流程稳定前不是优先事项。

## 当前实现

以下能力已经在代码中实现，并通过模拟服务器或模拟器测试；真实桌面端和不同手机上的验证仍在进行中。

- 通过二维码、配对链接或手动地址添加服务器。
- 打开 Codex++ 会话列表并加载线程。
- 读取历史消息，并在重新连接或重启应用后恢复。
- 发送消息、接收流式更新、停止生成。
- 处理部分命令执行和文件修改审批。
- 映射 Codex++ 提供的模型、Agent、权限模式和合作模式。
- 从手机创建新会话。
- 处理连接断开、重新连接、凭据撤销和权限不足。
- 对不支持的 OpenCode 功能返回安全错误或隐藏入口。

## 已知问题

以下是测试版当前明确存在或尚未完成验证的问题：

- **发送消息可能失败**：在部分真实 Codex++ 桌面端和手机环境中，消息无法发送或无法正确回显。
- **运行状态不同步**：桌面端已经在运行的任务，手机端可能没有及时显示为运行中，或状态与桌面端不一致。
- **历史消息不完整**：长会话、切换线程、重启或重新连接后，仍可能出现消息缺失或显示不一致。
- **Agent / 模型选择不可靠**：选择结果可能与桌面端实际使用的配置不一致。
- **界面流畅度不足**：与官方 OpenCode 客户端相比仍有卡顿；当前调试构建也会放大性能差异。
- **附件、上传、富文本审批和通知未完成**：这些能力暂不属于首个稳定版本的范围。
- **长连接与同步策略仍需优化**：实时事件、轮询、并发写入和断线恢复仍需继续验证。

## 下载与测试

目前项目处于 Beta 阶段，尚未发布稳定版 APK。测试构建会在验证通过后发布到 [Releases](https://github.com/xenstar/codexpp-android/releases)。

应用信息：

- 应用名称：`Codex++ Android`
- 正式包名：`ai.codexplus.mobile`
- 调试包名：`ai.codexplus.mobile.debug`
- 当前版本名：`0.9.11-codexpp.1`
- 支持 Android 13 或更高版本

如果你想先自行构建：

```bash
cd android
./scripts/check.sh
./gradlew :app:assembleDebug
```

Windows PowerShell：

```powershell
cd android
.\gradlew.bat :app:assembleDebug
```

构建需要：

- JDK 17
- Android SDK Platform 37
- 已正确设置 `JAVA_HOME` 和 `ANDROID_HOME`

调试 APK 默认输出到 `android/app/build/outputs/apk/debug/app-debug.apk`。

安装到已连接的手机：

```bash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

## 参与贡献

**我们需要你的帮助。** 这个项目有潜力成为类似 OpenCode 的移动端体验，但当前仍有不少协议、状态同步、性能和真实设备兼容性问题，单靠维护者无法快速完成。

欢迎以下贡献：

- 提交可复现的 Bug，尤其是手机型号、Android 版本、Codex++ 桌面版本和具体操作步骤。
- 修复 Kotlin / Jetpack Compose 界面、状态管理、性能或可访问性问题。
- 改进 Codex++ 协议适配、连接恢复、流式消息和并发处理。
- 在真实 Android 手机和不同桌面系统上做兼容性测试。
- 改进文档、翻译和测试工具。

工作方式：

1. 先搜索已有 Issue，避免重复报告。
2. 小型修复可以直接创建 Pull Request。
3. 较大的协议、界面或架构调整，请先创建 Issue 讨论范围。
4. 每个 Pull Request 尽量只解决一个明确问题，并补充对应测试。
5. 提交前运行相关测试和构建命令。

**隐私提醒：** 在 Issue、日志、截图或 Pull Request 中，绝对不要公开配对链接、配对码、访问令牌、Cookie、私人仓库路径、家庭/公司网络地址或其他个人信息。截图和日志请先脱敏。

## 开发重点

当前优先级从高到低：

1. 修复真实桌面端上的消息发送和回显。
2. 让运行中的任务状态与桌面端实时一致。
3. 保证长会话、重启和断线后的历史消息完整。
4. 修复 Agent / 模型选择与桌面端不一致的问题。
5. 测量并改善滚动、流式输出和页面切换性能。
6. 完成权限、撤销、重连和真实设备验收。
7. 再评估远程连接、OpenTunnel、Cloudflare 和通知等扩展能力。

完整的公开任务列表见 [backlog.md](backlog.md)。

## 致谢与许可

本项目的 Android 基础来自 MIT 许可的 [OpenCode Mobile / OpenCode](https://github.com/anomalyco/opencode-mobile)，原始 `LICENSE` 和版权声明保持不变。

感谢 [codex-Relay](https://github.com/gronxb/codex-relay)（Apache-2.0）提供的开源移动远程控制与配对设计参考；本项目没有打包其代码。

本项目是社区分支，与 OpenCode、Anomaly 或 codex-Relay 的维护者没有隶属或官方背书关系。

本项目使用 [MIT License](LICENSE)。
