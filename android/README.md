# OpenCode for Android（Codex++ Android 分支）

[中文](README.md) | [English](README.en.md)

这是使用 Kotlin、Jetpack Compose 和 Material 3 Expressive 编写的 Android 客户端。
上游以 iOS 应用作为功能、流程、文案和服务端协议规格，Android 端提供原生视觉。
贡献者和 Agent 规则见 [AGENTS.md](AGENTS.md)，与 iOS 的功能对照见
[docs/parity](docs/parity/README.md)。

## 当前分支说明

本仓库是社区分支，当前 Beta 的 Codex++ 适配只针对 Android。测试 APK、当前状态和贡献方式请先阅读根目录 [README](../README.md)、[STATUS.md](../STATUS.md) 和 [backlog.md](../backlog.md)。

上游的 Google Play 内测、`dev` 分支自动发布和签名发布流程在本分支没有启用；不要按上游发布文档直接操作。

## 参与贡献

欢迎提交 Issue 和 Pull Request。较大的协议、安全或界面改动请先创建 Issue 讨论。提交前请先阅读根目录 README 中的 Beta 范围、隐私规则和构建命令。

## 下载与安装测试版

测试版 APK 发布在根仓库的 [Releases](https://github.com/xenstar/codex-relay-mobile/releases)。

当前测试构建：

1. 下载 `CodexPlusPlus-Android-0.9.11-codexpp.1-debug.apk`。
2. 在 Android 手机上允许浏览器或文件管理器安装未知来源应用。
3. 安装后配对 Codex++ 桌面端。

也可以通过电脑安装：

```sh
adb install -r CodexPlusPlus-Android-0.9.11-codexpp.1-debug.apk
```

这是 debug 签名的 Beta 测试包，不是生产签名版本；如果之前安装的是不同签名的调试包，需要先卸载旧版本。

## 构建

```sh
scripts/check.sh                 # 所有模块的 assemble、lint 和单元测试（与 CI 相同）
./gradlew :app:assembleDebug     # 输出 app/build/outputs/apk/debug/app-debug.apk
```

需要 JDK 17 和包含 Platform 37 的 Android SDK。

## 许可证

OpenCode Android 使用 [MIT License](../LICENSE)。
