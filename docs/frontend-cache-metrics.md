# Frontend cache configuration and metrics

## Configuration

| Frontend setting | Environment | Default and behavior |
|---|---|---|
| `cache.enabled` | `CACHE_ENABLED` | `false`. Controls storage only. |
| `cache.max-entries` | `CACHE_MAX_ENTRIES` | `256`. Positive integer, validated at startup. |
| `cache.consistency-enabled` | `CACHE_CONSISTENCY_ENABLED` | `false`. Enables the provisional Catalog session protocol, even with storage disabled. |
| `catalog.coordinator-base-url` | `CATALOG_COORDINATOR_BASE_URL` | Required HTTP(S) origin when coordination is enabled. |
| `HTTP_CONNECT_TIMEOUT_MS` | `HTTP_CONNECT_TIMEOUT_MS` | `500`. Positive milliseconds for Catalog session connection. |
| `HTTP_INTERNAL_TIMEOUT_MS` | `HTTP_INTERNAL_TIMEOUT_MS` | `1500`. Positive milliseconds for Catalog session response. |

`CACHE_MAX_ENTRIES` and `CACHE_CONSISTENCY_ENABLED` are Frontend-local settings because the shared draft gives no names for these controls. Legacy mode uses both boolean settings at `false`. For the coordinated disabled-cache experiment, set only `CACHE_CONSISTENCY_ENABLED=true` and supply the coordinator origin. For the coordinated enabled-cache experiment, set both to `true`. Until Catalog integration is verified, use those enabled modes only with controlled fixtures. Pending reads return 503 immediately, so there is no read-wait setting.

Storage uses access-order LRU. The storage monitor spans only map access or mutation, with byte validation performed before entry insertion. Coordination uses lifecycle then per-book then storage lock order, with no HTTP under those locks. Eviction removes only a value and never resets a fence, operation history or generation. The cache has no TTL.

## Metrics

Read `BookInfoCache.metricsSnapshot()` from the local Spring bean or through the authenticated `GET /internal/cache/metrics` endpoint. The endpoint is read-only. Use a fresh Frontend process or take snapshots around a quiescent workload. LongAdder counters are thread-safe. The snapshot combines independent counter reads and the current size, so observations during concurrent activity are not an atomic point-in-time view.

| Field | Definition |
|---|---|
| `hits`, `misses` | Enabled-cache hit or admitted lookup with no value. Invalid IDs and pre-send coordination rejections count in neither. |
| `insertions` | Successful valid cache puts, including replacement. |
| `invalidations` | First acceptance of a fresh invalidation, even if the book had no cached value. Snapshot restoration does not increment it. |
| `duplicateInvalidations` | Exact invalidation replay that returned the existing ACK. |
| `evictions`, `entries` | Capacity removals and current cached values. Expiration, removal via notification and session clear are outside the eviction count. |
| `backendRequests`, `disabledBypasses` | Outbound book-info attempts, including errors, and such attempts when value caching is disabled. |
| `staleResponses`, `coordinationRejections` | Responses discarded by final epoch/generation validation and info reads rejected before dispatch while bootstrapping or pending. |
| `backendNanos`, `invalidationNanos` | Cumulative local monotonic elapsed time for Catalog info attempts and fresh invalidation acceptances. Invalidation time ends after local eviction, before ACK transport. |
| `hitRatio` | Fraction `hits / (hits + misses)`, or `0` if no enabled lookup was counted. Search and purchase are outside all these read metrics. |

## Actual functional verification

Each loopback Catalog stub run began with an empty cache and coordination enabled. After the first 100 sequential client reads, the test sent one invalidation, changed stock in the fixture, sent matching completion, then made two more reads. In enabled mode the first later read fetched the new value and the second served it from cache. Disabled mode issued both reads to Catalog while retaining the callback protocol.

| Mode and stage | Client requests | Catalog requests | Hits | Misses | Invalidations | Evictions | Failed requests | Hit ratio |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Enabled, before invalidation | 100 | 1 | 99 | 1 | 0 | 0 | 0 | 99.00% |
| Enabled, after invalidation and two reads | 102 | 2 | 100 | 2 | 1 | 0 | 0 | 98.04% |
| Disabled, before invalidation | 100 | 100 | 0 | 0 | 0 | 0 | 0 | 0.00% |
| Disabled, after invalidation and two reads | 102 | 102 | 0 | 0 | 1 | 0 | 0 | 0.00% |

A concurrent unit test verified 400 insertions and 392 evictions at capacity eight. A separate HTTP test evicted unrelated values during an in-flight lookup and while its book was fenced. The response was rejected, and the fence persisted until matching completion.

```powershell
mvn -B -ntp -f frontend-service/pom.xml package
mvn -B -ntp -f frontend-service/pom.xml '-Dtest=CacheConsistencyTests,BookInfoCacheTests' test
# Order packaging used a fresh temporary SPRING_DATASOURCE_URL.
mvn -B -ntp -f order-service/pom.xml package
```

The full Frontend suite passed 116 tests. Order passed 11. The focused command ran three more times, with 38 tests and zero failures or skips in each run. Each run repeated the 12 forced in-flight invalidation rounds. The Windows Maven Wrapper could not start Maven, so verification used Java 21.0.2 and installed Maven 3.9.11.

The real three-service `tests/lab1-regression.ps1` ran with `CACHE_ENABLED=false`, `CACHE_CONSISTENCY_ENABLED=false`, the unchanged isolated Catalog jar and temporary SQLite files. It passed all 10 checks, including one 200 and one 409 for the last copy, final stock zero and exactly one persisted order. Final latency measurements, Docker deployment and real distributed cache consistency remain separate integration work.
