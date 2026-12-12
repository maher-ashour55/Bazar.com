# Run and verify Bazar.com Lab 2

## Prerequisites

Use Docker Engine or Docker Desktop in Linux container mode and Docker Compose with `up --wait` support. The live deployment was verified with Docker Engine 29.9.2 and Compose v5.6.1. Docker builds use Maven 3.9 and Java 21 images. The Java modules target Java 17 bytecode. Local verification used JDK 21.0.8 and the repository’s Maven Wrapper, which runs Maven 3.9.15. The PowerShell deployment and Lab 1 regression scripts also need Python 3 with its standard `sqlite3` module.

## Checkout and start

```sh
git clone https://github.com/maher-ashour55/Bazar.com.git
cd Bazar.com
git switch main
```

Generate a fresh shared token before the first launch. In PowerShell, this sets it only for the current shell and its child processes. In a shell with OpenSSL, use `export INTERNAL_SERVICE_TOKEN="$(openssl rand -hex 32)"`.

```powershell
$tokenBytes = New-Object byte[] 32
$tokenGenerator = [Security.Cryptography.RandomNumberGenerator]::Create()
try { $tokenGenerator.GetBytes($tokenBytes) } finally { $tokenGenerator.Dispose() }
$env:INTERNAL_SERVICE_TOKEN = ([BitConverter]::ToString($tokenBytes)).Replace('-', '').ToLowerInvariant()
Remove-Variable tokenBytes,tokenGenerator
```

Alternatively, copy `.env.example` to the Git-ignored `.env` file and set the generated value there. Restrict local access to that file. Do not share the output of interpolated `docker compose config` or container environment inspection. Rotate the token consistently across all five services by recreating them with the same value and existing volumes.

```sh
docker compose config --quiet
docker compose build
docker compose up -d --wait
docker compose ps
```

Catalog and Order use Compose DNS and stay on its network. Frontend publishes only its configured host binding, loopback by default. Internal requests require `X-Internal-Service-Token` even if the corresponding route is reachable from the host.

| Service | Internal port | Host port | Volume | SQLite path |
| --- | ---: | ---: | --- | --- |
| `frontend-service` | 8083 | 8083 | | |
| `catalog-1` | 8081 | | `catalog-1-data` | `/app/data/catalog.db` |
| `catalog-2` | 8081 | | `catalog-2-data` | `/app/data/catalog.db` |
| `order-1` | 8082 | | `order-1-data` | `/app/data/orders.db` |
| `order-2` | 8082 | | `order-2-data` | `/app/data/orders.db` |

Compose prefixes the volume names with its project name. Keep the same project name when restarting or recreating containers with their existing data. Older Lab 1 volumes remain separate. For an upgrade that preserves existing records, take consistent backups and initialize both Catalog replicas with matching Lab 1 data before enabling replication.

## Runtime configuration

The Compose file sets the replica and dependency configuration. The service origins for Lab 2 omit endpoint suffixes.

| Variable | Applies to | Meaning |
| --- | --- | --- |
| `REPLICA_ID` | Catalog, Order | Fixed Compose service name. The replicas ending in `-1` coordinate writes. |
| `COORDINATOR_BASE_URL`, `PEER_BASE_URL` | Catalog, Order | Coordinator origin for that service pair and the other replica’s origin. |
| `SPRING_DATASOURCE_URL` | Catalog, Order | Per-replica SQLite JDBC URL. The mounted volume holds the database. |
| `FRONTEND_BASE_URL` | Catalog | Enables cache coordination and gives the Frontend callback origin. Leave unset for a standalone Catalog. |
| `CATALOG_REPLICA_URLS`, `ORDER_REPLICA_URLS` | Frontend | Comma-separated origins for round-robin routing. |
| `CATALOG_COORDINATOR_BASE_URL` | Frontend, Order | Catalog 1 origin used for cache bootstrap and purchase precheck/decrement. |
| `CATALOG_BASE_URL` | Order | Ordinary Catalog origin. Compose selects Catalog 1. |
| `CACHE_ENABLED`, `CACHE_CONSISTENCY_ENABLED` | Frontend | Compose enables caching and fencing. Set `CACHE_ENABLED=false` to bypass cache storage while retaining fencing. |
| `ORDER_REPLICATION_ENABLED` | Order | Enables fixed-coordinator Order replication. |
| `CATALOG_IDEMPOTENT_RETRY_ENABLED` | Order | Allows a pending Order to replay its Catalog decrement with the same key. |
| `HTTP_CONNECT_TIMEOUT_MS`, `HTTP_INTERNAL_TIMEOUT_MS` | Catalog and peer protocol clients | Catalog defaults to 500 ms to connect and 1500 ms for replication, cache callbacks, and read-state requests. |
| `HTTP_CATALOG_WRITE_TIMEOUT_MS` | Catalog, Order | Defaults to 15000 ms for a secondary Catalog forward or Order’s keyed Catalog decrement. |
| `CATALOG_RECOVERY_DELAY_MS` | Catalog | Delay between scheduled recovery attempts, default 2000. |
| `INTERNAL_SERVICE_TOKEN` | All five services | Required by Compose and whenever the corresponding coordinated protocol is enabled. Standalone Lab 1 does not require it. Use the same value in all participating processes. |
| `CACHE_MAX_ENTRIES` | Frontend | LRU capacity, default 256. |
| `ORDER_BASE_URL`, `CATALOG_BASE_URL` | Frontend | Standalone fallbacks. Default to `http://localhost:8082/api/order` and `http://localhost:8081/api/catalog`. |
| `FRONTEND_BACKEND_CONNECT_TIMEOUT`, `FRONTEND_BACKEND_READ_TIMEOUT`, `FRONTEND_BACKEND_PURCHASE_TIMEOUT` | Frontend | `1s` connect, `3500ms` search/info, `30s` purchase. |
| `CATALOG_CONNECT_TIMEOUT`, `CATALOG_READ_TIMEOUT` | Order | `1s` connect and `2s` for precheck or standalone Catalog requests. |
| `HTTP_ORDER_WRITE_TIMEOUT_MS` | Order | Defaults to 30000. O2 caps forwarding at 25000. |
| `BAZAR_FRONTEND_BIND_ADDRESS`, `BAZAR_FRONTEND_PORT` | Compose | Defaults are `127.0.0.1` and `8083`. Set explicitly for a remote demonstration on a trusted network. |

## HTTP requests

| Scope | Endpoints |
| --- | --- |
| Frontend | `GET /search/{topic}`, `GET /info/{id}`, `POST /purchase/{id}` |
| Catalog | `GET /api/catalog/search/{topic}`, `GET /api/catalog/info/{id}`, `PUT /api/catalog/update/{id}`, `POST /api/catalog/decrement/{id}` |
| Order | `POST /api/order/purchase/{id}` |
| Readiness | `GET /internal/health/ready` on each service |
| Liveness | `GET /internal/health/live` on each service |
| Dependency availability | `GET /internal/health/write-availability` on Catalog and Order. Diagnostic only. |

```powershell
Invoke-RestMethod 'http://localhost:8083/search/distributed%20systems'
Invoke-RestMethod 'http://localhost:8083/info/2'

$key = [guid]::NewGuid().ToString()
Invoke-RestMethod -Method Post 'http://localhost:8083/purchase/2' -Headers @{'Idempotency-Key' = $key}

$updateKey = [guid]::NewGuid().ToString()
'{"price":19.25,"quantity":3}' | docker compose exec -T frontend-service curl -fsS -X PUT `
  -H 'Content-Type: application/json' -H "Idempotency-Key: $updateKey" --data-binary '@-' `
  http://catalog-2:8081/api/catalog/update/2
```

A repeat of a purchase or administrative update should reuse the original UUID and input. Use a fresh UUID for a new operation. A successful info response contains `title`, `quantity`, and `price`. Purchase returns a `message`. A 503 or 504 with `WRITE_PENDING` can indicate a committed local mutation that still needs reconciliation.

## Health, logs, persistence, and shutdown

```sh
docker compose ps
curl http://localhost:8083/internal/health/ready
docker compose exec -T frontend-service curl -fsS http://catalog-2:8081/internal/health/ready
docker compose exec -T frontend-service curl -fsS http://order-2:8082/internal/health/ready
docker compose logs --tail=100 frontend-service catalog-1 catalog-2 order-1 order-2
docker compose down
```

To run the automated persistence check in an isolated project, use the PowerShell command below. It copies each replica’s database while the test stack is idle, reads the copies with SQLite, and compares stored rows before restart, after restart, and after recreating all five containers. It records the logs and removes its disposable Docker resources. The printed evidence folder contains the copied fixtures and results.

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\tests\lab2-deployment.ps1
```

For regular shutdown, `docker compose down` keeps the four volumes. To restart an existing deployment with its persisted data, run `docker compose up -d --wait` with the same project name.

Liveness checks the process. Readiness checks local initialization and storage, also the coordinator from each secondary and the installed cache session from Frontend. Write availability samples the necessary dependencies. It can change before the next request and does not certify an individual journal. Compose startup uses readiness only, so the Catalog coordinator can start before Frontend registers.

## Local tests

Run these commands from the repository root in PowerShell. Set `JAVA_HOME` to your installed JDK and put its `bin` directory first on `PATH`. The Lab 1 script starts and stops the actual Java processes, so a launcher that spawns a child JVM can interfere with its unavailable-service assertion.

```powershell
$env:Path = (Join-Path $env:JAVA_HOME 'bin') + [IO.Path]::PathSeparator + $env:Path
.\catalog-service\mvnw.cmd -B -ntp -f catalog-service/pom.xml test
.\catalog-service\mvnw.cmd -B -ntp -f catalog-service/pom.xml package
.\frontend-service\mvnw.cmd -B -ntp -f frontend-service/pom.xml package
.\order-service\mvnw.cmd -B -ntp -f order-service/pom.xml package
powershell -NoProfile -ExecutionPolicy Bypass -File .\tests\lab1-regression.ps1 `
  -CatalogJar catalog-service/target/Catalog-Server-0.0.1-SNAPSHOT.jar `
  -OrderJar order-service/target/project-0.0.1-SNAPSHOT.jar `
  -FrontendJar frontend-service/target/frontend-service-0.0.1-SNAPSHOT.jar
```

## Troubleshooting

- If host port 8083 is occupied, set `BAZAR_FRONTEND_PORT` before startup and use the new port in requests.
- If Frontend readiness remains down, check Catalog 1’s health and the Frontend bootstrap log. Once Catalog 1 is healthy, restart Frontend if its registration retries were exhausted.
- If a request stays pending, check both Catalog and Order logs by operation UUID. Restore the failed dependency and replay the original UUID. See [the Catalog recovery procedure](lab2-catalog.md#failure-behavior-and-operator-recovery) for a lost volume or version conflict.
- For SQLite startup errors, check the database path, the volume mounted at `/app/data`, and its write permissions. For stale data after switching projects, check the project name and volume mounts.
- If a Windows synced directory locks Maven artifacts during packaging, run the same wrapper commands from a clean checkout outside that directory.

The recorded live results and the tests used to verify these commands are in [deployment results](lab2-deployment-results.md) and [Catalog verification](lab2-catalog.md#verification).
