# OpenCode for Android (Codex++ Android fork)

[中文](README.md) | [English](README.en.md)

This is the Android client written in Kotlin with Jetpack Compose and Material 3
Expressive. Upstream uses the iOS app as the specification for features, flows, copy,
and server contracts; Android provides native visuals. Contributor and agent rules
are in [AGENTS.md](AGENTS.md), and feature parity is tracked in
[docs/parity](docs/parity/README.md).

## About this fork

This is a community fork. The current Codex++ beta integration is Android-only. Read the
repository-root [README](../README.md), [STATUS.md](../STATUS.md), and
[backlog.md](../backlog.md) first for the test APK, current status, and contribution guidance.

The upstream Google Play internal testing, `dev` auto-publish, and signed release workflows
are not enabled in this fork. Do not follow the upstream release documentation directly.

## Contributing

Issues and pull requests are welcome. For larger protocol, security, or UI changes, open an
issue first. Read the root README for the beta scope, privacy rules, and build commands.

## Download and install the test build

Test APKs are published under the repository-root [Releases](https://github.com/xenstar/codex-relay-mobile/releases).

Current test build:

1. Download `CodexPlusPlus-Android-0.9.11-codexpp.1-debug.apk`.
2. On the Android phone, allow installation from the browser or file manager.
3. Install the app and pair it with the Codex++ desktop.

Or install from a computer:

```sh
adb install -r CodexPlusPlus-Android-0.9.11-codexpp.1-debug.apk
```

This is a debug-signed beta test build, not a production-signed release. Uninstall an older
debug build first if its signing key differs.

## Build

```sh
scripts/check.sh                 # assemble, lint, and unit tests for every module (same as CI)
./gradlew :app:assembleDebug     # outputs app/build/outputs/apk/debug/app-debug.apk
```

Requires JDK 17 and an Android SDK with Platform 37.

## License

OpenCode Android is licensed under the [MIT License](../LICENSE).
