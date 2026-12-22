# Codex++ Android (Beta)

[中文](README.md) | [English](README.en.md)

**Codex++ Android** is an open-source beta Android client for connecting a phone to a desktop running Codex++ so you can view and continue desktop conversations from your phone.

The project is based on the MIT-licensed [OpenCode Mobile](https://github.com/anomalyco/opencode-mobile) app and adds a Codex++ protocol adapter. It is not an official OpenCode app or an official Codex++ project.

> **Beta status**
>
> Pairing, thread browsing, and some interactions work today, but there are still many known bugs. This is not yet a stable or production-ready client. Real-world testing has already exposed failed message sends, running-task state that does not sync, incomplete conversation history, unreliable agent/model selection, and UI lag. Reproducible reports and pull requests are welcome.

## Why this project exists

Codex++ manages conversations and work on the desktop, but it is difficult to keep an eye on running work or continue a conversation after leaving the computer. Codex++ Android aims to provide a focused mobile entry point:

- Pair securely with a Codex++ desktop once.
- View desktop conversation lists and message history.
- Continue existing conversations, with the essential stop and approval controls.
- Keep task state consistent between the phone and desktop.
- Preserve existing behavior for regular OpenCode servers.

The project follows a Pareto-first approach: **pair, view, continue a conversation, and keep state in sync**. Notifications, sounds, and secondary features are not priorities until the core flow is reliable.

## Current implementation

The code currently includes the following paths. They have been exercised against a mock server and Android emulator, but validation against real desktop setups and a wider range of phones is still in progress.

- QR-code, pairing-link, and manual server setup.
- Codex++ thread listing and thread opening.
- History loading, reconnect recovery, and process-restart recovery.
- Message sending, streamed updates, and stop handling.
- Limited command-execution and file-change approvals.
- Mapping of Codex++ models, agents, permission modes, and collaboration modes.
- Creating a new session from the phone.
- Reconnect, credential revocation, and insufficient-permission handling.
- Safe errors or hidden entry points for unsupported OpenCode features.

## Known issues

The beta currently has these confirmed or still-unverified problems:

- **Message sending can fail.** Some real Codex++ desktop and phone combinations do not send or echo messages correctly.
- **Running state is out of sync.** Work already running on the desktop may not appear as active on the phone, or may show a different state.
- **History can be incomplete.** Long conversations may still lose or misorder messages after switching threads, restarting, or reconnecting.
- **Agent/model selection is unreliable.** The selected value may not match what the desktop actually uses.
- **The UI can feel slow.** Scrolling and streaming are not yet at parity with stock OpenCode, and debug builds make the gap more visible.
- **Attachments, uploads, rich approvals, and notifications are unfinished.** They are outside the first stable-release scope.
- **Connection and sync behavior still needs work.** Real-time events, polling, concurrent writers, and recovery after sleep or network changes need more validation.

## Download and testing

No stable APK is available yet. Verified test builds will be published under [Releases](https://github.com/xenstar/codexpp-android/releases).

App details:

- App name: `Codex++ Android`
- Release package: `ai.codexplus.mobile`
- Debug package: `ai.codexplus.mobile.debug`
- Current version name: `0.9.11-codexpp.1`
- Requires Android 13 or newer

To build locally:

```bash
cd android
./scripts/check.sh
./gradlew :app:assembleDebug
```

On Windows PowerShell:

```powershell
cd android
.\gradlew.bat :app:assembleDebug
```

Requirements:

- JDK 17
- Android SDK Platform 37
- `JAVA_HOME` and `ANDROID_HOME` configured

The debug APK is written to `android/app/build/outputs/apk/debug/app-debug.apk`.

Install it on a connected phone:

```bash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

## Contributing

**We need contributors.** The project has strong potential as an OpenCode-style mobile experience, but there is still substantial protocol, synchronization, performance, and real-device compatibility work to do.

Help is especially welcome in these areas:

- Reproducible bug reports with phone model, Android version, Codex++ desktop version, and exact steps.
- Kotlin / Jetpack Compose fixes for UI, state management, performance, and accessibility.
- Codex++ protocol, reconnect, streaming, and concurrency fixes.
- Real-device testing across Android phones and desktop operating systems.
- Documentation, translations, and test tooling.

How to contribute:

1. Search existing issues first.
2. Small fixes can go straight to a pull request.
3. For larger protocol, UI, or architecture changes, open an issue first so the scope can be discussed.
4. Keep each pull request focused on one problem and add tests where practical.
5. Run the relevant tests and build command before submitting.

**Privacy warning:** Never include pairing links, pairing codes, access tokens, cookies, private repository paths, home or office network addresses, or other personal information in issues, logs, screenshots, or pull requests. Redact all shared screenshots and logs.

## Development priorities

Current priority order:

1. Fix message sending and echo on real desktop setups.
2. Keep running task state aligned with the desktop.
3. Make history complete across long conversations, restarts, and reconnects.
4. Fix agent/model selection mismatches.
5. Measure and improve scrolling, streaming, and navigation performance.
6. Complete permission, revocation, reconnect, and real-device acceptance testing.
7. Revisit remote connectivity, OpenTunnel, Cloudflare, and notifications later.

See [backlog.md](backlog.md) for the public task list.

## Credits and license

The Android foundation comes from the MIT-licensed [OpenCode Mobile / OpenCode](https://github.com/anomalyco/opencode-mobile). The original `LICENSE` and copyright notice are preserved.

Thanks to [codex-Relay](https://github.com/gronxb/codex-relay) (Apache-2.0) for its open-source mobile remote-control and pairing design reference. No code from it is bundled in this project.

This is a community fork and is not affiliated with or endorsed by OpenCode, Anomaly, or the codex-Relay maintainers.

This project is licensed under the [MIT License](LICENSE).
