# Codex++ Android（OpenCode Mobile 分支）

[中文](FORK.md) | [English](FORK.en.md)

本仓库是基于 [anomalyco/opencode-mobile](https://github.com/anomalyco/opencode-mobile)
的社区 Android 分支，基于 `android/v0.9.11` 发布版本，对应提交
`4336aa02e4174c05d1c0fdbc519bc9d23b1c8f4e`。当前公开发布在
`xenstar/codex-relay-mobile` 仓库下。

- **上游许可：** MIT，原始 `LICENSE` 保持不变。
- **分支应用 ID：** `ai.codexplus.mobile`，调试构建为 `ai.codexplus.mobile.debug`。
- **分支版本名：** `0.9.11-codexpp.1`。
- **改动范围：** 在现有 Android `OpenCodeClient` 接口后加入 Codex++ 桌面端远程控制协议，同时保留普通 OpenCode 的配对和路由行为。
- **状态：** Beta。应用可以用于测试，但消息发送、状态同步、历史加载、选择器、性能和真实设备验收仍有已知缺口。
- **iOS：** `ios/` 目录是上游 OpenCode Mobile 源码；本 Beta 没有 Codex++ 适配、构建验证或验收覆盖。
- **非官方声明：** 本项目与 Anomaly、OpenCode 项目或 codex-Relay 维护者没有隶属、官方合作或背书关系。

`relay` 和共享包为兼容性随上游保留，但本阶段的 Beta 工作集中在 Android 客户端。
