# Security policy

## Supported development status

Serea is an early-stage project. The Rust durable task runtime, Event Bus, and Scheduler are implemented, and the Android app is pre-release. Real Google Calendar read access exists only behind Private Beta build-time gates that are off by default; see the [activation checklist](docs/security/private-google-calendar-live-activation-checklist.md). Real Gmail access has not been performed, and general Cloud AI chat sending is off. Do not use Serea to protect production secrets or authorize real-world side effects.

## Reporting a vulnerability

Please do not publish credentials, exploit details, or sensitive personal data in a public issue. After this repository is public, use GitHub Private Vulnerability Reporting if it is enabled. If that facility is unavailable, open a public issue containing only a brief, non-sensitive request for a private reporting channel. There is no dedicated security email address.

Do not place credentials in issues, pull requests, discussions, or commit messages.
