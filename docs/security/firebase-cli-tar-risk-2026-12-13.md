# Firebase CLI `tar` dependency risk assessment — 2026-12-13

**Status: PARTIAL — unresolved high-severity dependency remains.** This is a supply-chain assessment, not approval to override the Firebase CLI dependency or to use Firebase services.

## Scope and live baseline

- Refreshed `2026-12-13T13:14:11Z`: GitHub `main` is `9e4da862e2c9b93731ad04def7ed83888fc6f689` and has **35 open Dependabot alerts: 22 high, 12 moderate, 1 low**. This supersedes the earlier 34-alert snapshot in this file; the live default-branch count is separate from the candidate lock audit.
- The active PR #284 candidate lock `tools/firebase-distribution/package-lock.json` has SHA-256 `ddd136fb505a57fbe0aadfc18e9fbb6fce9cd0ed5ee2d207a37c0494799c9017`. Its root versions are `firebase-tools@15.39.0`, `ws@8.23.2`, `cross-spawn@7.1.2`, and `tar@7.5.24`.
- `main` still has `firebase-tools@15.34.1`, `ws@8.22.0`, `cross-spawn@7.0.6`, and `tar@7.5.22`. Open PR #282 (ws) and #283 (cross-spawn) remain unchanged. The candidate lock already contains those dependency updates; neither Dependabot PR was merged or closed by this work.
- `firebase-tools@15.39.0` is still the registry latest and declares `tar: ^7.5.21`; `tar@7.5.24` is still the latest release in that range. A fresh `npm audit --omit=dev --package-lock-only --json` against the unchanged candidate lock reports 15 package findings: **1 high, 14 moderate**. The high `tar` aggregate affects `<=8.0.1` and includes archive parsing/DoS and extraction path/symlink advisories. The current in-range lock is still affected. This assessment does not call it safe.
- The same audit reports the affected locked `google-gax@5.0.8` and `gcp-metadata@8.1.4`; these are the latest versions in the Firebase CLI's current major ranges (`google-gax@5`, `gcp-metadata@8`). The metadata lists fixes through an out-of-range major/root CLI downgrade, not a compatible in-range patch. No override or lock change was made.
- Rechecked PRs #282 (`ws`) and #283 (`cross-spawn`): both remain OPEN against main; this work did not merge, close, or rewrite either. Their updated versions are already present in the PR #284 candidate lock.

## App Distribution command-path trace

The official npm tarball `firebase-tools-15.39.0.tgz` (SHA-256 `37151e3aa2883d74b413c217c2a170b0b8149bd4e586caadcdd9d1fefe275249`) was inspected without executing package code. `lib/commands/appdistribution-distribute.js` constructs a `Distribution` from the supplied APK/AAB and uploads it through `AppDistributionClient`; the distribution implementation streams the file with `fs.createReadStream`. A static scan of its 78-module local CommonJS dependency closure found no `require("tar")` or other direct tar import. The only direct `require("tar")` found in the Firebase CLI package source was `lib/deploy/apphosting/util.js`, which calls `tar.create` for App Hosting archive creation; this is a different command path and is not an App Distribution archive-extraction call.

This static source review narrows the direct path for `appdistribution:distribute`, but it does not remove the vulnerable dependency from the CLI tree or prove every dynamic/third-party path safe. No authenticated command, Firebase API request, app upload, billing operation, or production distribution was performed.

## Isolated compatibility/security experiment

An isolated copy tested the out-of-range `tar@8.1.7` override under verified x64 Node `v22.23.5` / npm `10.9.9`; no repository lockfile or product dependency was changed. Installation used `npm ci --ignore-scripts --no-audit --no-fund` with Firebase/Google/npm/GitHub credential variables cleared and telemetry disabled.

- `firebase --version`, `firebase --help`, and `firebase appdistribution:distribute --help` passed; expected App Distribution help flags were present.
- A valid archive round-trip passed. `../` traversal, symlink-pivot escape, and a malformed strict-mode archive were rejected without outside writes.
- Audit changed from 1 high + 14 moderate with locked `tar@7.5.24` to 0 high + 14 moderate with isolated `tar@8.1.7`. Moderate advisories remain, and this is compatibility evidence only—not an accepted product override.

Detailed evidence is preserved under `/private/tmp/serea-tar8-compat-20261212T143359Z-x64/` (`experiment-summary.md`, provenance, help outputs, baseline/candidate audit JSON, installed-tree record, and `tar8-security-smoke.log`). The inspected npm package source is preserved under `/private/tmp/serea-firebase-tools-src-BoLSJe/`.

## Mitigation and revisit condition

- Keep the candidate at the latest declared in-range `tar@7.5.24`; do not add a force override, alter `package-lock.json`, or use the vulnerable extraction APIs on untrusted archives.
- Keep any future Firebase CLI invocation limited to the approved CLI command and trusted local artifacts, on an ephemeral runner with minimum credentials. This task did not run the authenticated distribution command.
- Revisit when upstream `firebase-tools` declares a semver range that resolves to a `tar` release fixing the affected advisories, or after separate explicit Owner approval for an out-of-range major override. Before changing the product lock, rerun Node 22 `npm ci` without scripts, the offline Firebase/App Distribution CLI contract, archive traversal/symlink/malformed-input tests, and same-HEAD CI; require the high finding to be absent and reassess all residual moderate findings.

Until one of those conditions is met, the Firebase CLI dependency remains **PARTIAL / unresolved high**, and neither the branch nor the distribution toolchain is described as safe.
