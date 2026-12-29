# Serea — Repository Agent Guide

This file is the repository entry point for coding assistants and review agents. It is a **navigation and safety guide**. The current authorization and development operating model are in [Owner Decision: Serea Development Operating Model (2026-11-28)](docs/decisions/OWNER-2026-11-28-DEVELOPMENT-OPERATING-MODEL.md); follow that decision over conflicting historical guidance.

## Read first

1. **[Owner Decision: Serea Development Operating Model (2026-11-28)](docs/decisions/OWNER-2026-11-28-DEVELOPMENT-OPERATING-MODEL.md)** — effective development authorization, rationalized stops, campaign policy, completion policy and retained boundaries.
2. [Current Personal Beta Roadmap (2026-11-12)](docs/roadmaps/2026-11-12-personal-beta-roadmap.md) — historical phase map and delivery context; check current Owner decisions before applying old deadlines or stop conditions.
3. [Existing G10–G15 Execution Plan](docs/g9/g10-execution-plan.md) — original phase boundaries and release-critical path.
4. [Personal Beta Scope](docs/g9/beta-scope.md) — P0 / P1 / P2 and Demo Beta distinction.
5. [Owner Decision Ledger](docs/plans/2026-10-26-personal-beta-owner-decision-ledger.md) — historical approval categories; newer explicit decisions take precedence.
6. Relevant `SECURITY.md`, `docs/decisions/` ADRs and touched subsystem tests.

At session start, **fetch main and target PR status from GitHub**. SHA values and dated check results in documents are snapshots, not evergreen facts.

## Current handoff snapshot (2026-12-29 UTC)

- Canonical main `9e4da862e2c9b93731ad04def7ed83888fc6f689`; Tree `7107843920288d92e256336614dda6610570fda7` (through PR #260, 2026-11-23).
- **Current development is on `integration/phase-p-foundation-quality-commit-20261211`, not on main** (Owner statement, 2026-12-29). At `eb335aaa9c474ac21cee714801c62d405867747b` (Tree `decbaf40c76cd6eb85687f2e2d99ed0ac68a51f4`) it contains main and is 370 commits ahead. None of that is on main.
- The path to main is a stack of open Draft PRs: #277 ← #278 ← #279 ← #280 ← #281 (Phase N) ← #284 (Phase P, whose head is the integration branch). The older Serea v1.3 Draft PRs (#261–#276) are also still open.
- Merged into the integration branch on 2026-12-29: #287 (README status), #288 (clippy on Rust 1.101), #289 (current-state Calendar docs), #290 (user-unlock probe in the boot reconcile CI job).
- Open CI problem: `task-reminder-boot-reconcile-os` passed on #290's head and then failed on `eb335aa`, which has the same tree: no alarm had been restored after the reboot. This is a test-body failure and its cause is not yet established.
- Draft PR #291 retries a 16 KB Embedded Core job once when system_server dies before the test. Its current state must be fetched from GitHub.
- Real Google Calendar read exists only behind Private Beta build-time gates that are off by default (HTTP gate approved in PR #259). The Owner reports one real read on 2026-11-23 with Private Beta v44; this was not independently verified, and it is not a standing authorization. Real Gmail access has not been performed, and general Cloud AI chat sending is off.
- H4-A is complete through merged PR #234. PR #232 remains **open and not merged** (not Draft); do not change it. PR #231, #233 and #236 (H4-B) are merged.
- This is a dated handoff snapshot. Fetch GitHub before acting and distinguish current state from historical snapshots in the roadmap.

## Hard boundaries

- Within the effective Owner decision, do not add a second design/implementation approval gate for reversible assigned-branch development. That decision does not authorize Draft→Ready, main merge, real OAuth/Google Cloud access, real AI activation, personal-data/credential transmission, unapproved billing, production signing/distribution, physical-device operations or irreversible deletion.
- **Never** infer approval for those retained boundaries from a roadmap milestone, issue, previous PR, or passing CI. Require a fresh, explicit Owner instruction. This file itself grants no such approval.
- Do not bypass GitHub branch protection, disable Required checks, force-push or overwrite the Owner's working tree. Favor isolated branches and **Draft PRs**.
- **Public remains safe and Fake-first**. Google OAuth is allowed only in the Owner-controlled Private build after approval. Private Preview currently uses Fake Calendar even with a real-OAuth build flag. Do not treat a compiled code path as activated.
- Primary Calendar real reads (once separately authorized) must use `calendarId=primary`, events-read-only scope only, and reject nonprimary/CalendarList access **before** authorization, token acquisition and HTTP. Keep normal Demo multi-calendar fixtures working.
- Google-origin and other nonpublic data must never be sent automatically to Cloud AI. Maintain Egress-before-Usage-before-Dispatch, durable accounting, token/credential redaction and fail-closed authorization.
- Gmail real `gmail.readonly` remains disabled until separate Restricted Scope / privacy / Owner review.
- An unapproved AI provider remains Demo/Fake; label it honestly.
- Do not access, delete or reset personal device data without an explicit, tightly scoped Owner authorization.

## Testing and reporting

For changes affecting Android / OAuth or release gates: retain API 26/35 Formal, Required 4 checks, Private/Public variant isolation, Unit/Integration/Security, RustSec, Native Platform, SQLite portability and Git identity (as applicable). Keep test counts and failure assertions intact; distinguish `NOT_RUN`, `NOT_DELIVERED`, `DELIVERED_REJECTED`, `HOST_INFRA`, `TEST_FAILURE`.

### What blocks a merge, and what to do when CI fails (Owner rules, 2026-12-29)

The Required checks are `Linux fast checks`, `Linux stable full validation`, `Linux MSRV 1.89.0` and `Android Emulator Required Gate`. The gate does not include the `Android Embedded Core Runtime` jobs, so read their results separately.

1. Only two things block a merge: a failure of one of the 4 Required checks, and a failure of a Serea test body.
2. An environmental failure before the test body starts (for example a macOS runner that was never acquired, or a system_server crash) may be re-run **once**. If it fails again, record it as `HOST_INFRA` / `NOT_RUN` and move on. Never report it as success. A failure that cannot be judged is **not** treated as environmental.
3. After two failures at the same place, do not re-run; investigate the cause from the evidence.
4. Repairing CI itself gets at most **2 additional pushes per PR**. If it is still not fixed, record it in an Issue, park it and return to the product work.
5. While CI runs, carry on with the next work that does not depend on it.
6. Never get a pass by deleting tests, loosening expected values or removing a check from the Required list.

Merging, leaving Draft and changing main still require the Owner's approval, as under Hard boundaries.

### Reporting

Before claiming DONE, report exact PR, HEAD, Tree, same-SHA check runs, independent review (separate from GitHub APPROVED), any non-Required failures, and outstanding Owner decisions. End with `DONE`, `READY_FOR_OWNER_REVIEW`, `PARTIAL`, or `BLOCKED` based on actual evidence.
