# Codex++ Mobile — Android Beta Status

[中文](STATUS.md) | [English](STATUS.en.md)

Updated: 2026-12-23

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
| Thread list and opening threads | Mock/emulator | List refresh reads every page of both the unarchived and archived dimensions and applies desktop rename, archive, and unarchive state; fixtures cover "archived is not deleted, deleted means absent from both"; the foreground change feed polls `/api/changes` without `idle=1` (20 s timeout) and refreshes views; opening threads still lacks a real-desktop regression run |
| Unsupported operations hidden or return safe errors | Unit/mock | Recheck after protocol changes |
| Streamed responses, stop, limited approve/reject | Mock/emulator path | An HTTP 200 from the prompt POST counts as delivery immediately; a delayed desktop echo only matches a user item that appeared after the send, so older identical text keeps its own id, and a POST is never replayed; only ambiguous transport failures read back and fail closed; `steeringUserMessage` echoes are tested; real desktop send/echo and live approval round-trips remain unverified |
| Transcript items: tools, search, model change, compaction, images, turn status | Unit/mock | v2.9.16 `commandExecution`/`fileChange` cards, `webSearch` (missing/empty query included), `modelChanged` (missing target falls back), `contextCompaction`, answered `userInputResponse` (completed:false placeholders hidden, legacy type-only items shown), local/inline image attachments deduped by normalized path or URL, external `https?://` images and unsupported local extensions kept off the local route and shown unavailable, a 20 MiB image cap matching desktop `MAX_IMAGE_BYTES`, and `turn.status` interrupted/failed notices are fixture-tested; Codex++ attachments with only `codexPlusPath` and a thread id now enter the full-screen viewer, keep the cached thumbnail while fetching the original with Bearer auth from the thread-image route, treat 400/404 as unavailable, and disable save/share until the original is decoded; file cards stay unavailable and real-desktop rendering is unverified |
| Queue: edit, steer, delete, reorder | Unit/mock | Reading the desktop queue is wired; `add` works for any paired role and HTTP 200 counts as accepted even with empty `items`; the desktop queue id is mapped to the phone message id and start/update/delete/reorder map back to the desktop id, while older identical queue rows and echoes keep their own ids; start/update/delete/reorder are refused before any request unless the phone has full control, and a desktop 403 refreshes the role and surfaces the server's error text; real desktop queue push is unverified |
| Effective role refresh after pairing | Unit/mock | `/api/me`, thread `viewerRole`, validated live thread frames, and 403 responses refresh the in-memory effective role; a new pairing is isolated by credential and local denials such as 404 do not add requests; live desktop permission-mode changes remain unverified |
| Sleep/network switch, stale cache, process restart, revocation, offline uncertainty | Mock/emulator | Real phone network-switch and timing tests remain open |
| Agent/model mapping, restore, empty state | Unit/mock | An uncached unprefixed desktop model id is sent back as-is instead of gaining a synthetic `codex/` prefix; changing the desktop's next request is still unverified on a real desktop |
| Polling/network cadence | Unit/mock | No fair frame benchmark against stock OpenCode |
| Thread status and attention markers | Test-level | Running-state synchronization with a real desktop is still broken |
| Long-thread history, reconnect, restart, server paging | Mock/emulator | Multi-batch cursor binding, `keep` append indexing, the empty `prefix` for zero/one-turn threads, clearing the resume cursor when a valid frame omits it, and the `seq=1` fallback are covered by fixtures; view reads and view streams now wait up to 60 s so the desktop's 30 s upstream call and slow public links can finish, and a failed request logs method, path, duration, HTTP status and server error text or exception type to the network log without tokens or query values; real desktop long threads and stale-resume fallback remain unverified |
| Persistent WebSocket stream for an open thread | Unit/mock | While the event stream is active, each open thread keeps one `sync=1` WebSocket; every validated `view`/`delta` frame is acknowledged with `{"ack":<seq>}`, a plain-text `ping` is sent about every 10 s, and a connection with no downstream frame for 25 s reconnects; disconnects resume with `have`/`resume`/`lastSeq`, while a frame or cursor mismatch discards the old baseline and reconnects; older desktops or failed upgrades fall back to the existing one-shot stream/HTTP path; `/api/changes` still handles the thread list and attention sync; bounded `codex++` network logs cover connect, resume, close, frame mismatch, watchdog, fallback, and live-cache hits without tokens or thread ids; real desktop, OpenTunnel/LAN latency, and phone network-switch validation remain open |
| Public OpenTunnel/Cloudflare thread reads | Mock/unit | `cf` origins (including `host:port`) use system CA and hostname verification while `fp` is scoped to LAN/tailnet origins; no real tunnel acceptance run yet |
| New session draft, first send, drawer entry, stop | Mock/emulator | Phone session creation no longer sends a fixed `name`, leaving desktop auto-title behavior to the desktop; real-desktop auto-title and first-send validation remain pending |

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
- Background `idle=1` subscription stays out of first-beta scope; foreground open-thread updates now use one persistent `sync=1` WebSocket per thread (per-frame ack, heartbeat, reconnect/resume, HTTP fallback for older desktops), with real-device validation still pending.
- Assistant-message Markdown local images (`![alt](path)`) are not yet fetched through the thread-image route, and new async question prompts carried on `agentMessage` cannot be answered from the phone yet; both are recorded as follow-up extension points from the maintainer's round-2 review.
- New-session auto-title depends on desktop support: the phone no longer sends a fixed title, but automatic naming on a real desktop is still unverified.
- Complete HTTPS deep-link intent handling.
- iOS Codex++ implementation.

## Security notes

This is a beta. Do not expose a Codex++ desktop to an untrusted network based on this client's current state. Pair only with your own trusted desktop and a unique, revocable device credential. See [SECURITY.en.md](SECURITY.en.md) for private reporting.
