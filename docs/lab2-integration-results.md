# Lab 2 integrated verification

The official assignment requires one Frontend, two Catalog replicas, two Order replicas, REST, lookup caching, load balancing, invalidation before a Catalog write and synchronized replica writes. Docker is the optional delivery mechanism in the assignment and a requirement of this integration run. The write protocol uses fixed coordinators. Cache-disabled runs retain fencing and both replication protocols. Lab 1 submissions stay historical.

The verified starting revision is `2c7d1525fcfd8a9e80a74c1d5a7e07a45d821ca6`, containing PRs 1–3. The host used Windows, Java 21.0.2, Maven 3.9.11, Docker Engine 29.9.2 and Compose 5.6.1. The Linux engine reported 16 logical CPUs and 8,174,563,328 bytes of memory. The initial inventory contained ten stopped user containers and four existing named volumes.

## Commands and fixture boundaries

```powershell
$env:CACHE_ENABLED = 'true'
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tests/lab2-deployment.ps1
$env:CACHE_ENABLED = 'false'
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tests/lab2-deployment.ps1 -ImagesProject <cache-enabled-project>
mvn -B -ntp -f catalog-service/pom.xml package
mvn -B -ntp -f frontend-service/pom.xml package
mvn -B -ntp -f order-service/pom.xml package
$f = 'frontend-service/target/frontend-service-0.0.1-SNAPSHOT.jar'
$c = 'catalog-service/target/Catalog-Server-0.0.1-SNAPSHOT.jar'
$o = 'order-service/target/project-0.0.1-SNAPSHOT.jar'
python -B tests/lab2-recovery-check.py $f $c $o
python -B tests/lab2-recovery-check.py $f $c $o --cache-disabled
python -B order-service/src/test/scripts/two-replica-check.py $o
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tests/lab1-regression.ps1 -CatalogJar $c -OrderJar $o -FrontendJar $f
```

The deployment harness uses a randomly named project, an ephemeral loopback port, dedicated mounts and a generated internal token. It checks readiness on each service and copies fixture SQLite files only when idle. The data export contains public book values, journal state counts and equality checks. Build, startup, restart and recreation use the same isolated project's containers and volumes. Credentials do not appear in the published evidence. Run Maven with a temporary SQLite URL and the legacy script with the Lab 2 flags disabled and the token unset.

## Docker results

| Gate | Cache enabled | Cache disabled |
| --- | --- | --- |
| Project | `bazar-lab2-check-2c950c8dd006` | `bazar-lab2-check-c71e554ac86d` |
| Build, counts, and health | Built all application images; 5 healthy containers, 4 independent named volumes | Reused the verified images; 5 healthy containers, 4 independent named volumes |
| Seed and HTTP contracts | Seven exact titles, correct JSON, expected 400/404/409 | Same |
| Catalog topic searches through Frontend | 50/50 successful selections | 50/50 |
| Order purchases through Frontend | 50/50 successful selections; fixed coordinator still executed the writes | 50/50 |
| 101 reads for the same book | 100 hits, 1 miss, 1 backend call. Hits did not consume search selection turns. | 0 hits, 0 cache misses, 101 bypasses and backend calls |
| Single-field admin then combined admin write and purchase | Updated price and quantity visible from Frontend and matching databases | Same |
| Duplicate purchase under concurrent replay | 6 successful replay responses for the same logical order | 5 successful replay responses and 1 safe pending; subsequent replay returned the original success |
| Last-copy purchase through both Order replicas | 200/409, book 4 stock 0, one logical order for book 4 | Same |
| Internal authentication | 403 for missing or wrong credentials, including attempted release of a real fence. Authenticated malformed request returned 400. | Same |
| Lifecycle | Same rows and volumes through restart and container recreation; cached read returned persisted data after recreation | Same |
| Database state | 103 orders per replica, 110 committed Catalog applies and 1 aborted Catalog operation, 0 duplicate logical orders; all integral | Same |
| Harness exit and cleanup | 69 passed, 0 failed/skipped, exit 0; isolated containers, volumes and network removed | Same |

The initial image build exhausted the Windows system drive and left Docker storage read-only. After space was freed, restarting Docker Desktop restored the engine and the images built sequentially. A concurrent JVM run and the first cache-disabled Docker attempt then hit Windows allocation errors in the CLI/JVM. The failed isolated project was removed by its exact name. Running the verification serially with the verified images passed. No existing user container or volume was targeted by the deployment runs.

See [sanitized integration evidence](integration/docker-evidence.json) for actual replica contents, counters, journal states and SQLite integrity checks.

## Deterministic fault injection

Both cache modes passed with five actual JVM services, temporary SQLite files and controlled loopback proxies. This harness was separate from the Docker run.

| Scenario | Expected behavior | Observed result |
| --- | --- | --- |
| Lost Catalog response after committed decrement | Retry keeps the same operation identity | One decrement and one order on each replica. |
| Frontend restart during a pending Catalog write | Install the current snapshot, protect the pending book, reject the prior epoch | Pending `info` returned 503; old completion returned 409; restored replication returned the new quantity. |
| Concurrent last copy through O1 and O2 | One successful purchase | 200/409 and zero stock, with matching replicas. |
| Order peer outage | Stay pending after a durable local checkpoint | `LOCAL_SAVED`, no early success, then same-key recovery without another decrement. |
| Late response crossing invalidation | Discard the captured old book | The in-flight request returned the stale-read 503 and subsequent reads returned the new value. |
| Lost Catalog peer ACK after durable apply and coordinator restart | Retain durable pending state and replay the same snapshot | Both replicas had already applied the version. The coordinator restarted in `APPLIED`, and replay settled exactly once. |
| Completion ACK withheld after Frontend processes release | Keep reads fail-closed until Catalog marks DONE | 503 during the interval, then a fresh lookup. |
| Public read timeout and unavailable dependency | Distinguish transport timeout from an unavailable service | Controlled response hold returned 504, unavailable proxy returned 503, and the next lookup after recovery returned the book. Errors did not populate cache. |
| Internal authentication | Reject missing/wrong credentials and forged markers; accept good protocol messages | 403 and no mutation; malformed authenticated payloads returned 400. No captured credential leaked. |

The two-JVM Order fixture completed 50 healthy operations, then reconciled its mixed 63-request run to 54 matching orders on each replica with zero duplicate IDs. All Maven packages passed (Catalog 18, Frontend 120, Order 28), and the original real three-service Lab 1 regression passed 10 checks.
