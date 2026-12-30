# Receiving Code Review Resolution — C09C Settings and Synthetic-Boundary Follow-up

## Resolution Contract

- Report type: `receiving-code-review`
- Resolution ID: `rr-20261204-c09cfix`
- Review chain ID: `rc-20261129-c09c8741`
- Source report ID: `cr-20261129-c09c6a2b`
- Source report path: `docs/reviews/2026-11-29-code-review-report-cr-20261129-c09c-6a2b-g0.md`
- Source scope fingerprint: `sha256:68fb4697f0a9f520cfdf8b27c1e5a8e036d6abaac9b4e029f5dc197fec4ecb52`
- Resolution date: `2026-12-04`
- Worktree branch: `codex/chat-memory-durable-outbox-20261130`
- Source-review target: `c1afd1ad3bcf73da38d95b22ff1ffba17d4c53d3` (PR #277, historical target)
- Resolved implementation target: `bf5af30aa97bffaba4aec1481beeb1cca089b4e1` (Tree `1f225b686562cdf1244c45285e147da779614e2e`, PR #279)
- Resolution status: `F2 and F3 implemented; F4's current Android synthetic path is explicitly fixture-bounded; T1 has behavioral decision coverage; F1 remains an unactivated Owner decision`
- External activity: `No real API key/provider use, billing, OAuth/Google, personal-data egress, production signing/distribution, or physical-device operation. CI provider tests were loopback-only.`

## Source Review

The frozen generation-0 report `cr-20261129-c09c6a2b` was read in full and left unchanged. Its scope was PR #277; this resolution follows the same C-09C issue lineage onto the stacked, still-Draft PR #279. The current implementation target is the exact pushed source SHA and Tree recorded above.

## Disposition Ledger

| Source item | Issue fingerprint | Source severity | Resolution evidence and scope | Verdict |
| --- | --- | --- | --- | --- |
| `F1` | `ifp-sha256:3f178d89cc549cb9fb5578a73e8253e78c9b06e7f2167ef2d00f0c952d488ead` | `Question` | The candidate retains an explicit fixed-probe route that could contact Ollama after a credential is supplied and the user confirms. No credential was entered, no live probe was run, and the downloaded candidate is not egress-firewalled. The retained Owner boundary still requires explicit authorization for real API keys/provider activation. | `Open - Owner decision pending; no live operation performed` |
| `F2` | `ifp-sha256:7f32e60e6b4574cd058e82003bb16233bb9af7137bedd370390077951c8b0b6c` | `Minor` | `pollCloudProbeCatalogStatus` now re-evaluates catalog freshness while Settings remains visible; the screen effect is cancelled when Settings closes. A deterministic test advances the injected clock across the exact expiry and verifies the status changes from ready to not ready. The click/dispatch freshness gates remain in place. | `Fixed` |
| `F3` | `ifp-sha256:eec4fdafa2e19380d6faa3ae86fe7f6a405eee78f9b878223297f2d378c7425f` | `Minor` | `withUsageSnapshotRefresh` reads and publishes the current `UsageSnapshot` from `finally` under `NonCancellable`, including a failed probe. Tests assert daily and monthly counts after success and failure, plus the uncertain reservation count. `MainActivity` wraps the fixed probe with this helper. | `Fixed` |
| `F4` | `ifp-sha256:31adc37273811f4c8e78d4a489055d30316a17188166db7e9ccefff930834040` | `Question` | The Android synthetic worker checks exact fixture text; the development-only exported bridge calls `queue_android_synthetic_text_fixture`, which independently enforces its allowlist. The Android synthetic fixture regression verifies accepted fixtures and rejects other data. The generic core development adapter is not exported through this Android FFI path, and no real/personal Chat content is connected. | `Resolved for the current synthetic Android path by choosing the stronger fixture boundary; any future real-Chat path remains a separate design/review gate` |
| `T1` | `ifp-sha256:56c14f2e69c0acc52e95663c63c217dbca4206b713d50405264649fa78465cd5` | `Minor` | `test_runtime_result_decision_accepts_only_one_passing_test` calls the decision function with passing, zero-test, multi-test, failure-marker, nonzero-exit and duplicate-pass outputs; the implementation also rejects `INSTRUMENTATION_FAILED`. `python3 -m unittest tests.test_cloud_core_ci_artifacts -v` passed 7/7. | `Fixed` |

## Challenges to Source Review

None. F1 is not treated as permission to activate a provider; it remains open under the retained Owner boundary. F4 is resolved only for the currently exposed synthetic Android bridge. No actual personal Chat data path was introduced.

## Verification Record

Evidence is tied to source SHA `bf5af30aa97bffaba4aec1481beeb1cca089b4e1` (Tree `1f225b686562cdf1244c45285e147da779614e2e`) unless otherwise stated.

- `cargo fmt --all -- --check` -> passed.
- Offline `serea-core` tests with feature `p7-memory-integration-dev` -> 19 passed, 0 failed.
- `python3 -m unittest tests.test_cloud_core_ci_artifacts -v` -> 7 passed.
- Temurin 17 `:app:testIsolatedUnitTest` -> full suite passed; targeted freshness and usage-refresh tests passed after their final assertions.
- GitHub Actions run `47298650597`, attempt 2, exact source SHA `bf5af30aa97bffaba4aec1481beeb1cca089b4e1` -> completed successfully. All 46 checks listed by `gh pr checks 279` passed. The branch reports no configured Required contexts via `gh pr checks --required`.
- Android Formal API 26 and API 35 -> each 114 tests, 0 failures, 0 errors, 0 skipped (103 original Required Set + 11 additional tests); API 26 data isolation and API 35 data isolation passed. Android Storage and Emulator, Pixel 7a Reacceptance Bundle, and Android Emulator Required Gate passed.
- Synthetic runtime checks on API 35/4KB: `fixedCloudProbeCrossesRealCoreBeforeLoopbackRequestAndSettlesUsage` 1/1 PASS; `completedChatPersistsHistoryAndUsageAfterCoreGatedLoopbackReply` 1/1 PASS; native-memory process-death/retry evidence PASS. The disposable CI emulator applied IPv4 and IPv6 OUTPUT rejection rules with loopback allowed and performed package cleanup successfully.
- API 26 run attempt 1 failed before the bounded consent-relay diagnostic produced JUnit: Gradle reported unresolved `org.hamcrest:hamcrest-library:1.3` after MavenRepo was disabled by an earlier transient repository error. The diagnostic and full instrumentation statuses were `NOT_RUN`; a separate synthetic process-death harness passed. The result is classified `HOST_INFRA / NOT_RUN`, not `TEST_FAILURE`. Attempt 2 used the unique campaign token `serea-isolated-api26-47298650597-2`, ran the full 114-test suite, and passed. Attempt-1 evidence was preserved separately.
- Owner fixed-probe artifact `serea-c09c-cloud-core-api35-fixed-cloud-probe-47298650597`: independent APK verification confirmed source SHA `bf5af30aa97bffaba4aec1481beeb1cca089b4e1`, build Tree `1f225b686562cdf1244c45285e147da779614e2e`, package `app.serea.android.isolated`, test package `app.serea.android.isolated.test`, exact DEX method, matching signer, and APK hashes. `owner_live_probe=NOT_RUN` and `provider_communication=NOT_RUN`. The APK includes `INTERNET`; its loopback-only cleartext configuration does not block HTTPS egress, and the owner candidate contains no runtime firewall. It was verified but never installed or used.
- The standard `app.serea.android.demo` debug APK in the reacceptance bundle matched SHA-256 `5c69b43471090d95809f973c7c1fd40250cd643c216e112bd8095b31a7e06ea0`, package/version `app.serea.android.demo` / `0.1.0-demo`, and Android Debug signer. It was not installed.
- Shared-storage preflight passed: expected volume UUID/link targets were verified, `android-common check` passed, Gradle logged the configured internal `SEREA_LOCAL_BUILD_DIR`, and Cargo metadata resolved the active target directory to the configured internal output. No local AVD was started or modified.

## Invariants Preserved

- The current Chat/Memory integration remains synthetic-only and uses the explicitly allowlisted fixture boundary; generic real-personal Chat Memory is not enabled.
- Cloud/Core runtime traffic was loopback-only in disposable CI. No real API key, provider activation, billing, Google/OAuth, Gmail, or personal-data egress occurred.
- The Owner candidate is a debug-signed development artifact, not production-signed or distributed. It was not installed.
- No physical device, local AVD, shared SDK mutation, stored user data, or destructive cleanup was used.
- API 26 and API 35 Formal here are 4KB CI configurations. This does not claim the separately known API 35/16KB lifecycle issue or complete S1-01B.
- The PR remains Draft; no Draft-to-Ready transition or merge was performed.

## Next Gate

Perform the terminal generation-1 review for the implementation delta and affected execution chains, linked to this resolution and the frozen source report. Generation 1 is terminal; do not automatically start another receiving-code-review cycle.
