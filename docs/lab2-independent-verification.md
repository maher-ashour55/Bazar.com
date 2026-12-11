# Lab 2 independent verification

Maher's A01–A17 requirements have independent evidence. Frontend tests use local HTTP stubs. Replicated Order tests use Spring HTTP fixtures and a separate two-JVM exercise with an atomic Catalog stub. The legacy regression runs the real Frontend, Order and isolated Lab 1 Catalog JARs. Catalog replication, the final topology and final performance are integration work.

| Tasks | Verified behavior | Evidence |
| --- | --- | --- |
| A01–A04 | REST status and error translation, availability then atomic decrement, diagnostic logging, original and extended Lab 1 regression | [Lab 1 regression](lab1-regression-results.md) and the rerun below |
| A05–A07 | Configurable independent replica selectors, exact routing, cached info and uncached search and purchase | [Frontend verification](frontend-verification.md) |
| A08–A10 | Callback validation, version and epoch fencing, stale response rejection, bounded storage, toggles and counters | [Cache consistency verification](cache-consistency-verification.md) |
| A11–A14 | Independent SQLite persistence, synchronous peer apply, operation identity, concurrency and recovery checkpoints | [Order replication verification](order-replication-verification.md) |
| A15–A17 | Functional routing and caching, deterministic consistency races, actual Order JVM verification and legacy compatibility | All three verification documents above |

## Quality gate

Java 21.0.2 on Windows. The explicit package commands used installed Maven 3.9.11. Both Maven 3.9.15 wrappers reproduced the package results, and the focused Order suite also used the wrapper. Order tests and all launched JVM fixtures used isolated SQLite files.

| Command | Independent result |
| --- | --- |
| `mvn -B -ntp -f frontend-service/pom.xml package` | 120 cases passed in the final package, with zero failures or skips. |
| `mvn -B -ntp -f order-service/pom.xml package` | 28 cases passed, with zero failures or skips. |
| From each service directory, `mvnw.cmd -B -ntp package` | 120 Frontend and 28 Order cases passed again, with zero failures or skips. |
| `mvn -B -ntp -f frontend-service/pom.xml "-Dtest=CacheConsistencyTests,CacheNotificationTests,BookInfoCacheTests" test` | Five runs of the same 49 cases, all 245 executions passed. |
| From `order-service`, `mvnw.cmd -B -ntp -Dtest=OrderConcurrencyTests,OrderRecoveryTests,OrderReplicationTests test` | Five runs of the same 14 cases, all 70 executions passed. |
| `python -B order-service/src/test/scripts/two-replica-check.py order-service/target/project-0.0.1-SNAPSHOT.jar` | Three completed runs, each comparing 50 healthy and then 54 cumulative logical records per replica. One earlier run stopped on a harness assertion after the healthy phase. |
| `powershell.exe -NoProfile -ExecutionPolicy Bypass -File tests/lab1-regression.ps1 -CatalogJar <isolated-catalog-jar> -OrderJar order-service/target/project-0.0.1-SNAPSHOT.jar -FrontendJar frontend-service/target/frontend-service-0.0.1-SNAPSHOT.jar` | 10 assertions passed, zero failed or skipped. Real last-copy responses were 200/409, stock changed from 1 to 0, one order persisted, and Catalog outage returned JSON 503. |

The legacy rerun used the previously isolated `bazar-catalog-lab1-6068c4df-95d8-46e5-a42c-f8a4a06bd245` Catalog build in the system temp directory and set `ORDER_REPLICATION_ENABLED`, `CACHE_ENABLED`, `CACHE_CONSISTENCY_ENABLED` and `CATALOG_IDEMPOTENT_RETRY_ENABLED` to false. Existing workspace databases and Lab 1 artifacts stayed untouched.

The coverage gaps concerned routing experiment scale and identity, deterministic timing for selected hits and multiple stale misses, registration exhaustion, the real Order workload, replication payload validation and database readiness. The only failed run was the first two-JVM harness run. The harness now observes the existing same-key pending behavior, verifies replay and retains exact side-effect assertions. No unresolved product defects were observed in the executed scope.

## Integration handoff

- Obtain Mahmoud's Catalog replica origins and C1 coordinator URL. Configure both Order origins, including the fixed coordinator and peer, and wire the Frontend replica lists.
- Validate the actual invalidation, terminal completion and ACK contract. Check the epoch compare-and-set and pending snapshot against the durable Catalog journal, including concurrent registration, restart and lost ACK. Confirm version monotonicity, abort semantics and the visibility of pending writes through uncached search.
- Confirm the same UUID survives all Catalog mutations and recovery. Keep Catalog replay disabled until the real Catalog contract guarantees durable outcome replay. Agree on reconciliation of ambiguous writes and incomplete snapshot/bootstrap recovery.
- Align connection, forwarding, Catalog, peer and external timeout budgets. Keep independent SQLite volumes, startup and readiness checks, and private network access for health probes, epoch registration, invalidation, completion, forwarding and peer apply.
- Activate replication and cache consistency after the contract checks. Run the actual five-service consistency and recovery suite and collect the final cache-on/off latency results in the shared topology.

Frontend and Order are ready for integration with the agreed Catalog contract. The start of Prompt 8 depends on Mahmoud supplying the compatible Catalog implementation and confirming the shared contract. Docker deployment, real five-service consistency and final latency remain unverified.
