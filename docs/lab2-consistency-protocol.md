# Proposed Lab 2 consistency protocol

Both developers must approve this protocol before peer-facing implementation. The [REST contract](lab2-api-contract.md) specifies wire formats and deployments. C1/C2 are Catalog replicas; O1/O2 are Order replicas. Acknowledgements only count after the state change they describe.

## Catalog and cached reads

Use fixed primary C1. C2 forwards writes once to C1 with their original idempotency key. The forwarding handler holds no database transaction or lock needed by the peer apply handler, so C1 can replicate back to C2 before replying. The same rule applies to O2. Each replica has an independent database. Seed identical books and version zero. Serialize Catalog mutations through one bounded coordinator gate. Persist the normalized operation, before/after versions, outcome and replication state. A book with an unresolved mutation rejects new writes with 503; matching replays continue or report the existing operation. Commit local data and its operation journal in one SQLite transaction. Avoid holding any SQL transaction across an HTTP call.

1. Check the key and payload under the coordinator gate. Reject malformed input and missing books before accepting an operation. For a valid book, assign the operation to its current version. Obtain the Frontend invalidate ACK before the first Catalog database write for that operation. The same key is reused throughout. If pre-ACK times out, the coordinator performs no book mutation and retains a transient fence intent for bounded retry or confirmed abort.
2. Apply the absolute admin changes in one transaction, or run the conditional decrement against a positive quantity. Store the exact post-write snapshot and increment the version once. When out of stock, journal the terminal 409 and complete with `ABORTED` and unchanged version. Recovery replays terminal results without executing SQL again.
3. Send the post-write snapshot and expected predecessor to C2. In one transaction C2 checks the operation ID, version and fingerprint, writes the snapshot, and saves the apply record. A repeated matching apply ACKs without writing again; a mismatched predecessor is an operator-reconciliation case. Only C1 calls the apply endpoint.
4. After a durable peer ACK, record that both copies agree. Send cache completion and wait for ACK before returning 200. C1 can serve validated reads once both databases agree; F stays fenced until it sees completion. If completion ACK is lost, replay it. A release that already happened is safe because both replicas agree. When either copy may differ, keep the book gated and provide 503/504 with the operation ID; reconcile by replaying the saved exact snapshot. Never signal ABORTED after a potentially committed Catalog update.

Concurrent purchases for the last copy reach C1 regardless of ingress. The first conditional write wins and synchronizes quantity zero. The second obtains a terminal 409, or waits/retries with its own key if the first is unresolved. It cannot consume a second copy. A primary lookup selects a settled row under its gate or returns 503 for a pending copy. C2 captures row and version in one local read, then asks C1 for the settled version. It returns data only if the versions match; failures, busy state or mismatch return 503. The read can be ordered at its successful primary validation even if a write starts before the response arrives. Search returns immutable IDs and titles under this contract and needs no inventory fence.

### Frontend state and restart

Maintain per-book immutable cached snapshots guarded by a per-book lock with a generation counter, pending operation IDs and recorded notification outcomes. For every info request, take the lock and reject pending items with 503. A cache hit snapshots the value under that lock. A miss captures the generation, drops the lock before HTTP, reads via round-robin, then reacquires the lock. Return and store the snapshot only if the generation still matches and the pending set is empty. Otherwise discard it and either retry a fresh lookup once or return 503. The cache-hit decision and final validation are the read ordering points; a delayed response on the wire may reflect a read that preceded an overlapping write.

Invalidate under the book lock by advancing generation, deleting the cached value and adding the operation ID before ACK. An exact duplicate returns the stored ACK even after completion without reinstating a fence. Completion verifies ID, epoch, original base version and terminal outcome. It removes only the matching pending ID, records the terminal notification and leaves the value empty until a fresh read. Keep notification history for the life of the active epoch. Never expire a pending fence on a timer. `CACHE_ENABLED=false` disables stored values but keeps the same locks, fences and final lookup validation. Reject info reads while bootstrapping in either mode.

On F startup, clear values and register a new epoch with C1 using compare-and-set. Registration and snapshot happen under C1's write gate. C1 returns durable unresolved mutations and valid transient intents under the new epoch, and rejects prior epoch work for future writes. F atomically installs the snapshot before serving reads; callbacks arriving earlier may receive 503 and must be retried. Keep the same boot epoch if the registration ACK is lost. C1 reloads its journal before honoring the session API, replays local/peer work using the same ID and reissues completion to the active epoch. C1 must durably persist the active epoch at registration, or start with no active epoch and force F to re-register before a new write. Use the former for this proposal. Session metadata is separate from book data.

An invalidate ACK may be lost just before C1 crashes, leaving an F fence with no durable Catalog journal row. If a fence stays pending for 30 seconds, F enters bootstrap again with a fresh epoch. Registration holds the write gate and rotates the active epoch. Any matching durable or still-valid transient intent is included; an abandoned pre-commit intent is absent and no old-epoch mutation may start after the rotation. Drain old operation attempts before publishing the new epoch. Existing durable commits resume from their journals under the new epoch. If C1 is unavailable, F stays unready for book reads until the new snapshot can be installed. Recovery from a missing database or corrupted journal requires operator verification.

## Order replication and recovery

O2 forwards purchases to fixed coordinator O1 once. O1 serializes each operation ID, while unrelated purchases may run concurrently subject to Catalog coordination and SQLite locking. Generate one UUID order ID at first acceptance and save it with the purchase key before calling Catalog; unique constraints prevent duplicate order or operation rows. Retain that ID across retries. Use a short local transaction to record the workflow and separate transactions for its checkpoints.

For a fresh operation, query Catalog for stock first as Lab 1 specifies. Catalog's conditional decrement is authoritative. After precheck, durably checkpoint that a decrement can be sent. Carry the same purchase key to Catalog. Resume from this checkpoint by replaying the Catalog decrement, without re-running the precheck against stock already consumed by that operation. Persist definitive 404/409 outcomes; leave ambiguous ones pending. After Catalog reports success, persist its result and create the order record in one local transaction. Send the same order UUID, book ID, title and timestamp to O2. O2 atomically inserts the row and remembers the key, or ACKs the matching replay. O1 returns 200 only after O2 acknowledges and O1 records completion. Durable pending records resume on restart and bounded automatic retry; unresolved work remains visible to the operator.

| Failure | Proposed action and limit |
|---|---|
| Catalog decrement was sent and Order crashes or cannot persist the order | Resume the pre-decrement checkpoint and replay the Catalog key. Catalog returns the saved outcome without decrementing again. If Order storage cannot recover, stock can remain consumed without a delivered order; reconcile using both journals. |
| O1 saved the order but O2 failed or lost its response | Return pending; replay the exact O2 apply. It ACKs a matching record already in its DB. Do not call decrement as part of peer delivery. |
| Reply lost after confirmed purchase | The originating caller retries with the original key; O1 returns the recorded 200 and the same order. A caller that never had the key cannot distinguish a duplicate from a fresh request. |
| A replica or coordinator goes offline | Do not report write success ahead of required ACKs. Continue unaffected reads only where the protocol can validate their version. Treat unknown outcomes as pending, never promote a replica automatically. |
| C1 data changed but C2 apply or completion failed | Keep the pending record, retain the fence while needed, replay the saved snapshot and completion. If versions conflict, stop for manual reconciliation before release. |
| An operator loses a volume or finds a conflicting journal | Take affected writes out of service, compare operation IDs and versions, restore the authoritative snapshot and journal consistently, and reopen only after validation. No forced replay of a different operation under a known key. |

**Guarantee boundary** — With stable databases and a single coordinator per domain, lookup decisions can be ordered against committed Catalog mutations. An in-flight miss that crosses an invalidation cannot publish its old result; a hit selected before invalidation may already be in flight to the caller. A reported write success includes required replica acknowledgements and confirmed cache release for a Catalog mutation. Catalog keeps the journal unsettled until the completion ACK returns, so a read in that interval can return 503 even after Frontend releases its fence. Inventory and orders can temporarily diverge across services after a failure. The protocol uses a shared service token on callbacks, registration, applies and forwarding. See the [pre-integration evidence](lab2-pre-integration-fixes.md) for the verified failure boundaries.

## Message sequences

### Normal cache hit

```mermaid
sequenceDiagram
    Client->>F: GET /info/2
    F->>F: Lock book, confirm no fence, copy cached value
    F-->>Client: 200 book
```

### Normal cache miss

```mermaid
sequenceDiagram
    Client->>F: GET /info/2
    F->>F: Capture generation, release lock
    F->>C2: GET /api/catalog/info/2
    C2->>C1: Check settled version
    C1-->>C2: Version matches local row
    C2-->>F: Book
    F->>F: Validate generation and fence under lock, fill
    F-->>Client: 200 book
```

### Successful purchase

```mermaid
sequenceDiagram
    Client->>F: POST /purchase/2
    F->>O2: Purchase with key
    O2->>O1: Forward same key
    O1->>C1: Lookup availability
    C1-->>O1: Book in stock
    O1->>O1: Save replay checkpoint
    O1->>C1: Decrement with same key
    C1->>F: Invalidate
    F-->>C1: Fenced
    C1->>C1: Atomic decrement and journal
    C1->>C2: Apply snapshot
    C2-->>C1: Durable ACK
    C1->>F: Complete
    F-->>C1: Released
    C1-->>O1: 200 updated book
    O1->>O1: Store order and checkpoint
    O1->>O2: Apply exact order record
    O2-->>O1: Durable ACK
    O1-->>O2: 200 purchase message
    O2-->>F: 200 purchase message
    F-->>Client: 200 purchase message
```

### Administrative stock update

```mermaid
sequenceDiagram
    Admin->>C2: PUT /api/catalog/update/2
    C2->>C1: Forward with key and quantity
    C1->>F: Invalidate
    F-->>C1: Fenced
    C1->>C1: Update and journal in one transaction
    C1->>C2: Apply new version and snapshot
    C2-->>C1: Durable ACK
    C1->>F: Complete
    F-->>C1: Released
    C1-->>C2: 200 book
    C2-->>Admin: 200 book
```

### Concurrent read during a write

```mermaid
sequenceDiagram
    Client->>F: Lookup at generation g
    F->>C2: Info request
    C1->>F: Invalidate before write
    F-->>C1: ACK, generation g+1
    C2-->>F: Delayed old response
    F->>F: Discard because generation changed
    F-->>Client: 503 while fenced
```

### Failed or interrupted write

```mermaid
sequenceDiagram
    C1->>F: Invalidate
    F-->>C1: Fenced
    C1->>C1: Commit local row and journal
    C1->>C2: Apply snapshot
    Note over C1,C2: ACK is lost
    C1-->>Caller: 504 WRITE_PENDING with key
    C1->>C2: Replay exact saved snapshot
    C2-->>C1: Durable ACK or duplicate ACK
    C1->>F: Complete
    F-->>C1: Released
```
