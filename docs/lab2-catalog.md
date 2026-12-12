# Lab 2 Catalog replication and recovery

Both Catalog replicas run the same Spring Boot application. `catalog-1` is the fixed writer. `catalog-2` forwards public administrative updates and decrements once, keeping their `Idempotency-Key`. It holds no local mutation lock or transaction while awaiting the coordinator, so it can apply the coordinator’s snapshot during that request. Each instance opens its own database. Standalone Catalog defaults to `jdbc:sqlite:catalog.db` and can run without the peer and cache URLs.

## Initial catalog

Initialization inserts missing IDs and leaves existing rows intact. The Lab 1 titles include their original terminal periods. Titles for IDs 5–7 follow the Lab 2 brief. The topics, stock, and prices for IDs 5–7 are implementation choices. Fresh replicas use the same values.

| ID | Title | Topic | Stock | Price |
| ---: | --- | --- | ---: | ---: |
| 1 | How to get a good grade in DOS in 40 minutes a day. | distributed systems | 10 | 40 |
| 2 | RPCs for Noobs. | distributed systems | 5 | 50 |
| 3 | Xen and the Art of Surviving Undergraduate School. | undergraduate school | 7 | 45 |
| 4 | Cooking for the Impatient Undergrad. | undergraduate school | 8 | 35 |
| 5 | How to finish Project 3 on time | distributed systems | 6 | 45 |
| 6 | Why theory classes are so hard. | undergraduate school | 7 | 40 |
| 7 | Spring in the Pioneer Valley | undergraduate school | 8 | 35 |

## Writes and reads

The public update accepts numeric `price`, integer `quantity`, or both. Zero is valid for either field. Catalog checks the body before admitting a mutation. Malformed, negative, and empty updates return HTTP 400. Missing books return 404. A confirmed stock rejection returns 409 with `OUT_OF_STOCK`. A UUID reused for a different book, mutation type, or normalized body returns 409 with `KEY_CONFLICT`.

The coordinator serializes public writes using a bounded lock. The successful local mutation, book version, and exact returned result commit in the same SQLite transaction. Administrative updates use a single statement. A decrement uses `UPDATE books SET quantity = quantity - 1 WHERE id = ? AND quantity > 0`. The stock predicate decides concurrent last-copy races and the version advances once for each successful operation. An out-of-stock operation keeps the book’s version and is recorded as an abort.

For a successful write, the coordinator sends the peer the book ID, predecessor version, new version, price, and absolute quantity. The peer checks the UUID in both the path and header and validates the predecessor. It commits the snapshot and apply record together before responding with the UUID and state `APPLIED`. An exact replay returns the original acknowledgement even if a newer write has advanced the book. A conflicting replay or unexpected predecessor returns 409. Catalog keeps the book fenced if it cannot confirm the peer apply.

Catalog info on the coordinator reads the row and unresolved journal state together. A secondary info response requires its captured version to match the coordinator’s settled version at `GET /internal/catalog/books/{id}/read-state`. Unresolved writes and unconfirmed versions return 503. Search remains available when its local database is usable because mutations leave IDs, titles, and topics unchanged. `X-Catalog-Version` exposes the book version on successful info and write responses.

## Frontend and Order integration

The implementation was checked against Maher’s revision `54a0d75f7b50f361c712ace8a63d63d5d7ac0312`, which was already included in the starting branch revision `3cac8ce609b05a26dc8c2fa6f3682889e54455fd`.

- Frontend registers its UUID epoch through `GET` and `POST /internal/catalog/cache-session`. The coordinator persists the epoch and returns unresolved fences as `{id,operationId,baseVersion}`. Registration compares `expectedEpoch` with the current epoch and can replay the same registration. Epoch changes and write attempts share the coordinator lock.
- Frontend expects `POST /internal/cache/invalidate/{id}` with `{operationId,epoch,baseVersion}` and a matching `Idempotency-Key`. Catalog requires HTTP 200 and `{operationId,epoch,state:"FENCED"}` before starting the SQLite transaction.
- After a successful local write and durable peer acknowledgement, Catalog calls `POST /internal/cache/complete/{id}` with `{operationId,epoch,outcome:"COMMITTED",version}`. For confirmed out-of-stock rejections, it calls completion with `ABORTED` and the unchanged version. It requires HTTP 200 and `state:"RELEASED"` for the same key and epoch before returning the final outcome.
- Frontend maintains its own generation and checks it around in-flight reads. The wire protocol uses UUID epochs and book versions. The ACK carries the operation ID, epoch, and state. Neither the internal Frontend generation nor a replica ID is a required notification field. The same fencing protocol runs with `CACHE_ENABLED=false`.
- Order sends a bodyless `POST /api/catalog/decrement/{id}` with the purchase UUID in `Idempotency-Key`. A success remains `{title,quantity,price}`. The explicit `OUT_OF_STOCK` code lets Order distinguish a definitive rejection from a conflicting or indeterminate operation. Compose enables Order replay of Catalog requests under the original key.

### Sequence for an administrative update

1. An administrator updates Catalog 2. Catalog 2 forwards the body and original UUID to Catalog 1.
2. Catalog 1 obtains the Frontend fence, commits the price and stock together, and sends the saved snapshot to Catalog 2.
3. Catalog 2 stores the snapshot and acknowledges it. Catalog 1 obtains cache release, records completion, and returns the book through Catalog 2.

### Sequence for a purchase

1. Frontend routes the keyed purchase to Order. The Order coordinator checks Catalog 1 for stock, records its checkpoint, and sends the conditional decrement with the purchase UUID.
2. Catalog 1 obtains the Frontend fence. It decrements stock and records the result, waits for the Catalog 2 acknowledgement, then waits for cache release before returning the updated book.
3. Order persists and replicates the purchase before returning success to Frontend. A replay with the same key returns the stored result and consumes only the original copy.

## Failure behavior and operator recovery

| State or failure | Behavior |
| --- | --- |
| Frontend unavailable before invalidate ACK | The book and write journal stay unchanged. Any potentially installed fence is tracked as an in-memory intent. Retry the same request and key. |
| Interrupted before durable local write | The replacement coordinator process has no intent to resume. A fresh Frontend registration excludes that lost intent. When a fence remains pending for 30 seconds, Frontend attempts to bootstrap a new epoch. |
| `APPLIED` | Local snapshot is durable, peer ACK is unconfirmed. Reads of the affected book and new writes to it return 503. Replay the exact saved peer snapshot. |
| `REPLICATED` | Both SQLite records agree. Catalog still waits for Frontend completion and keeps the book gated until it confirms the matching release. |
| `ABORTING` | No book change. Catalog has stored the stock rejection and waits to release the original fence at the same version. |
| `DONE` or `ABORTED` | Return the saved result or stock rejection for the same key, including after restart. |
| Network or acknowledgement failure | Public write returns 503, or 504 for an upstream I/O timeout, with `WRITE_PENDING` and the operation UUID. An unavailable dependency can leave a write pending even while health checks pass. |

Catalog automatically tries pending work up to three times per operation per process. It attempts one pending operation per recovery tick with a default two-second delay. The coordinator reloads durable records after restart. The requester can retry at any time using the same method, book, normalized payload and key. If the client omitted the key and lost the entire response, a second keyless request starts a different operation.

For a stuck operation, preserve its key and observe the replica logs. Restore the existing peer or Frontend and retry with the original key. Replay a pending purchase through Frontend so Order can resume its checkpoint. If Frontend exhausts its own bootstrap attempts, restart Frontend after the Catalog coordinator is healthy. Inspect `catalog_writes`, `catalog_applies`, `catalog_versions`, and the corresponding Order journal on consistent offline database copies when the same issue persists.

For a version conflict, lost volume, or corrupted journal, stop incoming writes and take the affected service pair offline. Compare the book values, versions, operation IDs, and associated order records. Restore a known matching set of databases and journals, or reconcile the records before reopening traffic. A newly seeded peer cannot catch up automatically to an existing coordinator. Use paired Catalog volumes with matching committed data before enabling replicas. Preserve both role-specific journals when restoring backups.

One coordinator and synchronous acknowledgements simplify sequencing and prevent overselling at the cost of availability during peer failures. The coordinator remains fixed. Volume loss and snapshot repair require an operator. Catalog and Order have separate transactions, so persistent Order storage loss can leave stock consumed without a corresponding delivered order. SQLite journals and the Frontend session’s recorded notification outcomes grow with activity. The internal routes are designed for the private Compose network.

The fair write gate deliberately spans authentication callbacks, peer ACKs and session registration. This gives session rotation and mutation a single ordering boundary, and prevents a snapshot from omitting an intent or using the wrong epoch. All books share that gate and a caller waits up to three seconds for it. SQLite transactions end before HTTP calls. A blocked peer can increase latency or cause a pending response for unrelated writes. The coordinator retains the bound of three automatic recovery attempts per operation per process, after which an operator or caller can replay the original operation.

After Frontend applies completion, the coordinator still waits for its ACK before recording `DONE`. In this interval Catalog can return 503 for `info`; the cache does not repopulate with old data. Keeping the journal unresolved enables recovery when the completion ACK is lost. Authenticated startup/readiness and timeout details are in the [wire contract](lab2-api-contract.md).

For `VERSION_CONFLICT`, storage loss or inconsistent journals, pause mutations for the affected deployment and retain its original volumes and logs. Take consistent offline backups of all four SQLite files, confirm the expected predecessor and canonical journal on the coordinator, and compare both Catalog snapshots and related Order keys. Restore a verified, coordinated backup or use a separately reviewed reconciliation on copies. Verify versions, pending operations and matching data before admitting the affected replica again. Replay only with the original IDs once the correct predecessor is restored. Avoid changing IDs, forcing version advancement or deleting storage to make an ACK pass.

## Verification

| Command | Result |
| --- | --- |
| `catalog-service\mvnw.cmd -B -ntp -f catalog-service/pom.xml test` | 14 Catalog tests passed |
| `catalog-service\mvnw.cmd -B -ntp -f catalog-service/pom.xml package` | Build succeeded with 14 passing tests |
| `catalog-service\mvnw.cmd -B -ntp -f catalog-service/pom.xml "-Dtest=CatalogReplicationTests,CatalogCacheTests,CatalogRecoveryTests" test` | 8 focused tests passed on a repeated run |
| Frontend and Order Maven Wrapper `package` | Builds succeeded with 120 and 28 tests passed, respectively |
| `tests\lab1-regression.ps1` with all three packaged jars | 10 compatibility assertions passed |
| `tests\lab2-deployment.ps1` on Docker | Live test and SQLite evidence in the deployment results |

The verification runs reported zero failures and zero skips. The final Windows Maven runs used a clean source copy outside the synced workspace and temporary dependency directories selected with `-Dmaven.repo.local`. The suite uses separate SQLite files and real Catalog HTTP servers for replication and last-copy contention, controlled HTTP stubs for lost acknowledgements, and a SQLite trigger to verify rollback when journaling fails. See [selected test and service output](lab2-catalog-output.txt), [deployment results](lab2-deployment-results.md), and [commands and runtime prerequisites](lab2-setup.md).
