# Synthetic completed-turn outbox foundation

This Draft work builds on PR #278. It is **not** a completed Memory pipeline and is not enabled by the normal Chat composition.

- A Room version 6 migration adds an identifier-only completed-turn table. The DAO can insert an event in the same transaction as the assistant message and user completion, only when explicitly requested by the caller. Default is off; no production Memory consumer or real-data activation is wired.
- Deleting a conversation or all history removes its queued event rows in the same transaction. This does not establish safety against a concurrently running external processor; no such processor exists here.
- Two Android instrumentation tests cover duplicate event insertion rollback and synthetic file database close/reopen plus deletion. They compiled locally with Temurin 17; instrumentation has **not** been run and close/reopen is not a process-kill test.
- Missing: durable scheduling/claiming, retry classification, idempotent downstream acknowledgment, bounded capacity, deletion and Forget fencing during in-flight work, process-death testing, UI-independent complete processing, actual Memory extraction/context, and E2E. No Phase B–E completion is claimed.
