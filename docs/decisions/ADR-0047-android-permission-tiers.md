# ADR-0047: Android Permission Order and Limits on ADB Grants and Root

- Status: **Accepted** (Owner direction, 2026-12-30)
- Supplements: [ADR-0007](ADR-0007-rootless-first-android.md), which remains in force

## Context

ADR-0007 keeps Android capabilities rootless-first with an optional root surface. It does not say which other permission routes Serea may use, or in what order.

## Decision

### Order of permission routes

1. **Ordinary permissions.** The primary features must work with these alone.
2. **Permissions the user turns on in Settings.**
3. **Named individual permissions granted once over ADB**, for example with `pm grant`. Optional. This is the upper limit for ordinary features.
4. **Root.** Optional, and the last resort.

### Root

- Root is used only for an operation that routes 1–3 cannot perform, and the reason is recorded in the documentation.
- Every other feature works normally without root. Only the feature that needs it reports that it is unavailable.
- Every use requires human approval.
- Only registered, fixed operations are performed. No feature executes arbitrary shell commands.
- On a rooted device, root is still not used for anything routes 1–3 can perform. Serea never switches to root automatically.

### ADB-granted permissions

- The permissions used are kept in the list below. One is added when a feature needs it. The list starts empty.
- No route keeps a process with ADB privilege resident, Shizuku included.
- Device Owner and device administrator are out of scope, even though one ADB command can set them.

| Permission | Feature that needs it | Added |
| --- | --- | --- |
| *(none)* | | |

### Common rules

- No granted permission or root access is used to change a setting that widens Serea's own privileges, such as accessibility, notification access or ADB.
- An operation that uses an ADB-granted permission or root goes through Rust Core's decision and human approval.

## Recording

- `root_requirement` keeps its three values.
- How to express an ADB grant is decided when the first feature that uses one is built.
- No feature that uses root or an ADB grant is implemented now.
