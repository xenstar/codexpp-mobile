<div align="center">

# Codex++ Mobile (Beta)

Connect an Android phone to a desktop running Codex++ so you can view and continue desktop conversations from your phone. The current Codex++ adapter is an Android Beta.

[![Status: Beta](https://img.shields.io/badge/status-beta-orange.svg)](STATUS.en.md)
[![Platform: Android 13+](https://img.shields.io/badge/platform-Android%2013%2B-3ddc84.svg)](android)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![PRs Welcome](https://img.shields.io/badge/PRs-welcome-brightgreen.svg)](https://github.com/xenstar/codexpp-mobile/pulls)

[中文](README.md) | [English](README.en.md)

</div>

> **Beta warning**
>
> Pairing, thread browsing, and parts of the interaction flow are implemented, but message sending can fail, running state can fall out of sync, history can be incomplete, agent/model selection is unreliable, and the UI still lags. This is not a stable or production-ready client. Testing and pull requests are welcome.

The repository is [`xenstar/codexpp-mobile`](https://github.com/xenstar/codexpp-mobile), used as the Codex++ Mobile project umbrella. **The Codex++ integration is an Android Beta; `ios/` contains upstream OpenCode source and has no Codex++ integration yet.**

<details>
<summary>Table of Contents</summary>

- [Overview](#overview)
- [Platform status](#platform-status)
- [What works and what does not](#what-works-and-what-does-not)
- [Download the test APK](#download-the-test-apk)
- [Build and test from source](#build-and-test-from-source)
- [Contributing](#contributing)
- [Security and privacy](#security-and-privacy)
- [Development priorities](#development-priorities)
- [Credits and license](#credits-and-license)

</details>

## Overview

Codex++ manages conversations and work on the desktop, but it is hard to keep following them after leaving the computer. Codex++ Mobile provides a lightweight mobile entry point:

- Pair a phone with a Codex++ desktop.
- View threads, history, and running state.
- Continue conversations with the essential stop and approval controls.
- Preserve existing behavior for regular OpenCode servers.

This project is a modified fork of the MIT-licensed [OpenCode Mobile](https://github.com/anomalyco/opencode-mobile) with an Android Codex++ protocol adapter. It is not an official OpenCode app and is not an official Codex++ or codex-Relay project.

See [FORK.en.md](FORK.en.md) for fork provenance and scope.

## Platform status

| Platform | Codex++ support | Current state |
| --- | --- | --- |
| Android | Adapter implemented | Beta; buildable for testing, real-device and desktop acceptance is still in progress |
| iOS | Not implemented | Upstream OpenCode iOS source only; Codex++ pairing and chat are not verified |

## What works and what does not

This summary is based on existing unit tests, mock servers, emulator checks, and limited real-environment testing. See [STATUS.en.md](STATUS.en.md) and [backlog.en.md](backlog.en.md) for the evidence breakdown.

| Capability | Current state |
| --- | --- |
| Pairing, manual server entry, connection | Implemented and exercised in mock/emulator paths; full real-device matrix is incomplete |
| Thread list and opening a thread | Implemented and covered by mock/emulator tests; desktop rename, archive, and unarchive now sync through the foreground `/api/changes` poll (no `idle=1`, 20 s timeout) |
| History, restart, reconnect recovery | Multi-batch cursor paging and resumable thread-view frames are mock-tested against the v2.9.16 protocol; view reads and streams wait up to 60 s and failures log method, path, duration, status, and server error text or exception type; real long-thread validation is still pending |
| Live updates for an open thread | While the event stream is active, each open thread keeps one `sync=1` WebSocket with per-frame ack, a ~10 s heartbeat, reconnect after 25 s without a downstream frame, and `have`/`resume`/`lastSeq` resume; older desktops or failed upgrades fall back to HTTP; network diagnostics cover connect, resume, close, fallback, and cache hits without tokens or thread ids; real desktop and network-switch validation is still pending |
| Sending, streaming, stop | HTTP 200 from the send request counts as delivery immediately; a delayed desktop echo only matches a user message that appeared after the send, so older identical text keeps its own id, and nothing is replayed; only ambiguous transport failures read back. Mock-tested; real desktop send/echo validation is still pending |
| Transcript items: tools, search, model change, compaction, images, turn status | `commandExecution`/`fileChange` cards, `webSearch`, `modelChanged`, `contextCompaction`, answered `userInputResponse`, local/inline images (deduped, fetched with `Authorization: Bearer`, 20 MiB cap matching the desktop), external/unsupported images shown unavailable, and interrupted/failed turn notices are mock-tested; Codex++ images with only a desktop path also enter the full-screen viewer, keep the thumbnail while the authenticated thread-image route loads the original, and treat 400/404 as unavailable; unknown future item types are ignored; real desktop rendering is pending |
| Queue: edit, steer, delete, reorder | Reading the queue and adding a queued message work; `add` counts as accepted on HTTP 200, desktop queue ids map to phone message ids and later actions map back; start/update/delete/reorder require full control and are refused before any request otherwise; mock-tested only |
| Command and file-change approvals | Limited approval types only; live desktop round-trip still needs verification |
| Running task state sync | Known unreliable; phone and desktop can disagree |
| Agent / model selection | Display and empty-state handling are tested; changing the desktop's next request is still unfinished |
| Creating a new session from the phone | No fixed title is sent now, leaving auto-title to the desktop's first message; draft, first-send, and stop paths are mock-tested, with real desktop validation pending |
| Sleep, network change, process restart | Covered in mock/emulator tests; testing on real phones is incomplete |
| Permissions, revocation, expiry, replay protection | Not fully verified |
| Attachments, uploads, rich approvals, notifications | Not part of the first beta or still incomplete |
| OpenTunnel, Cloudflare remote access | Pairing `cf` parsing and per-address TLS policy (system CA for public hosts, `fp` only for LAN/tailnet) are implemented and mock-tested; real-device validation is pending |
| UI smoothness | Still slower than the official OpenCode app; no matching on-device benchmark yet |

Background `idle=1` subscription remains out of first-beta scope; foreground open-thread updates now use one persistent `sync=1` WebSocket per thread, with real-device validation still pending. Assistant-message Markdown local images and async `agentMessage` questions are also follow-ups from the maintainer's round-2 review. New phone sessions no longer send a fixed title; auto-title is left to the desktop's first message, but real-desktop validation is still required. See [STATUS.en.md](STATUS.en.md).

The immediate priorities are: **real-device validation of maintainer round-3 fixes (role refresh, queue-id mapping, new-session auto-title, Codex++ path-backed image originals) and the persistent stream, OpenTunnel/LAN live-latency diagnosis, running-state sync, agent/model selection, long-thread loading, and UI smoothness.**

## Download the test APK

Test builds are published under [Releases](https://github.com/xenstar/codexpp-mobile/releases):

- Current published test build: [`v0.9.11-codexpp.1-beta.6`](https://github.com/xenstar/codexpp-mobile/releases/tag/v0.9.11-codexpp.1-beta.6)
- File: `CodexPlusPlus-Android-0.9.11-codexpp.1-beta.6-debug.apk`
- Requirement: Android 13 or newer
- This is a **debug-signed test build**, not a production-signed release; see the known issues above

Install with ADB:

```bash
adb install -r CodexPlusPlus-Android-0.9.11-codexpp.1-beta.6-debug.apk
```

## Build and test from source

Requirements:

- JDK 17
- Android SDK Platform 37
- `JAVA_HOME` and `ANDROID_HOME` configured

Linux / macOS:

```bash
cd android
./scripts/check.sh
./gradlew :app:assembleDebug
```

Windows PowerShell:

```powershell
cd android
.\gradlew.bat :app:assembleDebug
```

The debug APK is written to `android/app/build/outputs/apk/debug/app-debug.apk`.

## Contributing

**Issues and pull requests are welcome.** You do not need to be added as a collaborator first; open a PR from your branch. For larger protocol, security, UI, or architecture changes, open an issue first so the scope can be agreed.

Help is especially welcome in these areas:

- Reproduce bugs on real Android phones and Codex++ desktops.
- Fix message sending, running-state sync, history, and agent/model selection.
- Improve Kotlin / Jetpack Compose, state management, performance, and security boundaries.
- Add tests, benchmarks, and documentation.
- Implement Codex++ support for iOS.

Before opening a PR:

1. Link the relevant [backlog.en.md](backlog.en.md) item or issue.
2. Keep each PR focused on one problem.
3. Add relevant tests and report the commands you ran.
4. State what was verified on a real device or emulator.
5. Never expose pairing links, tokens, cookies, or personal data in issues, PRs, logs, or screenshots.

## Security and privacy

- Report security vulnerabilities privately using [SECURITY.en.md](SECURITY.en.md); do not open a public issue first.
- Never post pairing links, pairing codes, access tokens, cookies, private repository paths, or home/office network addresses.
- The repository has Secret Scanning, Push Protection, branch protection, and private vulnerability reporting enabled. The default branch rejects force pushes and deletions and requires linear history and resolved conversations.

## Development priorities

1. Fix message sending and echo on real desktop setups.
2. Keep running task state aligned with the desktop.
3. Make history complete across long threads, restarts, and reconnects.
4. Fix agent/model selection and verify what the desktop actually uses.
5. Measure and improve scrolling, streaming, and navigation performance.
6. Complete permission, revocation, reconnect, and real-device compatibility testing.
7. Validate the existing OpenTunnel/Cloudflare public entry on real devices, then revisit iOS, notifications, and secondary features.

## Credits and license

- Android foundation: MIT-licensed [OpenCode Mobile / OpenCode](https://github.com/anomalyco/opencode-mobile); the original `LICENSE` and copyright notice are preserved.
- Design reference: [codex-Relay](https://github.com/gronxb/codex-relay) (Apache-2.0); no code from it is bundled in this project.
- This is a community fork and is not affiliated with or endorsed by OpenCode, Anomaly, or the codex-Relay maintainers.

This project is licensed under the [MIT License](LICENSE).
