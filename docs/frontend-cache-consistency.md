# Frontend cache coordination

A08 and A09 implement the proposed Frontend side of the Lab 2 protocol. The Catalog contract is provisional pending joint review and integration with Mahmoud's sender and coordinator. Frontend trusts the configured Catalog coordinator's terminal outcomes. Acknowledgements do not independently prove Catalog replication.

## Wire contract

| Method and path | JSON request | JSON success |
|---|---|---|
| `POST /internal/cache/invalidate/{id}` | `operationId`, `epoch`, `baseVersion` | 200 with `operationId`, `epoch`, `state:"FENCED"` |
| `POST /internal/cache/complete/{id}` | `operationId`, `epoch`, `outcome`, `version` | 200 with `operationId`, `epoch`, `state:"RELEASED"` |
| `GET /internal/health/ready` | None | 200 with `status:"UP",service:"frontend-service"` or 503 with `status:"DOWN"` during bootstrap |

Send `Content-Type: application/json` and the same UUID in `Idempotency-Key` and `operationId`. The book ID is a positive integer, the epoch is a UUID, and versions are nonnegative integers. A valid terminal outcome is `COMMITTED` at base version plus one or `ABORTED` at the unchanged base version. Only a confirmed abort may use `ABORTED`. Invalid input returns 400, unsupported media 415, stale epochs and inconsistent operations 409, and disabled or uninitialized coordination 503. Exact retries replay their ACK, including after completion. A UUID is bound to one book and base version within its epoch.

The endpoints assume a trusted private service network. The `/internal` prefix provides no access control by itself. No shared authentication credentials were added. An external deployment must prevent public ingress to internal paths before enabling coordination.

## Read and write ordering

Each epoch owns a per-book generation token, pending count, committed version floor and operation history. Generation identity changes at each new invalidation, without reusing or incrementing a numeric counter. A per-key map computation serializes the cache-hit decision, invalidation and eviction, completion and final acceptance of a miss. The epoch read lock precedes per-key computation. Epoch rotation takes the lifecycle write lock. No network call runs under either boundary.

Invalidation marks the operation pending, advances the generation and removes the cached value before ACK. Completion removes only its own pending operation. While pending, `GET /info/{id}` immediately returns JSON 503 without contacting Catalog, even with value caching disabled. Other books can continue. No request waits or spins for completion.

The hit decision orders locally before or after invalidation. A miss captures the epoch and generation, issues one Catalog GET outside locks, then revalidates and stores under the same per-key boundary. A stale or newly fenced response returns 503 without insertion or automatic retry. A response already ordered before invalidation may reach the client afterward. The implementation cannot recall that response.

Only books with notifications retain per-book state. Pending and terminal notifications are retained for the full active epoch, with memory proportional to operations in that epoch. A new epoch discards old history and rejects callbacks tagged with the old epoch. Value-cache eviction is separate from that state.

## Bootstrap and recovery

`CACHE_CONSISTENCY_ENABLED` is false by default for Lab 1 compatibility. When enabled, set `CATALOG_COORDINATOR_BASE_URL` to C1's HTTP(S) origin. Frontend reads C1's current epoch and uses the proposed `GET` and `POST /internal/catalog/cache-session` compare-and-set handshake to install the authoritative pending snapshot. Reads and callbacks fail closed before this snapshot is installed. A request repeats the same new epoch if the response was lost. HTTP budgets use `HTTP_CONNECT_TIMEOUT_MS` and `HTTP_INTERNAL_TIMEOUT_MS`.

After a fence has remained pending for 30 seconds, Frontend closes book reads and starts reconciliation with a fresh epoch. Time alone never releases a pending operation. A returned snapshot can restore pending fences. If C1 is unreachable or sends an invalid snapshot, Frontend remains unready. It attempts bootstrap at most three times per epoch, with a two-second delay between scheduler invocations, then requires operator intervention and restart after C1 is ready. Restart correctness depends on C1 making the registration and pending snapshot authoritative under its write gate and preventing old-epoch writes. Catalog durability, sender retries and actual replica synchronization still require integration.

## Sequences

```mermaid
sequenceDiagram
    C1->>F: Invalidate book with operation ID and epoch
    F->>F: Register pending and evict
    F-->>C1: FENCED
    C1->>C2: Synchronize write
    C2-->>C1: ACK
    C1->>F: Complete matching operation
    F-->>C1: RELEASED
```

```mermaid
sequenceDiagram
    Client->>F: GET /info/1
    F->>C1: GET with locally captured generation
    C1->>F: Invalidate and then complete
    C1-->>F: Delayed pre-write response
    F->>F: Reject changed generation
    F-->>Client: 503
```

```mermaid
sequenceDiagram
    C1->>F: Complete operation A
    F-->>C1: RELEASED ACK lost
    C1->>F: Invalidate operation B
    F-->>C1: FENCED
    C1->>F: Replay completion A
    F-->>C1: RELEASED for A, B stays fenced
```

## Deterministic verification

At the A09 commit gate, `mvn -B -ntp -f frontend-service/pom.xml package` passed 106 tests, including eight coordination cases. Tests used the actual Frontend HTTP client and loopback Catalog stubs with latches. They verified pending-book rejection, unrelated book access, stale response rejection with storage on and off, duplicate and delayed notifications, unknown and mismatched completions, overlapping operations, a rejected uncertain outcome, recovery snapshot installation and retry after registration ACK loss. The stress case forced 12 independent in-flight invalidations and observed 503 and no stale insertion in every round. These tests exercise Frontend and the proposed wire contract, with Catalog outcomes simulated.
