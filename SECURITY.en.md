# Security Policy

[中文](SECURITY.md) | [English](SECURITY.en.md)

## Supported versions

| Version | Status |
| --- | --- |
| `0.9.11-codexpp.1` beta | Security reports accepted on a best-effort basis |

This project is a beta and is not ready for production deployment.

## Reporting a vulnerability

Do **not** open a public issue for a vulnerability or credential leak.

Use GitHub's private vulnerability reporting:

https://github.com/xenstar/codex-relay-mobile/security/advisories/new

Include:

- the affected app version and commit if known,
- Android version and phone model,
- Codex++ desktop version and operating system,
- impact and reproduction steps,
- whether the issue affects pairing, credentials, transport, local storage, approvals, or the adapter's request boundaries.

Redact all pairing links, pairing codes, access tokens, cookies, local usernames, home-directory paths, private repository names, and private network addresses before attaching logs or screenshots.

Do not test against servers or devices you do not own or have explicit permission to test.

## Security model and current gaps

- Device credentials are intended to be scoped to one paired device and revocable.
- The client must not expose local Codex++ endpoints, local master tokens, or privileged desktop operations to an unauthorized phone.
- Expired/replayed pairing codes, revocation, wrong-host handling, and permission boundaries still need real-device acceptance; see [STATUS.en.md](STATUS.en.md).
- Report leaked secrets immediately through private vulnerability reporting. If a secret was committed, rotate it first and then report the affected commit.
