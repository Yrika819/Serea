# ADR-0049: OpenAI-Compatible Connection and What It May Send

- Status: **Accepted** (Owner direction, 2026-12-31)
- Related: the egress rules of [ADR-0045](ADR-0045-android-phase2-encrypted-history-and-cloud-probe.md)

## Context

The Ollama Cloud free tier is gone and another provider has not been chosen. Serea needs a connection format that makes changing providers cheap, and a rule for what an external model may receive.

## Decision

### Owner decisions

- Serea supports the OpenAI-compatible Chat Completions format so that the provider can be changed.
- **Earlier turns of the same conversation may be sent to an external AI.** Other conversations, Memory, the task ledger, and anything derived from Gmail or Calendar are not sent.
- Stage 8-1 uses only a test server on the device (loopback). Nothing is sent outside the device.

### What is sent

The typed input of this send, and earlier **question and answer pairs** of the same conversation that are all of the following:

- both sides completed, and still stored;
- stored source lineage holding only typed text (`USER_AUTHORED`) and model output (`MODEL_OUTPUT`);
- newest first until a pair no longer fits, then sent oldest first. A pair is never split or clipped.

The input and the history together are at most 16 KiB of UTF-8, and the history stays within the existing 4,096-character context limit of the egress check. The input is never clipped; if it does not fit alone, nothing is sent. An input derived from Google data still refuses the whole send.

### What is not sent

Turns with `GMAIL`, `CALENDAR`, `MEMORY`, `DEVICE` or `UNKNOWN` anywhere in their lineage, the partner of such a turn, turns classified as personal or more sensitive, turns of other conversations, failed, cancelled, unknown-outcome, unfinished or deleted turns, thinking or reasoning text, and any key.

### Destinations and keys

- A destination is registered in code as an ID, a fixed HTTPS URL, a model and limits. No screen or setting takes a URL. The egress check accepts only an exact match.
- A key is bound to one destination ID. The stored Ollama key cannot be read by another adapter.
- Registering a real provider is a later, separate decision.

### Not decided here

Stage 8-1 treats the typed text and the selected turns as public **only for loopback**. It does not decide how a send that leaves the device is classified, and that handling must not be reused for one. External dispatch stays disabled (`GENERAL_EXTERNAL_DISPATCH_ENABLED = false`).

## Consequences

- The adapter can only be built for a loopback address, and the composition that declares the input public is test code. No APK behaves differently.
- Sending outside the device needs new Owner decisions first: the provider, the classification rule and the consent wording for history, the key's entry and storage, limits and price, and lifting the dispatch gate.
