# Lab 1 regression results

Verified on December 10, 2026. Scope covers Maher's A01–A04. Application code under test ended at `fd31e8f` (A03); the subsequent A04 changes add the regression runner and evidence. Catalog is unchanged from the architecture baseline `250ab60`.

## Changes verified

- **A01** preserves successful response shapes and media types and forwards expected JSON errors with their upstream status. Invalid book IDs receive 400. Backend connection failure returns 503; an upstream timeout returns 504. Unexpected server response bodies are replaced with safe JSON while retaining the status.
- **A02** validates the ID and queries Catalog for availability before using its existing conditional atomic decrement. A rejected decrement creates no order. An accepted decrement is followed by a local SQLite transaction and the compatible `bought book …` response. A save failure returns an error. The [purchase failure window](order-lab1-failure-window.md) explains why an ambiguous decrement cannot be retried safely in Lab 1.
- **A03** logs the Frontend operation, backend, method, status, outcome and elapsed time. Order logs the book ID, rejection stage or successful persistence, and elapsed time. Logs omit request bodies, sensitive headers and raw backend error diagnostics.

## Environment and commands

Windows PowerShell, Oracle JDK 21.0.2, Maven 3.9.11 and Python 3.13.3. The Maven wrapper failed before running Maven with `Cannot start maven from wrapper`, so the builds used installed Maven. Maven targets Java 17 as configured by the existing projects. Each Order build used a new temporary SQLite path via `SPRING_DATASOURCE_URL`.

```powershell
mvn -B -ntp -f frontend-service/pom.xml test
mvn -B -ntp -f order-service/pom.xml test
mvn -B -ntp -f frontend-service/pom.xml package
mvn -B -ntp -f order-service/pom.xml package
```

For Catalog, copied `catalog-service/pom.xml` and `catalog-service/src` into a unique temporary directory, pointed `SPRING_DATASOURCE_URL` at a new `catalog-smoke.db` there, and ran `mvn -B -ntp -f "$scratch/pom.xml" package`. The following invocation used that packaged jar and the two service jars. The runner starts real services on OS-assigned loopback ports, uses fresh SQLite files, and stops only processes it starts. It runs a temporary copy of the original PowerShell test script with its base URL changed to the isolated Frontend.

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tests/lab1-regression.ps1 `
  -CatalogJar "$env:TEMP/bazar-catalog-lab1-6068c4df-95d8-46e5-a42c-f8a4a06bd245/target/Catalog-Server-0.0.1-SNAPSHOT.jar" `
  -OrderJar order-service/target/project-0.0.1-SNAPSHOT.jar `
  -FrontendJar frontend-service/target/frontend-service-0.0.1-SNAPSHOT.jar
```

| Successful verification run | Passed | Failed or errored | Skipped | Result |
|---|---:|---:|---:|---|
| Frontend Maven tests in final package build | 12 | 0 | 0 | JAR packaged |
| Order Maven tests in final package build | 11 | 0 | 0 | JAR packaged |
| Unchanged Catalog copy, context smoke test and package | 1 | 0 | 0 | JAR packaged |
| Three real processes, original script plus five new assertions | 10 | 0 | 0 | Exit 0 |

### Coverage and expected outcomes

| Scenario | Test boundary | Expected and observed |
|---|---|---|
| Search, info and purchase | Frontend MockMvc and HTTP stubs; real suite | Existing array/object/message; HTTP 200 |
| Missing book or topic, out of stock, invalid ID | Frontend or Order MVC with stubs; real missing purchase and stock race | 404 or 409 with JSON for the existing backend errors; invalid IDs get 400 |
| Backend failure or timeout | Frontend stub exceptions; Order loopback HTTP fixture; real Catalog outage at Frontend | 503 for unavailability, 504 for timeout; unexpected backend error is sanitized |
| Availability before decrement and failure after lookup | Order MVC with loopback Catalog stub and mocked repository | GET before POST before save; no save on a failure, timeout, or last-copy rejection |
| Persistence failure | Order MVC with mocked repository | 500 safe JSON, no success message |
| Two concurrent buys of the last copy | Real Frontend, Order, Catalog and isolated SQLite | One 200, one 409; stock 1 → 0; exactly one Order row for book 2 after the Order process stopped |
| Request logging | Maven captured logs and real process logs | Service/operation/status visible; diagnostics and test exception messages absent from client responses |

### Actual output excerpts

```text
Concurrent purchase statuses: 200, 409
Catalog quantity: 1 -> 0
Persisted book 2 orders: 1
[PASS] Frontend returns JSON 503 when its Catalog is unavailable
Isolated regression totals: 10 passed, 0 failed, 0 skipped.
```

Message text from the isolated service logs:

```text
service=frontend operation=search backend=catalog method=GET status=200 outcome=response durationMs=191
service=order operation=purchase bookId=2 stage=decrement status=409 outcome=Item out of stock: 2 durationMs=20
bought book RPCs for Noobs. service=order operation=purchase bookId=2 status=200 availability=verified decrement=applied persistence=saved durationMs=23
service=frontend operation=info backend=catalog method=GET status=503 outcome=unavailable durationMs=3
```

Message text from the failure fixtures:

```text
service=frontend operation=purchase backend=order method=POST status=504 outcome=timeout durationMs=0
service=order operation=purchase bookId=2 stage=decrement status=504 outcome=Catalog request timed out durationMs=712
service=order operation=purchase bookId=2 stage=persistence status=500 outcome=Could not save order durationMs=6
```

## Limits and remaining work

Docker engine access was unavailable, so no container or volume-recreation tests ran. The real race uses two overlapping requests and one real Catalog database; replication is outside its scope. Actual timeout of Catalog was tested with a loopback HTTP stub and persistence failure with a mocked repository. The real suite did not induce transaction failure or an ambiguous commit in live Catalog. Order persistence was verified by a read-only SQLite query after exit, with no deployment-volume or restart test.

Lab 1 Catalog validation of negative price/stock, atomic combined administrative updates and Catalog application logging remain Mahmoud's work (B01–B03). Lab 2 replication, caching, load balancing, Docker integration and experiments are outside A01–A04 and have not been implemented by this work.
