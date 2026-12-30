# Personal Beta signing and restricted distribution

Date: 2026-10-22

Status: Candidate implementation. Owner signing, WIF, and Firebase delivery are
**NOT_RUN**; the required GitHub Environment and cloud settings remain Owner
managed.

## Distribution identity and flow

`app.serea.android.beta` is the sole Personal Beta distribution package. The
Gradle `beta` variant pins this ID and refuses packaging unless the Owner
PKCS#12 alias, passwords, certificate SHA-256, and version code validate. The
final APK verifier checks its package ID, version code, APK signature, pinned
certificate, and SHA-256 digest. Before distribution, Firebase's Android app
inventory must map the configured Firebase App ID to the same package ID.

`.github/workflows/android-personal-beta.yml` is manual and runs only for the
exact `main` workflow source in `Yrika819/Serea`. It checks out `github.sha`,
verifies the checkout and workflow ref, confirms the source SHA is reachable
from `main`, then requires every Owner-configured check to have a successful
GitHub Actions check-run on that exact SHA. The job uses the dedicated
`serea-personal-beta` Environment, which must require Owner review and restrict
deployment branches to protected `main`.
Before accessing signing inputs, the workflow queries GitHub's `main` branch
protection API and requires the configured checks, at least one pull request approval,
and rule enforcement for administrators. Missing or unprotected `main` stops the
workflow.

The workflow builds and verifies the Beta APK on the hosted runner. It creates
a GitHub build provenance attestation for the APK digest and sends the verified
APK directly from that runner to one Owner-approved Firebase App Distribution
group only when the manual `distribute` input is `true`. The signed APK is not
uploaded to GitHub Actions Artifacts. The ordinary CI debug APK and this
Owner-signed Beta APK have separate build variants, paths, signing inputs, and
delivery routes. The attestation is public provenance metadata; it does not
contain the APK.

Google authentication uses GitHub OIDC and Workload Identity Federation only.
There is no service-account JSON key input or automatic long-lived-key
fallback. The distribution workflow rejects a missing WIF provider, service
account, Firebase project/app, approved group, or explicit distribution flag.
The signed APK and generated WIF credentials are removed from the runner after
the job.

Version code is the Owner-configured highest previously distributed Beta
version code plus `GITHUB_RUN_NUMBER`. The baseline accounts for installs made
before this workflow was introduced. New workflow runs advance it monotonically;
a rerun attempt is rejected because GitHub reuses the run number. A retry
requires a new manual dispatch, which advances the version code.

## Conditional read-only dependency audit gate (SEC-2)

The manual release workflow has a separate `dependency_audit` job, conditional on
`workflow_dispatch`, protected `main`, and `distribute: true`. It runs on Node 22
with `contents: read` only: no Environment, signing secrets, Firebase/Google
credentials, OIDC permission, or package install/lifecycle execution. Checkout
and Node setup may use the ephemeral read-only GitHub token; the audit helper
scrubs it and all other credentials from the npm subprocess environment. The
helper copies only the exact hash-bound manifest and lock into a private
temporary project, excluding repository `.npmrc`
and `node_modules`, and checks both copies and originals for mutation. It audits
the exact `tools/firebase-distribution/package-lock.json` contents using
`npm audit --json --package-lock-only` against the public npm registry and a
bounded timeout. No explicit `--audit-level`, exception list, or ignored npm
status is used.

The helper validates the package/lock identity, rejects root overrides and
manifest/lock mismatch, binds the result to workflow source and checkout SHA,
lock and manifest hashes, run ID/attempt, Node 22, and a one-hour receipt age.
It validates npm's default `low` exit threshold without overriding it: exit 0
requires no Low-through-Critical findings (zero or Info-only), while exit 1
requires at least one Low-through-Critical finding and a schema-valid report
whose package-severity records and counts agree. High or
Critical produces a distinct security rejection: the valid audit job completes
with `REJECTED_HIGH_OR_CRITICAL`, while the downstream release job is skipped
because it requires `PASS`. Registry failure, timeout, invalid/contradictory
JSON, lock mutation, or missing output fails the audit job; stale/mismatched
receipts fail verification. Those infrastructure/provenance failures also block
the release job. This distinguishes an expected policy denial from broken CI.
Sanitized summaries retain the decision, severity counts, hashes, and run
provenance, not the raw npm report.

For a requested distribution, the protected build/sign/distribute job requires
a successful same-run PASS receipt and verifies it against its checkout before
any signing input, WIF authentication, or Firebase CLI installation. A skipped,
failed, stale, or non-PASS audit cannot start that job, so it cannot reach even
the protected Environment approval gate. `distribute: false` continues to skip
the audit so the existing build-only contract is preserved. No workflow dispatch
was run while implementing this gate.

The candidate lock now uses the official `firebase-tools@15.40.0` release,
whose declared tar range remains `^7.5.21`; the latest tar in that range is
`7.5.24`. A credential-free package-lock-only npm audit against the exact
candidate lock reports **1 High and 14 Moderate**. Thus a distribution request
will be intentionally rejected by this gate until the High finding is removed;
this is not evidence of a completed or safe distribution.

## Signing-key, OIDC, and Firebase CLI confinement (SEC-4)

The existing single-job signed-APK contract is preserved: no signed APK Actions
Artifact, cross-job transfer, or IAM/WIF configuration change was introduced. The
key path is no longer written to `GITHUB_ENV`; only the Gradle build step receives
the runner-temp key path and password variables. The base64 key is scoped to the
materialization step. After APK verification, an `if: always()` step removes the
exact key file and empty private directory before provenance attestation. This
is runner-temp deletion, not a claim of secure overwrite or complete isolation.

The job still has `id-token: write`, required by the existing provenance
attestation and Google Auth steps. `ACTIONS_ID_TOKEN_REQUEST_URL/TOKEN` are
explicitly empty in the other release steps, including signing, package
installation, and Firebase CLI wrapper steps. The Firebase CLI installation
runs in a clean `env -i` environment with lifecycle scripts disabled; it no
longer adds its `.bin` directory to `GITHUB_PATH`. The Firebase CLI child gets
only a minimal runtime `PATH`, private `HOME`, `TMPDIR`, `CI`, and the explicit
`GOOGLE_APPLICATION_CREDENTIALS` file path. The wrapper does not forward
`GITHUB_TOKEN`, GitHub command-file paths, OIDC request variables, signing-key
path/password, Firebase configuration variables, or other inherited runner
environment.

The pinned Google Auth action (`7c6bc770dae815cd3e89ee6cdf493a5fab2cc093`)
creates a `gha-creds-*.json` file in the workspace; upstream source confirms the
WIF credential configuration contains the GitHub OIDC request URL and bearer
request token. The action's post-job cleanup remains enabled. After the Firebase
attempt, a targeted cleanup validates the exact action output path, removes only
that generated file, and clears the exported Google credential variables from
`GITHUB_ENV`; if the explicit cleanup is not reached, the action post-cleanup
still has its path. Credential-file paths are reintroduced only to the app-list
and distribution steps. The app-list command uses `env -i`; the distribution
Python wrapper builds and passes the tested allowlist. The credential file is
necessary to the intended WIF use during those CLI steps, so this remains
in-job confinement—not full job or container isolation.

Only mock/unit and workflow-structure tests were run for these boundaries. No
Owner signing key was accessed; no OIDC token was requested; no Firebase/Google
API, distribution workflow dispatch, or signed build was performed.

## Owner configuration required

Before any signed build, configure `serea-personal-beta` with required reviewers
and a protected branches restriction. Protect repository `main` with the same
required checks listed in `SEREA_REQUIRED_CHECKS_JSON`, at least one pull request approval,
and rules enforced for administrators. Keep signing secrets
and release variables Environment-scoped; do not place them at repository scope.

Required signing secrets:

- `SEREA_ANDROID_PERSONAL_BETA_KEYSTORE_BASE64`
- `SEREA_ANDROID_PERSONAL_BETA_KEYSTORE_PASSWORD`
- `SEREA_ANDROID_PERSONAL_BETA_KEY_ALIAS`
- `SEREA_ANDROID_PERSONAL_BETA_KEY_PASSWORD`

Required signing and repository variables:

- `SEREA_ANDROID_PERSONAL_BETA_CERT_SHA256`
- `SEREA_PERSONAL_BETA_VERSION_CODE_BASELINE`, the highest version code already
  distributed for this package when enabling the workflow
- `SEREA_REQUIRED_CHECKS_JSON`, a JSON array of exact check-run names required
  by protected `main`

For Firebase delivery, additionally configure:

- `SEREA_FIREBASE_DISTRIBUTION_ENABLED=true`
- `SEREA_GCP_WIF_PROVIDER`
- `SEREA_GCP_SERVICE_ACCOUNT`
- `SEREA_FIREBASE_PROJECT_ID`
- `SEREA_FIREBASE_APP_ID`, whose registered package must be
  `app.serea.android.beta`
- `SEREA_FIREBASE_APPROVED_TESTER_GROUP`, a single group alias

Constrain the WIF trust policy to this repository, protected `main`, the
`serea-personal-beta` Environment, and this workflow path. Grant the bound
service account only the Firebase App Distribution permission required to
upload. Keep only Owner-approved people in the tester group. Until these
settings and approval rules are independently reviewed, real signing and
Firebase distribution remain **NOT_RUN**.

## Disposable emulator update guard

PR #92's stricter API 35 ADB guard and mock tests are included. The update test
targets only `app.serea.android.updatecompat`, uses a throwaway PKCS#12 key, and
pins every ADB command to the one verified API 35 QEMU emulator. Negative Mock
ADB cases cover physical, multiple, unauthorized, fake, wrong-API, mismatched
serial, and missing-designation targets. It has no `app.serea.android.demo`
uninstall path. The Beta identity test independently refuses a pre-existing
Beta package and never uninstalls Demo.

The Personal Beta identity emulator job runs after the API 26/API 35
instrumentation job, and its result is part of the Android Required Gate. This
keeps the two full emulator activities sequential in the workflow run.

## Local mock validation

Run the contract checks with:

```sh
python3 -m unittest discover -s tests -p android_firebase_distribution_tests.py
bash tools/test_android_update_compatibility_guard.sh
```

These checks use fake APK tools, a Mock Firebase CLI, and Mock ADB. They do not
use an Owner key, Firebase, Google credentials, or a connected device. They
cover distribution success/failure/authorization denial, WIF failure, exact
source and check-run gates, package/certificate/version/checksum verification,
Firebase package binding, signed APK artifact separation, version-code reruns,
and the protected Environment workflow contract.
