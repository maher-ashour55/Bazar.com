# Cache consistency verification

A16 drives the real Frontend service and notification controller through MockMvc and uses an isolated HTTP Catalog stub. Latches hold responses at explicit points before invalidation, after generation changes, and before delivery. The callback routes are `POST /internal/cache/invalidate/{id}` and `POST /internal/cache/complete/{id}`. Identity is checked through the operation UUID, Idempotency-Key, session epoch and relevant version.

| Scenario | Controlled event ordering | Expected and observed result |
| --- | --- | --- |
| In-flight miss | Catalog captures old stock, Frontend acknowledges invalidation and completion, then Catalog responds | The old response returned JSON 503 and was never cached. The fresh read returned the new stock with storage enabled and disabled. |
| Selected cache hit | A hit snapshot is selected, invalidation is acknowledged, then the old result is delivered | The pre-ACK snapshot retained quantity 10. New pending reads returned JSON 503 without contacting Catalog. After completion, new reads returned quantity 9. |
| Multiple misses, consecutive writes, duplicate and LRU eviction | Two misses capture old stock, version advances from 7 through 9, an old completion repeats, unrelated books evict an entry, and stale responses are released in reverse order | The duplicate left the current fence active. Both old responses returned 503, neither repopulated the cache, and the next read returned quantity 8. |
| Overlap and independent books | Two operations fence one book, then receive unknown, delayed, duplicate and matching completion messages | Unknown or incompatible notifications returned 409. Matching requests were acknowledged idempotently. The older completion left the newer fence active and the unrelated book remained readable. |
| Invalid notifications | Inject malformed bodies, wrong IDs, operation keys, epochs and unsupported media | `CacheNotificationTests` observed the expected 400, 409 or 415 without applying the invalid operation. |
| Missing completion and disabled value storage | Reject an uncertain or version-mismatched completion, then deliver the matching ABORTED completion | Fenced reads remained unavailable while unrelated reads continued. Disabling storage retained coordination. The matching completion released its fence. |
| Registration and session recovery | Lose a registration acknowledgement, reuse the epoch, install a pending snapshot, and send old-epoch messages | Readiness and info requests failed closed until installation. The pending book stayed fenced, unrelated info resumed and old-epoch messages returned 409. |
| Registration exhaustion | Invoke five scheduler refreshes while the stub rejects registrations | Exactly three registration calls. Readiness, info and notification remained at 503, with zero backend info requests. |
| Repeated races and capacity | Hold a stale miss over a valid write in each of 12 rounds, while another book remains readable. Also evict two unrelated values during a separate pending-write test. | All 12 stale responses returned 503, no old value entered the cache, and unrelated reads succeeded. Capacity stayed at two entries during the eviction test. |

`CacheConsistencyTests` reused its race, version, epoch, metrics and eviction fixture and added three tests for the selected hit, two delayed misses and exhausted bootstrap. `CacheNotificationTests` and `BookInfoCacheTests` supply message validation and concurrent cache capacity and snapshot coverage. Tests completed without deadlocks, unexpected concurrency exceptions or unbounded waits. Every focused run included 12 controlled race rounds, for 60 rounds across five repetitions.

| Command | Result |
| --- | --- |
| `mvn -B -ntp -f frontend-service/pom.xml "-Dtest=CacheConsistencyTests,CacheNotificationTests,BookInfoCacheTests" test` | Five successful runs of 49 cases each. 245 executions, zero failures, errors or skips. |
| `mvn -B -ntp -f frontend-service/pom.xml package` | 120 cases, zero failures, errors or skips. Boot JAR packaged. |

The public search route still forwards uncached to Catalog during an info fence. The test observes a successful stub response during that interval. Visibility of a write through real Catalog search depends on Catalog-side coordination and the shared contract. Frontend startup and recovery require the real Catalog coordinator to make epoch registration and the pending snapshot consistent with durable write state. A mock registration verifies the Frontend half of that protocol.
