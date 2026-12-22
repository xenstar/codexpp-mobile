# Codex++ Mobile — Android Beta Status

[中文](STATUS.md) | [English](STATUS.en.md)

Updated: 2026-12-22

This file separates **implemented and test-covered paths** from **verified real-device behavior**. A checked mock, emulator, or unit-test path is not the same as acceptance on a real Android phone and a real Codex++ desktop.

## Platform support

| Platform | Codex++ adapter | Status |
| --- | --- | --- |
| Android | Yes | Beta; buildable and testable, real-device acceptance incomplete |
| iOS | No | Upstream OpenCode iOS source only; Codex++ pairing, chat, and build validation are not done |

## Implemented and covered by mock/emulator tests

| Area | Evidence level | Remaining gap |
| --- | --- | --- |
| Pairing, connection, clean reopen | Mock/emulator | Full real-phone and desktop matrix missing |
| Thread list and opening threads | Mock/emulator | Real desktop regression run incomplete |
| Unsupported operations hidden or return safe errors | Unit/mock | Recheck after protocol changes |
| Streamed responses, stop, limited approve/reject | Mock/emulator path | Real desktop send/echo still fails in practice; live approval round-trip incomplete |
| Sleep/network switch, stale cache, process restart, revocation, offline uncertainty | Mock/emulator | Real phone network-switch and timing tests remain open |
| Agent/model mapping, restore, empty state | Unit/mock | Changing the desktop's next request is not done or verified |
| Polling/network cadence | Unit/mock | No fair frame benchmark against stock OpenCode |
| Thread status and attention markers | Test-level | Running-state synchronization with a real desktop is still broken |
| Long-thread history, reconnect, restart, server paging | Mock/emulator | Real desktop long threads can still show incomplete history |
| New session draft, first send, drawer entry, stop | Mock/emulator | Real desktop validation pending |

## Known broken or unverified

- **Message sending/echo on real Codex++ desktop setups** can fail or behave inconsistently.
- **Running task state** on the phone does not reliably match the desktop.
- **History completeness** on long real threads still needs verification and fixes.
- **Agent/model selection** does not yet reliably change the model or agent used by the desktop.
- **Real-device acceptance** is incomplete across phone models, Android versions, Windows/macOS desktop combinations, sleep, and network transitions.
- **Revocation and security boundaries** need live tests for expired/replayed pairing codes, revoke behavior, wrong hosts, and local-master-token rejection.
- **Live approvals** for command execution and file changes need a complete desktop round-trip test.
- **Long-history and concurrent-writer tests** are still open.
- **UI smoothness** has no same-device benchmark against the stock OpenCode app yet.

## Intentionally incomplete or out of first-beta scope

- Attachments and file uploads.
- Rich approval responses such as "Always", rejection text, questions/forms, permission grants, and MCP elicitation.
- Notifications and sound.
- OpenTunnel, Cloudflare, and other remote-connection providers.
- WebSocket transport; the current Codex++ event path uses `/api/changes` long-polling.
- Complete HTTPS deep-link intent handling.
- iOS Codex++ implementation.

## Security notes

This is a beta. Do not expose a Codex++ desktop to an untrusted network based on this client's current state. Pair only with your own trusted desktop and a unique, revocable device credential. See [SECURITY.en.md](SECURITY.en.md) for private reporting.
