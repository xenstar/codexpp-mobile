# OpenCode for iOS（上游源码）

[中文](README.md) | [English](README.en.md)

> **本分支说明**
>
> `ios/` 来自上游 OpenCode Mobile，**当前没有 Codex++ 适配层、配对支持、聊天集成或构建验收**。本 Beta 的 Codex++ 工作只在 Android 端。
>
> 上游的 iOS 自动发布 workflow 已在本分支移除；下面的发布说明只描述上游背景，不适用于当前仓库。

<img width="1672" height="941" alt="image" src="https://github.com/user-attachments/assets/5889b3e5-0b15-403d-b901-ba82d2217bf5" />

这是使用 Composable Architecture 编写的 OpenCode V2 原生 SwiftUI 客户端。上方图片是早期产品截图；当前界面请参考原生 review lab。

## 会话界面

会话抽屉是唯一的会话列表。应用会打开上次在已保存服务器上查看的会话（先显示已持久化的记录，再由服务器重新校验）；如果没有记住的会话，则显示草稿。点击抽屉按钮或水平拖动可以打开抽屉：**Pinned** 在上，按你的顺序排列，然后是 **Recents**。列表项带有轻量状态标记：橙色表示需要你输入，蓝色表示未读，运行标记表示 Agent 正在工作。搜索会过滤两组列表；长按可进行 Pin、Read、Mute 和 Delete。底部有 **New Session** 按钮和 Settings。

详情见 [drawer-and-settings.md](docs/drawer-and-settings.md)。

各区域的 Agent 规格索引见 [AGENTS.md](AGENTS.md)。

## 上游构建与测试说明

> 以下为上游说明，未在本分支重新验证；需要 macOS、指定的 Xcode 和模拟器环境。

上游使用租用的 **iPhone 17 Pro Max** 模拟器，部署目标为 iOS 26。`Project.swift` 是项目定义的源文件，`OpenCode.xcodeproj` 由脚本确定性生成，并且不提交到 Git。

```sh
scripts/ensure-project.sh
~/bin/mac-sim-lease -- scripts/test-tier.sh unit    # 也支持 smoke、area <name>、changed
```

`unit` 和 `smoke` 运行 `OpenCodeTests`；加上 `--ui` 可运行 UI 测试层级（见 [TestPlans/README.md](TestPlans/README.md)）。原生交互测试使用 `OpenCodeApprovals` 及其文档中的 fixture/Drive 服务器。请保留已提交的 `Package.resolved`。HotReloadKit 通过 `scripts/hotreload-local.sh` 选择性启用，普通项目不要求检出它。

## 上游 Xcode Cloud 发布流程（当前分支未启用）

上游只通过 Xcode Cloud 构建；原来的 `ios-release.yml` workflow 会在 `ios/` 变化后从 `dev` 创建 GitHub Release，并用 `ios/v*` tag 启动 Xcode Cloud 归档、编号、上传并分发到外部 TestFlight。该 workflow 已在本分支移除，当前仓库没有对应的 iOS 发布流程。

不要直接照搬上游的手动发布说明；如果以后要发布 iOS，需要由维护者重新配置签名、Xcode Cloud 或 TestFlight，并明确批准版本号和组织身份。上游的团队身份和验证规则见 [docs/releasing.md](docs/releasing.md#testflight)。

`ci_scripts/ci_post_clone.sh` 会在严格归档步骤之前用选定的云端 Xcode 解析软件包。TCA 会提供不同工具链对应的 manifest，因此旧本地 Swift 编译器生成的 lockfile 可能缺少新云端编译器需要的依赖。该脚本从已提交的版本固定值开始，报告 Xcode/Swift 版本，并在解析失败时立即退出。比较本地和云端构建结果时，要记得最终使用的是云端依赖图。严格解析默认值只会在对账命令中临时覆盖；随后还会再次严格校验生成的 lockfile，归档仍保留云端严格策略。

## 原生 UI 迭代资料

- [Session lab](scripts/SESSION_LAB.md)：在模拟器中按受控会话检查点逐步运行 SwiftUI 应用。
- [Responsiveness gauntlet](scripts/GAUNTLET.md)：带延迟注入的计时 fixture 和 `GauntletTests`，验证慢网络下会话抽屉与记录仍能跟上。
- [Feature tour](scripts/FEATURE_TOUR.md)：录制 `TourTests` 对真实应用和 gauntlet fixture 的完整走查。
- [Review gallery](tools/session-review/README.md)：捕获截图和视频，并在本地 React 辅助应用中标注。
- [Native UI guidance](docs/native-ui-guidance.md)：按日期整理的 Apple/TCA 研究和实现规则。
- [Native test guide](OpenCodeUITests/README.md)：scheme、fixture 和真实服务器 Drive 抽屉样例。
