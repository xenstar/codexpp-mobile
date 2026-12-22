<div align="center">

# Codex++ Mobile（Beta）

把 Android 手机连接到运行 Codex++ 的桌面端，随时查看并继续桌面会话。当前 Codex++ 适配版是 Android Beta。

[![Status: Beta](https://img.shields.io/badge/status-beta-orange.svg)](STATUS.md)
[![Platform: Android 13+](https://img.shields.io/badge/platform-Android%2013%2B-3ddc84.svg)](android)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![PRs Welcome](https://img.shields.io/badge/PRs-welcome-brightgreen.svg)](https://github.com/xenstar/codexpp-mobile/pulls)

[中文](README.md) | [English](README.en.md)

</div>

> **测试版警告**
>
> 连接、会话浏览和部分交互已经可用，但当前仍有发送消息失败、运行状态不同步、历史消息不完整、Agent/模型选择不可靠和界面卡顿等问题。它还不是稳定版或生产环境客户端，欢迎测试和贡献 Pull Request。

仓库地址为 [`xenstar/codexpp-mobile`](https://github.com/xenstar/codexpp-mobile)，用于承载 Codex++ Mobile 相关源码。**当前完成 Codex++ 适配的是 Android Beta；`ios/` 是上游 OpenCode 源码，尚未实现 Codex++ 集成。**

<details>
<summary>目录</summary>

- [项目概览](#项目概览)
- [平台状态](#平台状态)
- [什么可用、什么不可用](#什么可用什么不可用)
- [下载测试 APK](#下载测试-apk)
- [从源码构建与测试](#从源码构建与测试)
- [参与贡献](#参与贡献)
- [安全与隐私](#安全与隐私)
- [开发优先级](#开发优先级)
- [致谢与许可](#致谢与许可)

</details>

## 项目概览

Codex++ 在桌面上管理会话和任务，但离开电脑后很难继续跟进。Codex++ Mobile 提供一个轻量的移动端入口：

- 在手机上配对一个 Codex++ 桌面端。
- 查看会话列表、历史消息和运行状态。
- 继续对话，并支持停止、审批等必要操作。
- 保留普通 OpenCode 服务器的原有行为。

本项目基于 MIT 许可的 [OpenCode Mobile](https://github.com/anomalyco/opencode-mobile) 分支开发，加入 Android Codex++ 协议适配层。它不是 OpenCode 官方应用，也不是 Codex++ 或 codex-Relay 的官方项目。

分支来源、范围和归属说明见 [FORK.md](FORK.md)。

## 平台状态

| 平台 | Codex++ 支持 | 当前状态 |
| --- | --- | --- |
| Android | 已实现适配层 | Beta，可构建测试，真实设备和桌面验收仍在进行 |
| iOS | 未实现 | 仅保留上游 OpenCode iOS 源码，未验证 Codex++ 配对或聊天 |

## 什么可用、什么不可用

以下区分来自现有单元测试、模拟服务器、模拟器和有限的真实环境检查。完整证据说明见 [STATUS.md](STATUS.md) 和 [backlog.md](backlog.md)。

| 能力 | 当前状态 |
| --- | --- |
| 配对、手动地址和服务器连接 | 已实现，模拟/模拟器路径已验证；真实设备组合仍需完整验收 |
| 会话列表与打开线程 | 已实现并通过模拟/模拟器测试；桌面端的重命名、归档和取消归档现通过前台 `/api/changes` 轮询（不带 `idle=1`，20 秒超时）同步 |
| 历史消息、重启与重新连接恢复 | 多批游标分页与可续传线程视图帧已按 v2.9.16 协议做模拟测试；视图读取和视图流最多等待 60 秒，失败时记录方法、路径、耗时、状态码及服务器错误文本或异常类型；真实长线程验收仍待完成 |
| 打开线程的实时更新 | 事件流活跃时，每个打开的线程保持一条 `sync=1` WebSocket，逐帧 ack、约 10 秒心跳、25 秒无下行帧重连、`have`/`resume`/`lastSeq` 续传；旧桌面或升级失败回退 HTTP；连接、恢复、关闭、回退和缓存命中已有不含令牌或线程 ID 的网络诊断日志；真实桌面与网络切换验收仍待完成 |
| 发送消息、流式输出、停止 | 发送请求返回 HTTP 200 即视为已送达；桌面端延迟出现的回显只匹配发送后新出现的用户消息，旧相同文本保留原 ID，且永不重发；只有传输结果不明确的失败才回读。已有模拟测试；真实桌面发送与回显仍待验收 |
| 记录条目：工具、搜索、模型切换、压缩、图片、轮次状态 | `commandExecution`/`fileChange` 卡片、`webSearch`、`modelChanged`、`contextCompaction`、已回答的 `userInputResponse`、负责去重的本地/内联图片（带 `Authorization: Bearer` 拉取，20 MiB 上限与桌面一致）、显示为不可用的外链/不支持图片，以及 interrupted/failed 轮次提示已有模拟测试；只有桌面路径的 Codex++ 图片也会在全屏查看器中保留缩略图并通过认证线程图片路由加载原图，400/404 显示不可用；未知的未来条目类型会被安全忽略；真实桌面渲染待验收 |
| 队列：编辑、插队、删除、重排 | 已支持读取队列和追加排队消息；`add` 返回 HTTP 200 即视为接收，桌面队列 ID 会映射到手机消息 ID，后续操作换回桌面 ID；start/update/delete/reorder 需要完全控制，否则在发出任何请求前即被拒绝；目前仅有模拟测试 |
| 审批命令执行和文件修改 | 仅支持部分审批类型；真实桌面审批闭环仍需验证 |
| 运行中任务状态同步 | 已知不可靠，真实桌面与手机可能不一致 |
| Agent / 模型选择 | 当前值与空状态处理已有测试；选择后改变桌面端下一次请求仍未完成 |
| 从手机创建新会话 | 不再发送固定标题，由桌面按首条消息自动命名；草稿、首次发送和停止流程已有模拟测试，真实桌面验证未完成 |
| 睡眠、断网、进程重启恢复 | 模拟/模拟器已有测试；真实手机网络切换测试未完成 |
| 权限、撤销、过期与重放保护 | 未完成完整验证 |
| 附件、上传、富文本审批、通知 | 首个 Beta 不包含或尚未完成 |
| OpenTunnel、Cloudflare 等远程连接 | 已解析 `cf` 并按地址区分证书校验（公网用系统 CA，仅局域网/Tailnet 用 `fp`），模拟测试通过；真实设备验收待完成 |
| UI 流畅度 | 仍慢于官方 OpenCode；缺少同设备对比基准 |

后台 `idle=1` 订阅仍不在首个 Beta 范围内；前台打开线程已使用每线程常驻 `sync=1` WebSocket，但真实设备验收尚未完成。助手回复 Markdown 本地图片和 `agentMessage` 上的异步提问也是维护者第二轮核对提出的后续项。手机创建新会话时不再发送固定标题，自动命名由桌面端按首条消息完成，但仍需真实桌面验收。详见 [STATUS.md](STATUS.md)。

当前最需要优先处理的是：**维护者第三轮修复（角色刷新、队列 ID 映射、新会话自动命名、Codex++ 路径图片原图）与常驻流的真实设备验收，OpenTunnel/LAN 实时延迟诊断，以及运行中任务状态同步、Agent/模型选择、长线程加载和 UI 流畅度。**

## 下载测试 APK

测试版 APK 发布在 [Releases](https://github.com/xenstar/codexpp-mobile/releases)：

- 当前已发布的测试构建：[`v0.9.11-codexpp.1-beta.2`](https://github.com/xenstar/codexpp-mobile/releases/tag/v0.9.11-codexpp.1-beta.2)
- 文件名：`CodexPlusPlus-Android-0.9.11-codexpp.1-beta.2-debug.apk`
- 要求：Android 13 或更高版本
- 这是 **debug 签名测试包**，不是生产签名版本；已知问题见上方状态表

连接手机后可用 ADB 安装：

```bash
adb install -r CodexPlusPlus-Android-0.9.11-codexpp.1-beta.2-debug.apk
```

## 从源码构建与测试

环境要求：

- JDK 17
- Android SDK Platform 37
- 已设置 `JAVA_HOME` 和 `ANDROID_HOME`

Linux / macOS：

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

调试 APK 输出到 `android/app/build/outputs/apk/debug/app-debug.apk`。

## 参与贡献

**我们欢迎 Issue 和 Pull Request。** 不需要预先加入协作者名单；可以直接从分支提交 PR。较大的协议、安全、界面或架构改动，请先创建 Issue 讨论范围。

优先欢迎：

- 在真实 Android 手机和 Codex++ 桌面端复现问题。
- 修复发送消息、运行状态同步、历史消息和 Agent/模型选择问题。
- 改进 Kotlin / Jetpack Compose、状态管理、性能和安全边界。
- 补充测试、基准和文档。
- 实现 iOS 端 Codex++ 适配。

提交 PR 前：

1. 关联对应的 [backlog.md](backlog.md) 任务或 Issue。
2. 保持一个 PR 解决一个明确问题。
3. 补充相关测试并说明运行过的命令。
4. 说明真实设备/模拟器验证情况。
5. 不要在 Issue、PR、日志或截图中公开配对链接、令牌、Cookie 或个人信息。

## 安全与隐私

- 安全漏洞请使用 [SECURITY.md](SECURITY.md) 中的私下报告流程，不要先创建公开 Issue。
- 讨论中绝对不要张贴配对链接、配对码、访问令牌、Cookie、私人仓库路径、家庭或公司网络地址。
- 仓库已启用 Secret Scanning、Push Protection、分支保护和私密漏洞报告；默认分支禁止强制推送和删除，并启用线性历史与对话解决要求。

## 开发优先级

1. 修复真实桌面端消息发送与回显。
2. 让运行中的任务状态与桌面端一致。
3. 保证长会话、重启和断线后的历史消息完整。
4. 修复 Agent / 模型选择，并验证桌面端实际行为。
5. 测量并改善滚动、流式输出和页面切换性能。
6. 完成权限、撤销、重连和真实设备兼容性验收。
7. 先在真实设备上验收现有 OpenTunnel / Cloudflare 公网入口，再推进 iOS、通知等扩展能力。

## 致谢与许可

- Android 基础来自 MIT 许可的 [OpenCode Mobile / OpenCode](https://github.com/anomalyco/opencode-mobile)；原始 `LICENSE` 和版权声明保持不变。
- 感谢 [codex-Relay](https://github.com/gronxb/codex-relay)（Apache-2.0）提供的开源移动远程控制与配对设计参考；本项目没有打包其代码。
- 本项目是社区分支，与 OpenCode、Anomaly 或 codex-Relay 的维护者没有隶属或官方背书关系。

本项目使用 [MIT License](LICENSE)。
