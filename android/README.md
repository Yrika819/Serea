# Serea Android

A Kotlin + Jetpack Compose app. The ordinary debug build is a demo: chat replies are deterministic local responses, the chat screen says no Cloud AI is connected, and Gmail and Calendar show fictional data.

## What the app does

### Implemented

- Chat UI with encrypted on-device conversation history, including deleting one conversation or all history.
- Local Tasks with encrypted records, search, and deadline reminders as local notifications. Reminders need notification permission and can be delayed by power saving.
- Local usage accounting and egress checks in front of the chat model port.

These are exercised by unit and emulator tests, not certified on physical devices.

### Synthetic only

- **Chat replies:** a fictional local demo model; no inference.
- **Gmail and Calendar tabs:** fake, read-only providers in default builds. An item can be handed to the local chat only after an explicit confirmation, and is not sent to Cloud AI.
- **Task proposal demo:** uses an in-memory fake repository, not your tasks.
- **Google authorization panel:** uses a fake gateway in the ordinary build.
- **Calendar and Gmail HTTP adapters:** automated tests use loopback mock servers only. Real access is described below.
- **Embedded Rust Core:** opt-in with `-PsereaEmbeddedCore=true`, limited to the `isolated` variant. It needs Rust, `cargo-ndk`, and NDK 28.2.13676358. Ordinary builds do not compile Rust.
- **Memory:** synthetic fixtures only, behind an additional Embedded Core opt-in.
- **Local on-device model:** an adapter and a diagnostic native runtime exist, but the ordinary chat does not use them.

### Off by default: real Google Calendar read

- Google OAuth and Calendar HTTP are two separate build-time gates in the `privateBeta` variant. Both are off unless explicitly set at build time. The Calendar path is limited to read-only events on the primary calendar.
- The Calendar HTTP gate is an intended change, approved by the Owner in PR #259.
- The Owner reports confirming a real calendar read on 2026-11-23 with Private Beta v44. This is an Owner report and has not been independently verified.
- A gate being available does not authorize using it. See the [activation checklist](../docs/security/private-google-calendar-live-activation-checklist.md).

### Not approved / disabled

- **Real Gmail access.** Not performed. No app screen opens the Gmail HTTP adapter.
- **Live Cloud AI.** General Cloud chat sending is off in code. Settings can store an Ollama Cloud API key only when the Android Keystore key is hardware-backed. A single fixed, public probe prompt is available only in the Embedded Core build, with further confirmations; do not treat it as authorization to contact the provider.
- **Production signing, public distribution, and physical-device operation.** The standing development authorization does not cover these. The `release`, `beta`, and `privateBeta` variants have no checked-in signing configuration.

ADR-0044 and ADR-0045 are still proposed and not ratified.

## Build and checks

Requirements: JDK 17, Android SDK Platform 35, and Android Build Tools 35.0.0. From this directory:

```sh
./gradlew assembleDebug
./gradlew assembleRelease
./gradlew testDebugUnitTest
./gradlew lintDebug
./gradlew assembleIsolatedAndroidTest
```

The Gradle wrapper pins the Gradle version and distribution SHA-256. The debug APK is written to `app/build/outputs/apk/debug/`; the release variant is an unsigned demo APK, not a production release.

## Instrumented tests

Instrumented tests target the `isolated` build type, whose application ID (`app.serea.android.isolated`) is separate from the installed demo app. The test runner refuses to start on a physical or unrecognized device, an unsupported API level, the wrong application ID, or a target that already holds app data.

## Required pull request check

The `Android Emulator Required Gate` job collects the Android build, unit, lint, security, and dependency checks and the isolated instrumentation runs on API 35 and API 26. Missing emulator access or missing test output fails the gate. Changes limited to `docs/` and this file run documentation validation without an emulator. The exact expected tests are listed in [`tools/`](../tools/android-instrumentation-required-tests.txt).

To require this check in GitHub, the Owner opens **Settings → Branches** (or the applicable ruleset), enables **Require status checks to pass before merging** for the target branch, and selects **Android Emulator Required Gate**. The workflow does not change branch protection itself.
