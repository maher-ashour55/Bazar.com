# Frontend book information cache

A07 implements the in-process, read-through lookup cache described in Lab 2 pp. 1–2. It applies to `GET /info/{id}`. The existing Catalog response contains `title`, `quantity` and `price`. The positive integer in the route is the cache key. If a response explicitly includes an `id`, it must match the key. Cached responses preserve the original JSON bytes, including extra fields, and their JSON media type.

## Activation and limits

`cache.enabled` uses the existing proposed `CACHE_ENABLED` environment variable. It defaults to `false` for this intermediate phase. Disabled lookups always use the existing Catalog selector. Use `CACHE_ENABLED=true` for controlled, isolated reads. The proposed final architecture default is deferred until the invalidation and write coordination work is ready.

`BookInfoCache` uses a `ConcurrentHashMap` with internal `get`, `store`, `remove` and `clear` operations. It copies the body before validation and storage, and gives each cache reader a fresh byte array. Individual reads, inserts and removals can run concurrently. The cache has no size limit, TTL or eviction policy. Entries remain until removed, replaced, cleared or the process restarts.

A hit returns HTTP 200 with the cached JSON and leaves the Catalog round-robin index untouched. A miss takes one turn in the Catalog selector and sends one request. The cache takes no lock across the network call. Overlapping misses for the same book can both reach Catalog and store their own valid snapshots. A07 does not coalesce these requests or guarantee which concurrent snapshot remains.

```mermaid
flowchart TD
    A["GET /info/{id}, validate positive integer"] --> B{"Cache enabled?"}
    B -->|No| D["Select one Catalog replica and issue GET"]
    B -->|Yes| C{"Entry for this book?"}
    C -->|Hit| H["Return stored status 200, JSON media type and body"]
    C -->|Miss| D
    D --> E{"Cache enabled and eligible response?"}
    E -->|Yes| F["Store a defensive snapshot"]
    E -->|No| G["Return existing forwarded response or HTTP error"]
    F --> G
```

## Requirement mapping

| A07 requirement | Implementation and evidence |
|---|---|
| Cache book lookups by validated ID with safe local access | Integer keys, concurrent map, copied snapshots and tests of retrieval, replacement, removal and concurrent operations |
| Hits skip the backend and leave routing state untouched | The HTTP test requests book 2 twice, then book 3. Only the two misses reach Catalog, in replica order. A concurrent test serves 24 further hits without a Catalog call. |
| Cache only valid successful book info | Insertion requires status 200, JSON, one well-formed object, a title, nonnegative integral stock and a finite nonnegative numeric price. A mismatch, duplicate JSON field or trailing extra value is rejected. |
| Preserve existing response behavior | Backend statuses and timeouts use the existing forwarding logic. A malformed upstream 200 is forwarded as before and excluded from storage. Cache diagnostics record hit, miss and insertion decisions at DEBUG without logging response bodies. |
| Keep other operations uncached | Search continues to use Catalog round-robin. Each purchase continues to use one Order replica with no automatic retry. Administrative write responses are outside the cache. |

## Verification

Verified on December 10, 2026 with Java 21.0.2 and installed Maven 3.9.11. The Windows Maven Wrapper failed before starting Maven. The Order build used `SPRING_DATASOURCE_URL` set to a fresh temporary SQLite file.

```powershell
mvn -B -ntp -f frontend-service/pom.xml package
mvn -B -ntp -f order-service/pom.xml package

$env:CACHE_ENABLED = 'false'
powershell -NoProfile -ExecutionPolicy Bypass -File tests/lab1-regression.ps1 `
  -CatalogJar "$env:TEMP/bazar-catalog-lab1-6068c4df-95d8-46e5-a42c-f8a4a06bd245/target/Catalog-Server-0.0.1-SNAPSHOT.jar" `
  -OrderJar order-service/target/project-0.0.1-SNAPSHOT.jar `
  -FrontendJar frontend-service/target/frontend-service-0.0.1-SNAPSHOT.jar
```

| Suite | Passed | Failed | Skipped |
|---|---:|---:|---:|
| Complete Frontend build | 90 | 0 | 0 |
| Cache unit tests, included above | 24 | 0 | 0 |
| Frontend cache tests with independent loopback HTTP stubs, included above | 20 | 0 | 0 |
| Order build | 11 | 0 | 0 |
| Real three-service Lab 1 regression with cache disabled | 10 | 0 | 0 |

Both application packages built successfully. The real regression used disposable SQLite files. Its last-copy test returned one 200 and one 409, left quantity at zero and persisted exactly one order for the tested book. The stub tests observed two Catalog requests for two overlapping misses of the same ID and two for two overlapping misses of different IDs.

### Functional request reduction

Each run used 100 sequential lookups for a single ID against HTTP stubs and started with an empty cache.

| Cache mode | Client requests | Catalog requests | Responses served without a Catalog call | Failures | Request reduction |
|---|---:|---:|---:|---:|---:|
| Disabled | 100 | 100 | 0 | 0 | 0% baseline |
| Enabled | 100 | 1 | 99 | 0 | 99% |

Reduction is `(100 - 1) / 100 × 100 = 99%`. This measures backend call counts. Lab 2 latency benchmarking remains in A19–A21.

## Dependencies and remaining limitations

### A08 receiver checkpoint

A08 adds the proposed Catalog callbacks `POST /internal/cache/invalidate/{id}` and `POST /internal/cache/complete/{id}`. Both require a JSON body with UUID `operationId` and `epoch`, plus an identical UUID `Idempotency-Key` header. Invalidation takes nonnegative `baseVersion` and ACKs with `{operationId,epoch,state:"FENCED"}` after eviction and pending registration. Completion takes `outcome` and `version` and ACKs with state `RELEASED` for the matching operation. Exact replays retain their ACK. Invalid requests, conflicts and unavailable sessions are rejected.

At this checkpoint the receiver was tested with a mock-installed session. `CACHE_CONSISTENCY_ENABLED` defaults to false, and coordinated info reads remain closed until A09 supplies the read fence and session bootstrap. These paths assume a trusted private network. Their names alone do not restrict access, and no shared authentication scheme has been approved.

A07 has local thread safety only. It does not implement server-push invalidation or distributed cache consistency. A purchase or administrative update can leave stale stock and cost in the enabled cache. Keep the cache off for unrestricted workloads with concurrent writes until A08 adds the Frontend invalidation receiver, Mahmoud implements the Catalog sender, and A09 coordinates reads with pending writes. A10 covers the broader cache configuration and metrics. Docker and real replicated-cache consistency tests were outside this verification.
