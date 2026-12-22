# Codex++ Mobile — Public Backlog

[中文](backlog.md) | [English](backlog.en.md)

> Last updated: 2026-12-22
>
> This is the sanitized public backlog for the Codex++ Mobile Android beta. It summarizes the work that is safe and useful to share with contributors. Private test logs, credentials, local test-machine paths, and raw evidence are intentionally not included. For the working/not-working evidence summary, see [STATUS.en.md](STATUS.en.md).

## Beta objective

Make the 20 percent of mobile workflow that matters work reliably: **pair securely, view a desktop thread, continue the conversation, stop work when needed, and keep state aligned with the desktop**.

## Platform scope

- **Android:** Codex++ adapter implemented; current beta focus.
- **iOS:** upstream OpenCode source is present, but there is no Codex++ adapter, build validation, or acceptance coverage yet.

## Immediate blockers

These are the issues most worth fixing before adding new features:

- [ ] Sending a message fails on some real Codex++ desktop and phone setups.
- [ ] Running tasks do not reliably appear as active on the phone.
- [ ] Conversation state can diverge from what is actually happening on the desktop.
- [ ] Long threads can load an incomplete message history.
- [ ] Agent and model selection can disagree with the desktop.
- [ ] Scrolling, streaming, and navigation still feel slower than the official OpenCode app.
- [ ] Real-device acceptance is incomplete across Android versions, desktops, and network changes.

## Task board

| ID | Area | Status | Current outcome / next step |
| --- | --- | --- | --- |
| CPM-1 | Stock OpenCode Android protocol trace | Done | Pairing, authentication, event, and session requests were recorded with sanitized fixtures. |
| CPM-2 | Map Codex++ desktop sessions to phone operations | In progress | Route mapping and sanitized fixtures are recorded; the final acceptance gate remains open. |
| CPM-3 | Test the unmodified Android app with Codex++ | In progress | The fork decision is documented; the final acceptance gate remains open. |
| CPM-4 | Implement the Android connection path | In progress | Codex++ adapter and server guards are implemented; real phone and desktop acceptance still needs work. |
| CPM-5 | Device permissions and revocation | In progress | Adapter-level boundaries exist; expiry, replay, host, role, and live revocation enforcement still need validation. |
| CPM-6 | OpenTunnel remote access | Planned | Not started. Revisit after the core local/LAN flow is stable. |
| CPM-7 | Cloudflare and private connection options | Planned | Not started. Must preserve trusted endpoints and device permissions. |
| CPM-8 | Continue conversations and handle approvals | In progress | Send, stream, stop, and limited approval paths exist; real-world sending and approval behavior still need fixes and verification. |
| CPM-9 | Sleep and network recovery | In progress | Reconnect, revocation, and recovery paths are covered in mock/emulator tests; real phone sleep and network-change testing remains. |
| CPM-10 | Notifications | Deferred | Intentionally outside the first beta scope. Focus on connection, sending, and state sync first. |
| CPM-11 | OpenTunnel vs Cloudflare benchmarks | Planned | Not started. |
| CPM-12 | Windows and Android acceptance tests | In progress | Mock/emulator checks exist; real desktop and phone acceptance is incomplete. |
| CPM-13 | Agent and model selection | In progress | Mapping and empty-state handling exist, but real desktop selection remains unreliable and needs verification. |
| CPM-14 | UI smoothness and performance | In progress | Polling cadence has been examined; a fair debug-vs-release frame benchmark against OpenCode is still missing. |
| CPM-15 | Match app state to desktop state | In progress | Thread status and attention markers were improved in tests; running-task synchronization is still broken in real use. |
| CPM-16 | Complete conversation history | In progress | Reload and restart paths are covered in tests; real desktop history completeness still needs verification. |
| CPM-17 | Create a new session from the phone | In progress | The mock-tested flow exists; real desktop validation and bug fixing remain. |

## How contributors can help

Pick one of the immediate blockers or a CPM task and open an issue or pull request. High-value contributions:

- Reproduce a bug on a real phone and real Codex++ desktop.
- Add a focused failing test before fixing a protocol or state bug.
- Improve message send/echo and running-task synchronization.
- Benchmark the current build against the official OpenCode app.
- Improve connection recovery after sleep, Wi-Fi changes, and credential revocation.
- Improve this backlog by splitting vague items into testable issues.

When opening a pull request:

1. Link the relevant CPM item or issue.
2. Keep the change focused.
3. Include tests where practical.
4. State which real-device or emulator checks were run.
5. Remove pairing links, tokens, cookies, personal paths, and private screenshots.

## Privacy rule

This repository is public. Do not paste raw logs or screenshots that contain:

- pairing codes or pairing links,
- access tokens, cookies, or API keys,
- local usernames or home-directory paths,
- private repository names,
- home or office IP addresses,
- personal email addresses or account details.
