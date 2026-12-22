# Codex++ Android (OpenCode Mobile fork)

This repository is a community Android-focused fork of
[anomalyco/opencode-mobile](https://github.com/anomalyco/opencode-mobile), based on the
`android/v0.9.11` release at commit `4336aa02e4174c05d1c0fdbc519bc9d23b1c8f4e`.

- **Upstream license:** MIT. The original `LICENSE` is kept unchanged.
- **Fork application ID:** `ai.codexplus.mobile` (`ai.codexplus.mobile.debug` for debug builds).
- **Fork version name:** `0.9.11-codexpp.1`.
- **Scope:** add a Codex++ desktop remote-control protocol behind the existing Android
  `OpenCodeClient` surface, while keeping regular OpenCode pairing and routes intact.
- **Status:** Beta. The app is usable for testing, but message delivery, state synchronization,
  history loading, selection controls, performance, and real-device acceptance still have known gaps.
- **Not affiliated with or endorsed by Anomaly or the OpenCode project.**

The iOS app, relay, and shared packages are carried upstream for compatibility, but the active beta
work is focused on the Android client.
