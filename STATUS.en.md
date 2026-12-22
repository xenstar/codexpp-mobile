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
| Pairing, connection, clean reopen | Mock/emulator | The `cf` public entry (including a custom port) is parsed and paired without a pin; pasted pairing text keeps public origins marked so the LAN `fp` is never applied to them; full real-phone and desktop matrix missing |
| Thread list and opening threads | Mock/emulator | List refresh reads both unarchived and archived dimensions; fixtures cover "archived is not deleted, deleted means absent from both"; opening threads still lacks a real-desktop regression run |
| Unsupported operations hidden or return safe errors | Unit/mock | Recheck after protocol changes |
| Streamed responses, stop, limited approve/reject | Mock/emulator path | Delayed trimmed read-back, `steeringUserMessage` echoes, and no POST replay are tested; send confirmation now polls a plain GET instead of repeatedly opening WebSockets; real desktop send/echo and live approval round-trips remain unverified |
| Sleep/network switch, stale cache, process restart, revocation, offline uncertainty | Mock/emulator | Real phone network-switch and timing tests remain open |
| Agent/model mapping, restore, empty state | Unit/mock | An uncached unprefixed desktop model id is sent back as-is instead of gaining a synthetic `codex/` prefix; changing the desktop's next request is still unverified on a real desktop |
| Polling/network cadence | Unit/mock | No fair frame benchmark against stock OpenCode |
| Thread status and attention markers | Test-level | Running-state synchronization with a real desktop is still broken |
| Long-thread history, reconnect, restart, server paging | Mock/emulator | Multi-batch cursor binding, `keep` append indexing, the empty `prefix` for zero/one-turn threads, clearing the resume cursor when a valid frame omits it, and the `seq=1` fallback are covered by fixtures; real desktop long threads and stale-resume fallback remain unverified |
| Public OpenTunnel/Cloudflare thread reads | Mock/unit | `cf` origins (including `host:port`) use system CA and hostname verification while `fp` is scoped to LAN/tailnet origins; no real tunnel acceptance run yet |
| New session draft, first send, drawer entry, stop | Mock/emulator | Real desktop validation pending |

## Known broken or unverified

- **Message sending/echo on real Codex++ desktop setups** still needs acceptance after the v2.9.16 delayed-read-back changes.
- **Running task state** on the phone does not reliably match the desktop.
- **History completeness** on long real threads still needs verification after the pagination fixes.
- **Agent/model selection** does not yet reliably change the model or agent used by the desktop.
- **Real-device acceptance** is incomplete across phone models, Android versions, Windows/macOS desktop combinations, sleep, and network transitions.
- **Revocation and security boundaries** need live tests for expired/replayed pairing codes, revoke behavior, wrong hosts, and local-master-token rejection.
- **Live approvals** for command execution and file changes need a complete desktop round-trip test.
- **Real desktop long-history, delayed-echo, concurrent-writer, and network-switch tests** are still open; the current evidence is fixture-based.
- **UI smoothness** has no same-device benchmark against the stock OpenCode app yet.

## Intentionally incomplete or out of first-beta scope

- Attachments and file uploads.
- Rich approval responses such as "Always", rejection text, questions/forms, permission grants, and MCP elicitation.
- Notifications and sound.
- Other remote-connection providers beyond the existing Codex++ OpenTunnel/Cloudflare entry.
- A continuous background WebSocket event subscription; resumable WebSocket reads cover thread views while the session-list event feed still uses `/api/changes` long-polling.
- Complete HTTPS deep-link intent handling.
- iOS Codex++ implementation.

## Security notes

This is a beta. Do not expose a Codex++ desktop to an untrusted network based on this client's current state. Pair only with your own trusted desktop and a unique, revocable device credential. See [SECURITY.en.md](SECURITY.en.md) for private reporting.
