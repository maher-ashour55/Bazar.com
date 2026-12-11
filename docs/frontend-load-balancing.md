# Frontend backend configuration and round-robin routing

A05 configures Catalog and Order addresses independently. A06 sends each valid request to one address in the appropriate group. The Frontend public routes, responses, and A01 timeout and error semantics remain in place.

## Configuration

| Group | Spring property | Environment variable | Legacy property and variable | Legacy default |
|---|---|---|---|---|
| Catalog | `catalog.replica-urls` | `CATALOG_REPLICA_URLS` | `catalog.base-url`, `CATALOG_BASE_URL` | `http://localhost:8081/api/catalog` |
| Order | `order.replica-urls` | `ORDER_REPLICA_URLS` | `order.base-url`, `ORDER_BASE_URL` | `http://localhost:8082/api/order` |

For each group, the replica list takes precedence whenever it is supplied, even with one entry. If it is absent, Frontend uses that group's legacy URL, including its existing path prefix. The two groups can use different modes. An explicitly blank list or an empty element fails startup. Spring property and environment aliases use the application's environment precedence.

Replica lists accept comma-separated HTTP or HTTPS origins. Frontend strips surrounding whitespace and trailing slashes, and appends `/api/catalog` or `/api/order` once. Supply origins without an API or proxy path in the replica list. A legacy URL can still carry a custom path. Startup rejects malformed URLs, invalid hosts or ports, credentials, queries, fragments and duplicates after normalizing host/scheme case, default ports and trailing slashes. Diagnostics identify the property and entry number without echoing the value.

For single-replica Lab 1 mode, leave the replica-list variables unset and use the defaults, or set legacy values explicitly.

```powershell
$env:CATALOG_BASE_URL = 'http://localhost:8081/api/catalog'
$env:ORDER_BASE_URL = 'http://localhost:8082/api/order'
```

Two-replica example based on the proposed Compose DNS names. These values require the corresponding hosts on the deployment network and still await joint approval with Mahmoud.

```powershell
$env:CATALOG_REPLICA_URLS = 'http://catalog-1:8081,http://catalog-2:8081'
$env:ORDER_REPLICA_URLS = 'http://order-1:8082,http://order-2:8082'
```

Existing HTTP timeouts remain `frontend.backend.connect-timeout` (1 second by default) and `frontend.backend.read-timeout` (5 seconds by default).

## Routing and failure behavior

Each group owns an immutable URI list and its own `AtomicInteger`. Selection reserves the current slot with an atomic update and wraps from the last index to zero. The index stays within the list bounds, including when the list contains just one address. The HTTP call runs after selection without holding a selector lock. Parallel requests may complete in any order.

| Public request | Example backend route with two addresses per group |
|---|---|
| First `GET /search/distributed%20systems` | `catalog-1:8081/api/catalog/search/distributed%20systems` |
| First `POST /purchase/2` | `order-1:8082/api/order/purchase/2` |
| Next `GET /info/2` | `catalog-2:8081/api/catalog/info/2` |
| Next `POST /purchase/2` | `order-2:8082/api/order/purchase/2` |

A failed attempt consumes its slot. The next request advances normally. Connection failure returns JSON `503` and timeout returns JSON `504`. Expected backend errors such as JSON `409` retain their status and media type. Frontend sends no automatic purchase retries, including after a timeout, because the first attempt may have committed remotely. Reads also use one attempt in this phase. Existing logs now include the selected host and port when explicit, without the URL path, credentials, query or request body.

## Verification

Verified with Java 21.0.2 and installed Maven 3.9.11. The Windows Maven Wrapper could not start Maven.

```powershell
mvn -B -ntp -f frontend-service/pom.xml package
# Order Maven smoke test used SPRING_DATASOURCE_URL pointing to a fresh temporary SQLite file.
mvn -B -ntp -f order-service/pom.xml package

powershell -NoProfile -ExecutionPolicy Bypass -File tests/lab1-regression.ps1 `
  -CatalogJar "$env:TEMP/bazar-catalog-lab1-6068c4df-95d8-46e5-a42c-f8a4a06bd245/target/Catalog-Server-0.0.1-SNAPSHOT.jar" `
  -OrderJar order-service/target/project-0.0.1-SNAPSHOT.jar `
  -FrontendJar frontend-service/target/frontend-service-0.0.1-SNAPSHOT.jar
```

A05 packaged with 31 tests passing. The final Frontend package ran 44 tests and the Order package ran 11, all passing with zero failures and skips. The existing Lab 1 regression against real single-instance services passed all 10 checks using isolated SQLite files. The last-copy scenario produced one `200`, one `409`, final stock zero, and one persisted order.

The HTTP routing tests used four independent loopback stubs reached through the actual Frontend HTTP client, with the public controller exercised via MockMvc. Stub purchases wrote no inventory or orders.

| Routing experiment | Requests | Replica 1 | Replica 2 | Failed |
|---|---:|---:|---:|---:|
| Sequential Catalog | 100 | 50 | 50 | 0 |
| Sequential Order | 100 | 50 | 50 | 0 |
| Concurrent HTTP Catalog | 24 | 12 | 12 | 0 |
| Concurrent HTTP Order | 24 | 12 | 12 | 0 |

The selector unit test recorded 1,200 concurrent selections from eight workers with 400 selections per replica across three replicas and no invalid addresses. A separate test withheld a purchase reply after the first stub recorded it. Frontend returned `504` with one call to that replica and no call to the other replica until a new client request.

Compose wiring and service-name approval belong to Mahmoud and the joint deployment review. Real replica synchronization, write coordination, availability handling and cache behavior require later Catalog, Order and Frontend tasks. This phase verified routing and legacy compatibility without deploying a replicated system or running Docker and Lab 2 performance experiments.
