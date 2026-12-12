# Order replication

## Replica configuration

Order replication is disabled by default. Legacy deployments retain the existing Catalog URL, single SQLite database and purchase workflow.

| Property | Environment | Default or role |
|---|---|---|
| `order.replication.enabled` | `ORDER_REPLICATION_ENABLED` | `false`; opt in only on isolated or approved deployments |
| `order.replica-id` | `REPLICA_ID` | `order-1`; `order-1` is the fixed coordinator and `order-2` the peer |
| `order.coordinator-base-url` | `COORDINATOR_BASE_URL` | Required when enabled; HTTP(S) origin of `order-1` |
| `order.peer-base-url` | `PEER_BASE_URL` | Required when enabled; origin of the other replica |
| `spring.datasource.url` | `SPRING_DATASOURCE_URL` | Legacy `jdbc:sqlite:orders.db`; replication requires an explicit dedicated SQLite file |
| `HTTP_CONNECT_TIMEOUT_MS` | same | `500` ms |
| `HTTP_INTERNAL_TIMEOUT_MS` | same | `1500` ms for peer apply |
| `HTTP_ORDER_WRITE_TIMEOUT_MS` | same | `30000` ms ingress budget; Order forwarding is capped at `25000` ms |

Suggested private network origins are `http://order-1:8082` and `http://order-2:8082`. On the peer, the coordinator and peer URL refer to the same remote service. Use independent volumes if both containers use `jdbc:sqlite:/app/data/orders.db`, or different files and ports for local processes. One process cannot check that a second process uses a different physical file. No root Compose or Dockerfile changes are needed for this configuration checkpoint.

A11 verified fresh SQLite schema initialization and reopening a database containing a legacy order without changing that row. The Order packaging command passed 14 tests with a temporary `SPRING_DATASOURCE_URL`.

## Synchronous apply and forwarding

In replicated mode, either ingress accepts `POST /api/order/purchase/{id}`. An optional UUID `Idempotency-Key` identifies the logical purchase. Frontend or the direct Order ingress generates it once if absent and echoes it in the response header. A client must supply or retain the key to safely replay a request. The secondary forwards this key once to the coordinator, using an internal forwarded marker to reject routing loops. The coordinator alone queries Catalog and invokes atomic decrement with the same key. `catalog.coordinator-base-url` / `CATALOG_COORDINATOR_BASE_URL` selects C1 in replicated mode. If absent, the client uses the existing `catalog.base-url` for isolated compatibility setups.

The coordinator reserves a stable order UUID before the first Catalog mutation and persists the record before sending `PUT /internal/order/operations/{operationId}`. The key header must match the path. The request is JSON with `orderId` (UUID), `bookId` (positive integer), `title` (text) and `purchasedAt` (ISO-8601 instant). The peer applies the operation in one SQLite transaction and replies HTTP 200 with `{"operationId":"<uuid>","state":"APPLIED"}` after commit. Exact replays ACK the same immutable record. Conflicting identities or payloads return 409, malformed requests return 400, and the coordinator does not accept peer apply requests. The peer's apply path never contacts Catalog.

Both replicas preserve their legacy `orders` table and add `order_operations` with unique operation and logical order identifiers. The local integer row ID is not a replication identity. Each local order insert and its journal transition share a transaction. Purchase success retains the existing `{"message":"bought book …"}` body and requires the coordinator to receive and record a matching peer ACK. An unconfirmed write can return 503 or 504 with `code: "WRITE_PENDING"` and the operation ID.

At A12, real HTTP tests ran two isolated Spring Order instances and one Catalog stub. They observed equivalent logical contents, no Catalog work at the peer, and an incomplete purchase until the peer commit ACK was released. Order passed 16 tests and Frontend passed 117. Replication remains opt-in. Full failure reconciliation follows in A14.

## Concurrent coordinator writes

One coordinator owns every mutation. An in-process per-key admission map rejects a concurrent matching request as pending and a same-key request for a different book as a conflict. Admission is released when the owner exits. The durable unique operation and order UUID constraints remain authoritative after restart. Different operation IDs can proceed concurrently. Catalog's atomic decrement remains the last-copy decision.

SQLite uses a one-second busy timeout per connection. Foreign HTTP calls run outside SQLite transactions. Immutable replicated records can arrive out of order because each applies to its own unique operation and order UUID. The peer never updates a stored record on replay. The coordinator records success only after the ACK for that exact operation. SQLite can serialize short writes, and replica availability still determines whether a purchase can be confirmed.

A13 packaged with 19 tests. Across both ingress services, 24 concurrent distinct purchases for two books produced 24 matching records per database with no duplicates. In a separate last-copy race both lookups saw one copy before decrement, and two Catalog decrement attempts produced one confirmed decrement, one HTTP 200, one HTTP 409 and stock zero. A simultaneous same-key request produced a pending response and no extra Catalog decrement.

## Final verification for A11–A14

The following commands ran with Java 21.0.2 and Maven 3.9.11. The Windows Maven Wrapper failed before launching Maven. The Order package used a fresh temporary `SPRING_DATASOURCE_URL`.

```powershell
mvn -B -ntp -f order-service/pom.xml package
mvn -B -ntp -f frontend-service/pom.xml package
mvn -B -ntp -f order-service/pom.xml '-Dtest=OrderConcurrencyTests,OrderRecoveryTests' test
python -B order-service/src/test/scripts/two-replica-check.py order-service/target/project-0.0.1-SNAPSHOT.jar

$env:ORDER_REPLICATION_ENABLED = 'false'
$env:CACHE_ENABLED = 'false'
$env:CACHE_CONSISTENCY_ENABLED = 'false'
powershell -NoProfile -ExecutionPolicy Bypass -File tests/lab1-regression.ps1 `
    -CatalogJar "$env:TEMP/bazar-catalog-lab1-6068c4df-95d8-46e5-a42c-f8a4a06bd245/target/Catalog-Server-0.0.1-SNAPSHOT.jar" `
    -OrderJar order-service/target/project-0.0.1-SNAPSHOT.jar `
    -FrontendJar frontend-service/target/frontend-service-0.0.1-SNAPSHOT.jar
```

| Run | Passed | Failed | Skipped |
|---|---:|---:|---:|
| Final Order Maven package | 26 | 0 | 0 |
| Final Frontend Maven package | 117 | 0 | 0 |
| Focused concurrency and recovery, three additional runs | 10 per run | 0 | 0 |
| Real three-service Lab 1 regression | 10 | 0 | 0 |

Separate JVMs ran the packaged Order JAR on loopback ports, each with an independent SQLite file. A Python HTTP stub simulated atomic Catalog stock updates. The workload included direct and forwarded purchases, eight concurrent distinct purchases, a last-copy race, a completed replay, conflicting key reuse, stock rejection and recovery after the peer JVM was stopped and restarted. The tested purchase endpoint and peer apply endpoint were the actual service routes.

| Two-JVM measurement | Observed |
|---|---:|
| Client purchase requests | 17 |
| Distinct client operation IDs | 14 |
| HTTP 200 responses, including completed replay | 13 |
| HTTP 409 responses | 3 |
| Pending responses | 1 |
| Catalog decrement requests | 13 |
| Confirmed Catalog decrements | 12 |
| Coordinator / peer logical records | 12 / 12 |
| Duplicate logical order UUIDs | 0 |
| Full logical record comparison | Matched |

The two-JVM comparison includes operation UUID, order UUID, book ID, title and timestamp. A stub verifies the Catalog contract shape and Order behavior. It cannot establish real Catalog idempotency or consistency. The Lab 1 regression used the unchanged Catalog jar, temporary databases and both Frontend cache settings and Order replication disabled. Its last-copy check returned one 200, one 409, final stock zero and one stored order.

See [Order replication recovery](order-replication-recovery.md) for durable states and failure boundaries. Frontend allows a 30 s purchase budget separately from its 3500 ms lookup budget. When a purchase times out, keep its key because the coordinator may finish later. Peer apply and requests with the forwarding marker require the shared internal token. Order readiness is local for O1 and includes O1 reachability for O2. Write availability checks peer readiness and Catalog dependencies; it does not certify completion of a purchase. See [pre-integration verification](lab2-pre-integration-fixes.md).
