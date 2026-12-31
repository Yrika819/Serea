# ADR-0048: Private Beta May Keep the Authorized Google Account Name on the Device

- Status: **Accepted** (Owner direction, 2026-12-31)
- Changes: the "no account-name persistence" item of the [Private Google Calendar live activation checklist](../security/private-google-calendar-live-activation-checklist.md)

## Context

The Private Beta build kept the selected Google account only in memory. After every restart the Owner had to choose the account again in the Android account picker before reading the calendar.

## Decision

A Private Beta build with OAuth enabled may keep **one value** on the device: the account name of the last successful Calendar authorization.

### What is stored

- Only the account name. It is encrypted with a dedicated Android Keystore key (`serea-private-google-account-v1`) and written to `noBackupFilesDir`, outside Android backup and device transfer. It is never written in plain text and no database is involved.
- It is written only after a real Google account's Calendar authorization succeeds. Choosing an account, a failed authorization, a cancelled consent, and the synthetic accounts write nothing.
- Builds other than Private Beta, and Private Beta builds with OAuth disabled, neither read nor write it.

Persisting tokens, authorization codes, Calendar event content, or consent results stays prohibited.

### When it is removed

- In-app disconnect.
- Google grant revoke, when the revoke starts, whatever Google answers.
- The separate "delete the saved account name" action, which leaves the current connection as it is.
- The value cannot be decrypted or is damaged.
- Play services reports that the account itself cannot be used (`INVALID_ACCOUNT`). Network errors and other temporary failures keep it.
- A later successful authorization with another account replaces it.
- Uninstalling the app or clearing its data.

A failed delete is shown on screen. A delete also stops an authorization that is still running from writing the name back.

### Use after restart

The stored name is shown with a "reconnect with the previous account" button. Startup makes no Google connection, authorization request, token request, or Calendar read. Only the button starts the existing authorization flow, with its existing scope, consent, generation and session checks.

### Exposure

The account name is not written to logs, exceptions, `toString`, saved instance state, Rust Core, chat history, or CI artifacts.

## Unchanged

No new permission (`GET_ACCOUNTS` is not requested) and no new OAuth scope. Gmail stays disabled. This decision does not authorize real OAuth, Google Cloud work, signing, or APK distribution.

## Not verified here

Automated tests use fictional names on the JVM with a test cipher. The Android Keystore behaviour, the real account picker and consent screens, and what Play services returns for an account removed from the device can only be confirmed on a device.
