# Order replication recovery

Replication is opt-in. Order uses a single fixed coordinator and has no automatic promotion. The peer apply and forwarding paths follow the proposed shared contract. Deployment must keep the internal endpoints on a trusted network. This work does not implement network isolation or a cross-service transaction.

| Durable state | Meaning and next safe step |
|---|---|
| `RECEIVED` | The operation key and logical order UUID are reserved. No decrement has been attempted. A same-key request can repeat the read-only stock check. |
| `DECREMENT_SENT` | The checkpoint was committed before contacting Catalog. A crash or timeout leaves the outcome uncertain, even if the request never left this process. The default is reconciliation without resending the decrement. |
| `CATALOG_CONFIRMED` | Catalog returned success and the coordinator durably recorded title and timestamp. Resume the local insert using that stored record. |
| `LOCAL_SAVED` | The local order insert and state transition committed in one transaction. Resend the same immutable peer apply, without contacting Catalog. |
| `SUCCEEDED` | The coordinator recorded the peer's matching durable ACK. Return the existing success body for an identical replay. |
| `REJECTED` | A definitive missing-book or out-of-stock result was recorded. Replay the stored HTTP result. |
| `APPLIED` | The peer committed the immutable record and its order row. Exact replays return the same ACK. Conflicts return 409. |

`order.catalog-idempotent-retry-enabled` / `CATALOG_IDEMPOTENT_RETRY_ENABLED` defaults to `false`. Enable it only after Catalog guarantees durable same-key outcome replay at the coordinator. When explicitly enabled, a client retry of `DECREMENT_SENT` repeats the original Catalog decrement request with the same key and skips the availability check, since the first attempt may have consumed the last copy. No Catalog operation-status lookup exists in the verified contract. With replay disabled, an operator must reconcile an uncertain record against the authoritative Catalog journal when it becomes available. Stock is never compensated automatically.

The coordinator processes a bounded startup batch of up to four saved or Catalog-confirmed records. This batch performs no remote Catalog mutations. Further work, including operations that arrived before the decrement checkpoint, resumes through a same-key client request. There is no background retry loop. A write to local SQLite can fail after Catalog has committed. If the confirmed checkpoint was persisted, replay safely resumes local storage. Otherwise the pre-decrement checkpoint remains uncertain. The two services cannot roll each other back.

A lost peer ACK returns `WRITE_PENDING`. Repeating the same key reuses the local order UUID, title and timestamp. Peer apply checks all fields and returns a matching acknowledgement after commit. Pending and terminal metadata survive on their respective SQLite files. Keeping the same files on restart is required for that guarantee.

Each Order process uses one pooled SQLite connection with bounded acquisition and busy timeouts. Its short database operations are serialized locally. Network calls run outside transactions and leave the connection available for other purchase operations. The per-key admission map protects concurrent requests from racing through the same durable checkpoints.

`GET /internal/health/live` reports process liveness without a remote call. `GET /internal/health/ready` checks completed startup and the local database. The peer also probes the coordinator with a bounded call. A forwarded readiness probe cannot be re-forwarded. Coordinator readiness covers local ability to process requests. A missing peer can still leave a valid purchase pending, and readiness does not guarantee Catalog replication.

## Purchase received directly

```mermaid
sequenceDiagram
    Client->>O1: POST purchase with key
    O1->>C1: GET availability
    O1->>O1: Commit decrement checkpoint
    O1->>C1: POST atomic decrement with same key
```

## Purchase forwarded from the peer

```mermaid
sequenceDiagram
    Client->>O2: POST purchase with key
    O2->>O1: Forward once with the key and hop marker
    O1-->>O2: Outcome and key
    O2-->>Client: Forwarded status and JSON
```

## Successful synchronous replication

```mermaid
sequenceDiagram
    C1-->>O1: Confirmed decrement
    O1->>O1: Persist confirmation, then order and checkpoint
    O1->>O2: PUT immutable record
    O2->>O2: Commit operation and order
    O2-->>O1: Matching APPLIED ACK
    O1->>O1: Record SUCCEEDED
    O1-->>Client: 200 bought book
```

## Peer unavailable and recovered

```mermaid
sequenceDiagram
    O1->>O2: PUT saved record
    Note over O1,O2: Peer unavailable
    O1-->>Client: WRITE_PENDING
    Client->>O1: Retry with the same key
    O1->>O2: Replay exact record
    O2-->>O1: APPLIED
    O1-->>Client: 200
```

## Lost peer acknowledgement

```mermaid
sequenceDiagram
    O1->>O2: PUT saved record
    O2->>O2: Commit once
    Note over O1,O2: First ACK lost
    O1->>O2: Safe replay after same-key retry
    O2->>O2: Compare immutable fields
    O2-->>O1: APPLIED without another insert
```

## Uncertain Catalog outcome

```mermaid
sequenceDiagram
    O1->>O1: Commit DECREMENT_SENT
    O1->>C1: Decrement with purchase key
    Note over O1,C1: Outcome cannot be established
    O1-->>Client: WRITE_PENDING
    Note over O1,C1: Default requires Catalog reconciliation
```
