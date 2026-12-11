# Order replication verification

A17 tested the packaged Order application in two real JVMs with distinct ephemeral loopback ports. Each run used its own temporary directory and separate SQLite files for the coordinator and peer. The Catalog dependency was an HTTP stub with synchronized stock changes and controlled precheck responses. The fixture logged each JVM, checked startup and readiness, and terminated its own processes in a finally block. Docker and the replicated Catalog implementation were outside this exercise.

| Requirement | Evidence |
| --- | --- |
| Authoritative coordinator, forwarding and ACK gating | `OrderReplicationTests` drives both ingresses and holds the peer ACK after durable apply. The caller stays pending and the coordinator journal stays at LOCAL_SAVED until the ACK is released. It also verifies the forwarded key, response JSON and exact Catalog and apply call counts. |
| Apply validation and immutable replay | The new validation test sends a path/header mismatch, zero book ID and malformed timestamp and asserts 400 with no persisted rows. `OrderRecoveryTests` checks exact duplicate ACKs after peer restart, payload and UUID conflicts, and rejection of apply on the coordinator. |
| Distinct, duplicate and last-copy races | `OrderConcurrencyTests` repeats 24 distinct operations, holds one operation while a same-key request returns WRITE_PENDING and a different-book use of the key returns 409, and synchronizes both last-copy lookups before decrement. The real-JVM script extends healthy traffic to 50 distinct operations and exercises the last-copy race plus concurrent and sequential same-key replay. |
| Peer failure, lost ACK and retries | `OrderRecoveryTests` drops an ACK after the durable apply, admits concurrent same-key retry safely, and observes one Catalog decrement and one record on each replica. The actual JVM run stops the peer, observes WRITE_PENDING, restarts both processes on their original databases and confirms the original purchase through the peer. |
| Uncertain Catalog result | The controlled timeout executes the decrement before the response is lost. The default mode preserves DECREMENT_SENT across restart without resending. The explicitly enabled case uses an idempotent stub to verify same-key replay without another stock change. |
| Transaction and legacy compatibility | Fault injection with a SQLite trigger preserves CATALOG_CONFIRMED and leaves peer apply untouched until local persistence succeeds. Separate files and preservation of a pre-existing legacy row are checked by `OrderReplicaSettingsTests`. Rejected Catalog writes and unavailable prechecks are separately tested. |
| Health and readiness | Settings tests reject invalid deployments. The new storage test temporarily renames the orders table in the coordinator fixture. Both Spring application contexts report live 200 and ready 503, and readiness returns to 200 after restoration with the data intact. The real harness observes peer readiness 503 without the coordinator and coordinator readiness 200 even when a stopped peer causes WRITE_PENDING. |

The apply API is `PUT /internal/order/operations/{operationId}` with a matching Idempotency-Key header. It takes `orderId`, `bookId`, `title` and `purchasedAt` and acknowledges durable peer application with the matching operation ID and state APPLIED. Every real run compares the SQLite operation UUID, order UUID, book ID, title and timestamp in both databases. It also compares each physical orders table against the contents of its successful journal, checks UUID uniqueness, and runs read-only `PRAGMA integrity_check` on each database.

| JVM phase | Client calls | Distinct IDs | HTTP 200 | HTTP 409 | Pending | Decrement calls | Confirmed decrements | Coordinator / peer logical records | Duplicates | SQLite and content |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | ---: | --- |
| Healthy, each of three runs | 50 | 50 | 50 | 0 | 0 | 50 | 50 | 50 / 50 | 0 | ok / ok, equal |
| Mixed, run 1 | 63 | 56 | 58 | 3 | 2 | 55 | 54 | 54 / 54 | 0 | ok / ok, equal |
| Mixed, run 2 | 63 | 56 | 56 | 3 | 4 | 55 | 54 | 54 / 54 | 0 | ok / ok, equal |
| Mixed, run 3 | 63 | 56 | 58 | 3 | 2 | 55 | 54 | 54 / 54 | 0 | ok / ok, equal |

The mixed counts are cumulative and include one pending response while the peer was down. Concurrent replay can also return same-key WRITE_PENDING while the coordinator admits another replay. A subsequent replay returns the original successful response. Last-copy clients received exactly 200 and 409, and that book reached zero. The two healthy books moved from 60 each to 35 each, then to 34 each after one extra purchase per book. The book used for recovery went from 3 to 2 despite process restarts. There were 54 successful logical purchases per mixed run.

The first harness execution passed its 50-purchase phase and failed an overly strict assertion that all four concurrent replays must return 200. Coordinator per-key admission also permits same-key WRITE_PENDING. The corrected harness requires the original response or a 503 with WRITE_PENDING and the exact operation ID, requires a subsequent successful replay, and verifies unchanged stock and record totals. Three complete runs passed after this test correction. No product defect was observed within this scope.

| Command | Result |
| --- | --- |
| `mvn -B -ntp -f order-service/pom.xml package` | 28 cases, zero failures, errors or skips. Packaged Boot JAR. |
| From `order-service`, `mvnw.cmd -B -ntp -Dtest=OrderConcurrencyTests,OrderRecoveryTests,OrderReplicationTests test` | Five repetitions, 14 cases per run, 70 executions. |
| `python -B order-service/src/test/scripts/two-replica-check.py order-service/target/project-0.0.1-SNAPSHOT.jar` | Three complete passes, plus the initial harness failure described above. |

Readiness checks local storage and coordinator reachability from the peer. Coordinator readiness can stay up with the peer offline. Replicated purchase success additionally requires peer ACK and verified Catalog stock mutation. Real Catalog versioning, epoch recovery and durable idempotency remain integration dependencies. The coordinator remains a fixed authority and the test does not establish failover, deployment isolation or production latency.
