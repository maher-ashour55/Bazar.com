# Lab 2 pre-integration hardening

The audit of merged baseline `dd03d565c41fc34d6b7bb7c8d2d85160f4cb3fac` found a high-severity issue with unauthenticated internal Frontend mutations and seven additional reliability, verification and traceability findings. This work keeps the five-service design, four SQLite files, public API and existing journals.

The execution checklist covered repository safety, service authentication, readiness and timeouts, Catalog concurrency and recovery, deployment, documentation and task traceability, and the final build and delivery gate.

| Finding | Status | Root cause and action | Evidence |
| --- | --- | --- | --- |
| D01 | RESOLVED | The published Frontend endpoint and trusted forwarding markers lacked caller authentication. Each service now checks the shared credential before the relevant handler. Legitimate callbacks, bootstrap, apply and forwarding send the token. The default host bind is loopback. Unconfigured coordinated modes fail startup. | `InternalServiceAuth.java` in each service, `docker-compose.yml`, and scenario E of `tests/lab2-recovery-check.py`. |
| D02 | RESOLVED | Readiness had been read as a distributed-write guarantee. Liveness is local, readiness checks initialization and relevant storage/coordinator/session prerequisites, and Catalog and Order expose a separate bounded write-availability probe. Compose uses readiness for startup. | Health endpoints, the Catalog storage and coordinator timeout test, Order recovery tests and the five-JVM peer outage check. |
| D03 | RESOLVED | Failure-boundary evidence previously came primarily from service-specific stubs. A scoped five-process check exercises a lost Catalog response after commit, pending writes through Frontend restart, a last-copy race, peer outage, and protocol authentication. | `tests/lab2-recovery-check.py`. Uses real packaged JVMs and isolated SQLite files. Three loopback proxies control response loss, peer availability and completion ACK delivery. |
| D04 | MITIGATED | The coordinator gate serializes all mutations with epoch registration. Retained this boundary to keep snapshots authoritative, and added checks of contention, bounded waiting, journal consistency and exhaustion followed by same-key replay. | `CatalogHardeningTests`, `CatalogReplicationTests` and the [Catalog recovery guide](lab2-catalog.md#failure-behavior-and-operator-recovery). |
| D05 | RESOLVED | Frontend had one outbound timeout and C2 collapsed transport timeout into an unavailable response. Lookup uses 3500 ms by default and purchase 30 s, with property overrides. C2 reports 504 on read-state transport timeout and 503 on unavailability. | `AppConfig`, `FrontendService`, `CatalogPeer`, the Catalog timeout test and [timeout budget](lab2-api-contract.md#environment-contract). |
| D06 | DOCUMENTED LIMITATION | Frontend may apply completion before Catalog records `DONE`. Keeping the durable state `REPLICATED` until ACK lets Catalog reconcile a lost completion response. Reads fail closed in the narrow interval. | The native harness withholds a real completion ACK and checks 503 followed by the updated lookup. Existing Frontend tests reject stale misses and mismatched or delayed completions. |
| D07 | MITIGATED | Compose required clearer authenticated configuration and explicit runtime probe tooling. All runtime images install curl; Compose requires the shared token. The isolated deployment harness generates credentials, redacts effective configuration and tests public search and rejection of unauthorized callbacks. | Both static Compose modes and script parsing. Runtime Docker verification remains unavailable in this environment. Historical container evidence is kept separately. |
| D08 | RESOLVED | The task tracker did not reflect Mahmoud's six original commits, and proposed settings diverged from current setup. Added per-task evidence and ownership, reconciled the current API and operator documents, and preserved original attribution. | [Package B tracker](../tasks/mahmoud-tasks.md), [setup](lab2-setup.md), [architecture](lab2-architecture.md), [wire contract](lab2-api-contract.md), [consistency protocol](lab2-consistency-protocol.md). |

## Security and operations

The token is a shared bearer credential. Use a fresh generated value and supply it through the current environment or a protected, untracked `.env`. It confers service-group trust and does not establish per-service identity. Plain HTTP does not protect credentials against observers on an untrusted network. The private Compose network is part of the deployment assumptions. Public clients use the existing public APIs without the token. A client that loses a write response should replay the original key and payload, including after a restart. Neither coordinator promotion nor rollback across Catalog and Order is part of the protocol.

The runtime check uses independent temporary SQLite files, then reads them in SQLite read-only mode. No production or existing fixture database is needed. The operator procedure for conflicting versions or lost volumes starts from consistent backups and keeps the original volumes intact.

## Verification commands

```powershell
mvn -B -ntp -f catalog-service/pom.xml package
mvn -B -ntp -f frontend-service/pom.xml package
mvn -B -ntp -f order-service/pom.xml package
mvn -B -ntp -f catalog-service/pom.xml "-Dtest=CatalogHardeningTests,CatalogReplicationTests,CatalogRecoveryTests,CatalogCacheTests" test
mvn -B -ntp -f frontend-service/pom.xml "-Dtest=CacheConsistencyTests,FrontendReplicaRoutingTests" test
mvn -B -ntp -f order-service/pom.xml "-Dtest=OrderConcurrencyTests,OrderRecoveryTests,OrderReplicationTests" test
$frontend = 'frontend-service/target/frontend-service-0.0.1-SNAPSHOT.jar'
$catalog = 'catalog-service/target/Catalog-Server-0.0.1-SNAPSHOT.jar'
$order = 'order-service/target/project-0.0.1-SNAPSHOT.jar'
python -B tests/lab2-recovery-check.py $frontend $catalog $order
python -B tests/lab2-recovery-check.py $frontend $catalog $order --cache-disabled
python -B order-service/src/test/scripts/two-replica-check.py $order
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tests/lab1-regression.ps1 -CatalogJar $catalog -OrderJar $order -FrontendJar $frontend
docker compose config --quiet
```

Use a temporary SQLite JDBC URL for the Maven runs. Run the Lab 1 command with `CACHE_ENABLED`, `CACHE_CONSISTENCY_ENABLED`, `ORDER_REPLICATION_ENABLED` and `CATALOG_IDEMPOTENT_RETRY_ENABLED` set to false, and with the internal token unset. Set a generated token before the positive Compose config check. For runtime Docker persistence verification, use `tests/lab2-deployment.ps1` on a machine with an active engine. It creates and cleans up an isolated Compose project by default.

## Observed results

Java 21.0.2, Maven 3.9.11 and Compose v5.6.1 on Windows. The final Catalog package ran from a disposable source copy. Neither the Maven builds nor the HTTP harnesses used existing SQLite files.

| Gate | Observed result |
| --- | --- |
| Full Maven packages | Catalog 18, Frontend 120 and Order 28 cases passed, all with exit 0 and zero failures, errors or skips. |
| Focused concurrency and recovery | Three passes of the final 12 Catalog cases, plus 11 cases in an earlier focused run before the extra bounded-gate test. Three passes of the same 22 Frontend and 14 Order cases. |
| Five real JVMs, cache enabled and disabled | Both modes passed with exit 0. In each mode, loss of a committed Catalog response deducted one copy and ultimately produced one order per replica. Frontend restored a pending fence after a restart, rejected a completion from the old epoch, and returned fresh data once settled. The last-copy race returned 200/409 and zero stock. An Order peer outage left `LOCAL_SAVED` until same-key recovery. Final counts were three uniquely identified, identical orders on each Order replica. All four integrity checks returned `ok`. |
| Authentication | Coordinated startup without a token exited unsuccessfully on all three service types. Missing and incorrect credentials returned 403, including forged forwarding markers. The epoch, stored inventory and replica journals did not change. Correct credentials permitted the genuine protocol, while malformed authenticated payloads still returned 400. Fixture app logs did not contain either credential used by the test. |
| Two Order JVMs and controlled Catalog stub | Exit 0. The 50 distinct purchases all succeeded. The 63-call mixed workload produced 54 confirmed decrements and 54 identical logical rows per Order replica, with no duplicate UUID and SQLite integrity `ok` on both. |
| Lab 1 | 10 checks passed, zero failed or skipped, exit 0, with all three real services and Lab 2 flags disabled. |
| Compose and deployment script | Static positive checks passed in both cache modes. The missing-token check returned exit 1 as expected. PowerShell script parsing passed. |

The first native probe exposed an omission in the test proxy: it had to decode chunked request bodies before forwarding. After correcting the proxy, the real Catalog returned a committed result for the intended response-loss scenario. Early Maven attempts surfaced a Java 17 compatibility error in a test and exposed a mock bound to only one of the two Frontend HTTP clients. The final gate includes the corrected test code and both client bindings.

## Deployment evidence boundary

The Compose CLI resolves five application services and four named volumes in each cache mode. An unset token fails interpolation, and the default resolved Frontend binding is loopback. Docker Engine returned a missing `dockerDesktopLinuxEngine` pipe on this workstation; no containers, images or existing volumes were changed. [Earlier live container results](lab2-deployment-results.md) describe the baseline deployment. The current five-JVM evidence exercises application contracts and failure recovery outside Docker. Container startup and volume persistence for the hardened revision require an engine-backed run.

**Readiness — READY WITH NON-BLOCKING LIMITATIONS.** The authenticated protocol passed in both cache modes with real processes. The revised Compose images and volume lifecycle still need a live engine run. Prompt 8 owns the complete integrated suite and performance measurements. A18–A22 remain pending.
