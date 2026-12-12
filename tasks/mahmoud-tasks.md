# Package B — Mahmoud Toma

**Branch:** `feature/lab2-catalog`  
**Estimated effort:** Approximately 40% of total implementation effort  
**Planned implementation commits:** 17

## Scope and responsibilities

Lab 1 completion covers Catalog input validation, atomic updates and useful request/error logs. Lab 2 ownership covers all seven books, coordinated Catalog replication, cache invalidation messages, Catalog tests and official optional Dockerization as part of the agreed delivery. Own independent volumes, readiness, deployment evidence and setup documentation.

## Exclusive ownership

- `catalog-service/**`, including its Dockerfile, SQL and service tests.
- Root `docker-compose.yml` and `README.md`.
- New deployment test `tests/lab2-deployment.ps1` and new artifacts `docs/lab2-setup.md`, `docs/lab2-catalog.md`, `docs/lab2-catalog-output.txt` and `docs/lab2-deployment-results.md`.

**Out of scope:** Frontend and Order code and tests, cross-service integration, benchmark experiments and final report, program output and submission belong to Maher. Preserve the existing Lab 1 PDF, program output, setup notes and test script as historical artifacts. Store new evidence in the paths above.

## Shared architecture and API contract

Lab 1 baseline: `Lab1-v3.pdf`, pp. 1–6. Lab 2 authority: `rest lab.pdf`, pp. 1–4. Mandatory Lab 2 work includes the seven-book catalog, one Frontend, two Catalog and two Order replicas with independent on-disk databases, read-through in-memory lookup caching, load balancing, REST, server-push invalidation before writes, replica synchronization, experiments and GitHub deliverables. Dockerization is officially optional and included in the team delivery. Integrated caching, per-request round-robin, synchronous acknowledgements, SQLite, and operation tracking are team choices. Cache size limits and LRU are optional. Health checks are a team deployment enhancement.

### Topology and compatibility

Use one Frontend, two Catalog replicas and two Order replicas. The Docker target is five containers and four independent database volumes. Proposed Compose DNS names and internal ports are `frontend-service:8083`, `catalog-1:8081`, `catalog-2:8081`, `order-1:8082` and `order-2:8082`. Publish Frontend on host port 8083. Proposed local paths are `/app/data/catalog.db` and `/app/data/orders.db` on per-instance volumes. Each replica runs the same service code as its peer. A deployment smoke test verifies the topology and independent mounts.

| Service | Existing REST contract to preserve |
|---|---|
| Frontend | `GET /search/{topic}` → `[{id,title}]`; `GET /info/{id}` → `{title,quantity,price}`; `POST /purchase/{id}` → `{message}` |
| Catalog | `GET /api/catalog/search/{topic}`; `GET /api/catalog/info/{id}`; `PUT /api/catalog/update/{id}` with `{price?,quantity?}`; `POST /api/catalog/decrement/{id}` |
| Order | `POST /api/order/purchase/{id}` |

Catalog writes return book information on success. Preserve integer item IDs, JSON and existing expected 400/404/409 outcomes. Agree on upstream-unavailable and indeterminate-write statuses and error bodies. Frontend uses independent thread-safe round-robin selectors for Catalog and Order requests that reach a backend. Cache book lookups by ID. Search can remain uncached because lookup data is the required cache scope. Route all purchases and updates to the responsible backend.

### Protocol to agree before peer-facing implementation

- Proposed Catalog-to-Frontend calls are `POST /internal/cache/invalidate/{id}` and `POST /internal/cache/complete/{id}`. Agree on schemas and status codes for these calls and both replica protocols. Include book ID, operation ID, origin replica, expected version or generation, and final outcome where relevant. Define ACK scope, timeout boundaries, duplicate ACK behavior and rejection of conflicting payloads with the same ID.
- Agree on deterministic cross-replica write ownership or sequencing. A local lock in each replica cannot order writes across both replicas. Both public replicas can accept requests and forward mutations to the agreed coordinator. Define concurrent ordering by book or stream, replica apply rules, order ID allocation, and idempotent replay. Keep authoritative stock decrement conditional and atomic. Order replication must never perform a second Catalog decrement. Decide how one purchase operation ID reaches Catalog and survives retries.
- Proposed cache fence: atomically record the pending operation and advance the book generation before acknowledging invalidation. Evict the cached value. A cache fill may publish only when its captured generation still matches and no operation is pending. Block or reject reads for fenced items if a replica could still serve an intermediate value. Validate generation again before returning an in-flight lookup. Clear the fence only after an acknowledged final outcome that makes reads safe, handling multiple pending IDs independently. Duplicate, delayed, or out-of-order completion must never clear a newer operation. On Frontend restart, recover outstanding fences or keep affected reads unavailable until replicas have safe versions. Apply safe fencing even when cache storage is disabled.
- Catalog invalidates and waits for ACK before changing either copy of lookup data. Catalog completes the invalidation after both copies have synchronized. Order confirms purchase only after required Catalog and Order synchronization. Agree whether the public success response also waits for completion ACK and how ACK loss is resolved. Pre-write invalidation and synchronous replication alone do not establish strong consistency.
- Record timeout and partial-apply outcomes durably where needed. After a missing ACK, distinguish a confirmed abort from an indeterminate commit. Hold the fence while reads would be unsafe, record what each replica committed, and replay or reconcile using the same operation ID before reopening reads. Specify recovery for a stock decrement followed by Order failure and prevent retry from repeating a committed decrement. Define manual recovery and bound retries. Consensus, automatic failover and distributed transactions are outside the agreed scope.
- Agree on DNS names, internal and host ports, URL formats, replica IDs, database paths, and configuration names before B13. Proposed variables: `CATALOG_REPLICA_URLS`, `ORDER_REPLICA_URLS`, `REPLICA_ID`, `PEER_BASE_URL`, `FRONTEND_BASE_URL`, `SPRING_DATASOURCE_URL`, `CACHE_ENABLED` and explicit timeout settings. Agree on defaults, disabled-cache behavior and operation-ID propagation through the public compatibility layer.
- Use mock Catalog, Order and Frontend peers to validate requests, ACK ordering, retry and error semantics independently. Both owners review the same contract before wiring real services. Final integration verifies behavior over REST and across both pairs of replicas.

## Implementation phases

## Phase 1 — Lab 1 Completion

### B01 — Reject invalid administrative updates at the Catalog boundary

**Planned commit message:** `fix(catalog): validate price and stock updates`

**Objective:** Reject invalid administrative updates at the Catalog boundary.

**Tasks:**

- [x] Reject negative prices.
- [x] Reject negative stock quantities.
- [x] Validate administrative update requests.
- [x] Return appropriate HTTP errors.

**Acceptance criteria:**

- [x] Verify 400 for negative price, negative quantity and empty update; confirm no database mutation.
- [x] Record the test command and observed result for B01; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`2ceb020`](https://github.com/maher-ashour55/Bazar.com/commit/2ceb020). [Catalog validation](../catalog-service/src/main/java/dos/catalogserver/Model/UpdateRequest.java). [Catalog test](../catalog-service/src/test/java/dos/catalogserver/CatalogServerApplicationTests.java). [Current verification](../docs/lab2-pre-integration-fixes.md). Zero is allowed. Invalid payload validation runs before forwarding or writes.

**Owned files:** `catalog-service/src/main/java/dos/catalogserver/{Controller,Service,Model,Exception}/`.

**Dependencies:** independent.

**Status:** Completed.

### B02 — Apply combined changes atomically and preserve conditional decrement

**Planned commit message:** `fix(catalog): improve atomic updates and database queries`

**Objective:** Apply combined changes atomically and preserve conditional decrement.

**Tasks:**

- [x] Make combined price and stock updates atomic.
- [x] Preserve atomic stock decrement.
- [x] Prevent negative inventory.
- [x] Review database query correctness.
- [x] Preserve existing API compatibility.

**Acceptance criteria:**

- [x] Test paired field updates, failed updates and competing last-copy decrements.
- [x] Record the test command and observed result for B02; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`2ceb020`](https://github.com/maher-ashour55/Bazar.com/commit/2ceb020). [Atomic SQL](../catalog-service/src/main/java/dos/catalogserver/Repository/CatalogJournal.java). [Catalog test](../catalog-service/src/test/java/dos/catalogserver/CatalogQueryAndPersistenceTests.java). [Current verification](../docs/lab2-pre-integration-fixes.md). SQLite rolls back row and version on journal failure.

**Owned files:** `catalog-service/src/main/java/dos/catalogserver/{Repository,Service}/`, `catalog-service/src/main/resources/schema.sql`.

**Dependencies:** B01.

**Status:** Completed.

### B03 — Return consistent Catalog errors and log operation outcomes

**Planned commit message:** `feat(catalog): improve error handling and request logging`

**Objective:** Return consistent Catalog errors and log operation outcomes.

**Tasks:**

- [x] Consistent Catalog errors.
- [x] Missing book handling.
- [x] Invalid update handling.
- [x] Search request logging.
- [x] Information request logging.
- [x] Stock update logging.

**Acceptance criteria:**

- [ ] Test missing book, invalid update and success; verify operation logs carry request context.
- [x] Record the test command and observed result for B03; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`2ceb020`](https://github.com/maher-ashour55/Bazar.com/commit/2ceb020). [JSON and request logs](../catalog-service/src/main/java/dos/catalogserver/Exception/GlobalExceptionHandler.java). [Catalog test](../catalog-service/src/test/java/dos/catalogserver/CatalogHardeningTests.java). [Current verification](../docs/lab2-pre-integration-fixes.md). Read-state transport timeouts are classified as 504. Exact per-error log assertions remain open.

**Owned files:** `catalog-service/src/main/java/dos/catalogserver/{Controller,Exception,Service}/`.

**Dependencies:** B01–B02.

**Status:** Partially complete.

## Phase 2 — Catalog Replication

### B04 — Seed exactly the seven required books on fresh replicas

**Planned commit message:** `feat(catalog): add three new books`

**Objective:** Seed exactly the seven required books on fresh replicas.

**Tasks:**

- [x] How to finish Project 3 on time
- [x] Why theory classes are so hard.
- [x] Spring in the Pioneer Valley
- [x] Preserve the original four books.
- [x] Initialize seven books consistently.
- [x] Define reasonable prices, stock quantities, and topics if unspecified.
- [x] Document any assumptions.
- [x] Prevent duplicate initialization.
- [x] Allocate stable IDs 5–7 in title order, or agree on an equivalent migration that preserves IDs 1–4; record the chosen topics, prices and stock.

**Acceptance criteria:**

- [x] Initialize twice and compare both catalogs; assert title spelling and stable IDs after restart.
- [x] Record the test command and observed result for B04; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`2ceb020`](https://github.com/maher-ashour55/Bazar.com/commit/2ceb020). [Seven seeds](../catalog-service/src/main/resources/data.sql). [Catalog test](../catalog-service/src/test/java/dos/catalogserver/CatalogQueryAndPersistenceTests.java). [Current verification](../docs/lab2-pre-integration-fixes.md). Stable IDs and the original four rows are preserved across restart.

**Owned files:** `catalog-service/src/main/resources/data.sql`, `docs/lab2-catalog.md`.

**Dependencies:** independent; agree stable IDs and document seed defaults.

**Status:** Completed.

### B05 — Configure independent Catalog replicas using identical seeds

**Planned commit message:** `feat(catalog): configure independent catalog replicas`

**Objective:** Configure independent Catalog replicas using identical seeds.

**Tasks:**

- [x] Configure two Catalog instances.
- [x] Independent SQLite database paths.
- [x] Replica identifiers.
- [x] Peer replica configuration.
- [x] Identical initial catalog data.
- [x] Compatible Dockerfile and runtime configuration.

**Acceptance criteria:**

- [x] Verify separate database files, replica IDs and identical seeded data.
- [x] Record the test command and observed result for B05; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`9dcdd98`](https://github.com/maher-ashour55/Bazar.com/commit/9dcdd98). [Independent replica configuration](../catalog-service/src/main/java/dos/catalogserver/config/CatalogSettings.java). [Catalog test](../catalog-service/src/test/java/dos/catalogserver/CatalogReplicationTests.java). [Current verification](../docs/lab2-pre-integration-fixes.md). Replicas opened independent SQLite files; mount definitions were statically checked.

**Owned files:** `catalog-service/src/main/resources/`, `catalog-service/src/main/java/`, `catalog-service/Dockerfile`.

**Dependencies:** B04; shared deployment configuration.

**Status:** Completed.

### B06 — Apply all Catalog writes to both replicas before returning success

**Planned commit message:** `feat(catalog): implement synchronous catalog replication`

**Objective:** Apply all Catalog writes to both replicas before returning success.

**Tasks:**

- [x] Internal REST replication endpoints.
- [x] Replicate price updates.
- [x] Replicate stock updates.
- [x] Replicate purchase-related stock decrements.
- [x] Require replica acknowledgement.
- [x] Prevent replication loops.

**Acceptance criteria:**

- [x] Test price, quantity and decrement replication with a delayed ACK and assert no replication loops.
- [x] Record the test command and observed result for B06; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`9dcdd98`](https://github.com/maher-ashour55/Bazar.com/commit/9dcdd98). [Synchronous apply](../catalog-service/src/main/java/dos/catalogserver/Service/CatalogWrites.java). [Catalog test](../catalog-service/src/test/java/dos/catalogserver/CatalogReplicationTests.java). [Current verification](../docs/lab2-pre-integration-fixes.md). The coordinator waits for the peer; exact replay preserves versions.

**Owned files:** `catalog-service/src/main/java/`, `catalog-service/src/main/resources/schema.sql`.

**Dependencies:** B05; shared replica-write contract.

**Status:** Completed.

### B07 — Order conflicting writes across both Catalog instances

**Planned commit message:** `feat(catalog): coordinate concurrent writes and prevent overselling`

**Objective:** Order conflicting writes across both Catalog instances.

**Tasks:**

- [x] Coordinate writes across both replicas.
- [x] Prevent conflicting concurrent updates.
- [x] Preserve atomic stock decrement.
- [x] Prevent selling the last available copy twice.
- [x] Ensure consistent inventory across replicas.

**Acceptance criteria:**

- [x] Send two last-copy decrements through different replicas; verify one success and equal nonnegative stock.
- [x] Record the test command and observed result for B07; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`9dcdd98`](https://github.com/maher-ashour55/Bazar.com/commit/9dcdd98). [Serialized Catalog mutations](../catalog-service/src/main/java/dos/catalogserver/Service/CatalogWrites.java). [Catalog test](../catalog-service/src/test/java/dos/catalogserver/CatalogHardeningTests.java). [Current verification](../docs/lab2-pre-integration-fixes.md). The write gate remains global to preserve ordering with epoch registration.

**Owned files:** `catalog-service/src/main/java/`, `catalog-service/src/main/resources/schema.sql`.

**Dependencies:** B06; agree coordinator and ordering rules.

**Status:** Completed.

### B08 — Fence Frontend lookup data before Catalog writes

**Planned commit message:** `feat(catalog): implement server-push cache invalidation`

**Objective:** Fence Frontend lookup data before Catalog writes.

**Tasks:**

- [x] Send invalidation requests before database writes.
- [x] Wait for the required invalidation acknowledgement.
- [x] Notify the Frontend after successful synchronized writes.
- [x] Handle operation identifiers.
- [x] Follow the shared cache consistency contract.
- [x] Cover both purchases and administrative updates.

**Acceptance criteria:**

- [x] With a mock Frontend, assert invalidate ACK precedes mutation and completion follows peer synchronization.
- [x] Record the test command and observed result for B08; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`d362386`](https://github.com/maher-ashour55/Bazar.com/commit/d362386). [Authenticated callbacks](../catalog-service/src/main/java/dos/catalogserver/Service/CatalogPeer.java). [Catalog test](../catalog-service/src/test/java/dos/catalogserver/CatalogCacheTests.java). [Current verification](../docs/lab2-pre-integration-fixes.md). The five-JVM harness exercises the real cache callback path.

**Owned files:** `catalog-service/src/main/java/`, `catalog-service/src/main/resources/application.properties`.

**Dependencies:** B06–B07; shared invalidation contract; mock Frontend.

**Status:** Completed.

### B09 — Make Catalog retries idempotent and define recovery after partial apply

**Planned commit message:** `fix(catalog): handle replication failures and duplicate operations`

**Objective:** Make Catalog retries idempotent and define recovery after partial apply.

**Tasks:**

- [x] Idempotent replication operations.
- [x] Duplicate update prevention.
- [x] Timeout handling.
- [x] Safe retry behavior.
- [x] Partial replication failure handling.
- [x] Document recovery behavior.
- [x] Avoid reporting successful writes when required synchronization fails.

**Acceptance criteria:**

- [x] Drop a peer ACK after apply, retry the same ID, and verify identical replicas with no repeated decrement.
- [x] Record the test command and observed result for B09; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`d362386`](https://github.com/maher-ashour55/Bazar.com/commit/d362386). [Durable replay](../catalog-service/src/main/java/dos/catalogserver/Repository/CatalogJournal.java). [Catalog test](../catalog-service/src/test/java/dos/catalogserver/CatalogRecoveryTests.java). [Current verification](../docs/lab2-pre-integration-fixes.md). Explicit replay and lost Catalog responses are checked. Lost volume and version-conflict repair remain operator-managed.

**Owned files:** `catalog-service/src/main/java/`, `catalog-service/src/main/resources/schema.sql`, `docs/lab2-catalog.md`.

**Dependencies:** B06–B08; agree retry and reconciliation semantics.

**Status:** Completed.

## Phase 3 — Catalog Testing

### B10 — Cover Catalog queries and admin updates on disposable databases

**Planned commit message:** `test(catalog): verify search and administrative updates`

**Objective:** Cover Catalog queries and admin updates on disposable databases.

**Tasks:**

- [x] Search tests.
- [x] Book information tests.
- [x] Price update tests.
- [x] Stock update tests.
- [x] Invalid input tests.
- [x] Missing book tests.
- [x] Verify all seven books.
- [x] Check the four original titles and the three exact Lab 2 additions on a fresh database.

**Acceptance criteria:**

- [x] Assert seven titles, search and info payloads, valid updates, invalid inputs and missing IDs.
- [x] Record the test command and observed result for B10; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`70495c8`](https://github.com/maher-ashour55/Bazar.com/commit/70495c8). [Public query and update coverage](../catalog-service/src/main/java/dos/catalogserver/Controller/CatalogController.java). [Catalog test](../catalog-service/src/test/java/dos/catalogserver/CatalogQueryAndPersistenceTests.java). [Current verification](../docs/lab2-pre-integration-fixes.md). Disposable fixtures cover lookup, missing IDs, updates and rollback.

**Owned files:** `catalog-service/src/test/java/`.

**Dependencies:** B01–B04.

**Status:** Completed.

### B11 — Cover cross-replica stock and price consistency

**Planned commit message:** `test(catalog): verify replica synchronization and concurrent purchases`

**Objective:** Cover cross-replica stock and price consistency.

**Tasks:**

- [x] Replica database consistency.
- [x] Replicated price changes.
- [x] Replicated stock changes.
- [x] Concurrent decrements.
- [x] Concurrent requests through different replicas.
- [x] Last-copy purchase protection.
- [x] Overselling prevention.

**Acceptance criteria:**

- [x] Compare both databases after parallel decrements, replicated updates and last-copy contention.
- [x] Record the test command and observed result for B11; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`70495c8`](https://github.com/maher-ashour55/Bazar.com/commit/70495c8). [Replica consistency and last copy](../catalog-service/src/main/java/dos/catalogserver/Repository/CatalogJournal.java). [Catalog test](../catalog-service/src/test/java/dos/catalogserver/CatalogReplicationTests.java). [Current verification](../docs/lab2-pre-integration-fixes.md). The additional hardening suite compares book rows and versions after administrative and purchase contention.

**Owned files:** `catalog-service/src/test/java/`.

**Dependencies:** B05–B09; independent fixtures.

**Status:** Completed.

### B12 — Cover invalidation sequencing and interrupted writes

**Planned commit message:** `test(catalog): verify invalidation ordering and failure scenarios`

**Objective:** Cover invalidation sequencing and interrupted writes.

**Tasks:**

- [x] Verify invalidation occurs before writes.
- [x] Verify completion occurs after synchronization.
- [x] Mock Frontend testing.
- [x] Duplicate replication requests.
- [x] Invalidation failure handling.
- [x] Replica unavailability.
- [x] Interrupted write behavior.

**Acceptance criteria:**

- [x] With mock Frontend and replica, verify pre-write ACK, post-sync completion and behavior for unavailable or interrupted peers.
- [x] Record the test command and observed result for B12; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`70495c8`](https://github.com/maher-ashour55/Bazar.com/commit/70495c8). [In-flight invalidation and recovery](../catalog-service/src/main/java/dos/catalogserver/Service/CatalogWrites.java). [Catalog test](../catalog-service/src/test/java/dos/catalogserver/CatalogCacheTests.java). [Current verification](../docs/lab2-pre-integration-fixes.md). Protocol stubs cover ACK ordering. The five-JVM harness covers a real Frontend restart and the completion window.

**Owned files:** `catalog-service/src/test/java/`.

**Dependencies:** B08–B09; mock Frontend and peer.

**Status:** Completed.

## Phase 4 — Docker and Deployment

### B13 — Describe the five-container network from the agreed configuration contract

**Planned commit message:** `feat(docker): configure five service containers and networking`

**Objective:** Describe the five-container network from the agreed configuration contract.

**Tasks:**

- [x] One Frontend container.
- [x] Two Catalog containers.
- [x] Two Order containers.
- [x] Docker Compose networking.
- [x] Configurable service addresses.
- [x] Replica environment variables.
- [x] Consistent service names and ports.
- [x] Preserve existing public Frontend access.

**Acceptance criteria:**

- [x] Validate Compose syntax and resolved environment mappings with placeholder services or static checks.
- [x] Record the test command and observed result for B13; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`4729f9e`](https://github.com/maher-ashour55/Bazar.com/commit/4729f9e). [Five services and authenticated configuration](../docker-compose.yml). [Current verification](../docs/lab2-pre-integration-fixes.md). Static Compose checks validate the topology and required token. The published application defaults to loopback.

**Owned files:** `docker-compose.yml`.

**Dependencies:** shared configuration contract; Compose preparation independent of Maher’s implementations.

**Status:** Completed.

### B14 — Attach separate persistent volumes and meaningful health checks

**Planned commit message:** `feat(docker): configure persistent volumes and health checks`

**Objective:** Attach separate persistent volumes and meaningful health checks.

**Tasks:**

- [x] Two independent Catalog volumes.
- [x] Two independent Order volumes.
- [x] Database persistence.
- [ ] Service health checks.
- [x] Appropriate startup dependencies.
- [x] Container readiness behavior.

**Acceptance criteria:**

- [ ] Verify four distinct mounts and that readiness distinguishes startup from a usable service.
- [x] Record the test command and observed result for B14; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`4729f9e`](https://github.com/maher-ashour55/Bazar.com/commit/4729f9e). [Four mounts and health probes](../docker-compose.yml). [Current verification](../docs/lab2-pre-integration-fixes.md). Native JVMs check readiness and degraded write availability. The revised container probes have not been relaunched.

**Owned files:** `docker-compose.yml`, `catalog-service/Dockerfile`.

**Dependencies:** B13; agree readiness interfaces with Maher.

**Status:** Partially complete.

### B15 — Verify real deployment and persistence using isolated test volumes

**Planned commit message:** `test(deployment): verify container startup and database persistence`

**Objective:** Verify real deployment and persistence using isolated test volumes.

**Tasks:**

- [x] Validate Docker Compose configuration.
- [ ] Verify container startup.
- [ ] Verify service connectivity.
- [x] Verify independent database volumes.
- [ ] Verify persistence after restart.
- [ ] Verify persistence after container recreation.
- [x] Collect actual deployment evidence.
- [x] Avoid destructive operations on existing Lab 1 data.
- [ ] Use a separate Compose project and dedicated volumes; record the tested revision and commands.

**Acceptance criteria:**

- [ ] Before integration validate config; after integration compare seeded and mutated records across restart and container recreation.
- [x] Record the test command and observed result for B15; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`4729f9e`](https://github.com/maher-ashour55/Bazar.com/commit/4729f9e). [Historical deployment and persistence](../docs/lab2-deployment-results.md). [Current verification](../docs/lab2-pre-integration-fixes.md). The original five-container run is historical evidence. The hardened images were not relaunched during this phase because the daemon was unavailable.

**Owned files:** `tests/lab2-deployment.ps1`, `docs/lab2-deployment-results.md`.

**Dependencies:** static checks after B13–B14; live deployment requires Maher’s completed services and joint integration.

**Status:** Partially complete.

## Phase 5 — Documentation

### B16 — Record Catalog protocol, tradeoffs and actual test evidence

**Planned commit message:** `docs(catalog): document replication protocol and test results`

**Objective:** Record Catalog protocol, tradeoffs and actual test evidence.

**Tasks:**

- [x] Catalog architecture documentation.
- [x] Catalog replication protocol.
- [x] Write coordination.
- [x] Overselling prevention.
- [x] Cache invalidation sender behavior.
- [x] Failure scenarios.
- [x] Recovery limitations.
- [x] Catalog test results.
- [x] Actual Catalog program output.

**Acceptance criteria:**

- [x] Trace a purchase decrement and admin update through invalidate, replication and completion in the documented evidence.
- [x] Record the test command and observed result for B16; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`89a7bbb`](https://github.com/maher-ashour55/Bazar.com/commit/89a7bbb). [Catalog protocol and evidence](../docs/lab2-catalog.md). [Current verification](../docs/lab2-pre-integration-fixes.md). The original output remains intact. The current guide records authentication, bounded recovery and the fail-closed window.

**Owned files:** `docs/lab2-catalog.md`, `docs/lab2-catalog-output.txt`.

**Dependencies:** B10–B12; record actual test evidence.

**Status:** Completed.

### B17 — Write reproducible setup and deployment instructions

**Planned commit message:** `docs(deployment): add README and complete setup instructions`

**Objective:** Write reproducible setup and deployment instructions.

**Tasks:**

- [x] Project prerequisites.
- [x] Docker Compose instructions.
- [x] Environment variables.
- [x] Service names and ports.
- [x] Database volume configuration.
- [x] Startup and shutdown instructions.
- [x] Health verification.
- [x] Deployment troubleshooting.
- [x] Persistence verification.
- [x] Instructions for running the completed system.

**Acceptance criteria:**

- [ ] Check exact commands, prerequisites, environment variables, ports, volumes, health checks and troubleshooting; rerun instructions after integration.
- [x] Record the test command and observed result for B17; verify the change stays within the listed ownership.

**Evidence:** Original delivery [`89a7bbb`](https://github.com/maher-ashour55/Bazar.com/commit/89a7bbb). [Merged setup and troubleshooting](../docs/lab2-setup.md). [Current verification](../docs/lab2-pre-integration-fixes.md). The current guide starts on main. Updated container-start instructions still need a live Docker run.

**Owned files:** `README.md`, `docs/lab2-setup.md`.

**Dependencies:** draft from B13–B14 and shared contract; verify final instructions after B15.

**Status:** Partially complete.

## Definition of Done

The owned changes meet their acceptance criteria, follow the agreed REST and configuration contracts, and include readable inline documentation where behavior needs explanation. Run targeted tests against isolated databases and mock peers during independent work. Report actual outcomes, tested revisions and remaining limitations. Keep each commit focused on its stated behavior.

## Final package delivery checklist

- [ ] Confirm owned Lab 1 corrections and assigned Lab 2 requirements against the PDFs.
- [ ] Provide reproducible test commands and actual evidence from owned work.
- [ ] Verify public compatibility and shared contract with the other owner.
- [ ] Validate all five containers and four independent volumes after integration, deliver the README and Catalog notes, and hand deployment evidence to Maher.
- [ ] Review the diff for exclusive ownership and preserved Lab 1 deliverables.

## Progress tracking

Mahmoud delivered the original implementation in six commits. `2ceb020` covers B01–B04 and initial B10. `9dcdd98` covers B05–B07 and initial B11. `d362386` covers B08–B09 and initial B12. `70495c8` covers B10–B12. `4729f9e` covers B13–B15. `89a7bbb` covers B16–B17 and deployment documentation. Subsequent edits and verification are attributed to the pre-integration hardening phase. The original commit plan is retained below for reference.

| Commit | Planned message | Status |
|---|---|---|
| B01 | `fix(catalog): validate price and stock updates` | Completed |
| B02 | `fix(catalog): improve atomic updates and database queries` | Completed |
| B03 | `feat(catalog): improve error handling and request logging` | Partially complete |
| B04 | `feat(catalog): add three new books` | Completed |
| B05 | `feat(catalog): configure independent catalog replicas` | Completed |
| B06 | `feat(catalog): implement synchronous catalog replication` | Completed |
| B07 | `feat(catalog): coordinate concurrent writes and prevent overselling` | Completed |
| B08 | `feat(catalog): implement server-push cache invalidation` | Completed |
| B09 | `fix(catalog): handle replication failures and duplicate operations` | Completed |
| B10 | `test(catalog): verify search and administrative updates` | Completed |
| B11 | `test(catalog): verify replica synchronization and concurrent purchases` | Completed |
| B12 | `test(catalog): verify invalidation ordering and failure scenarios` | Completed |
| B13 | `feat(docker): configure five service containers and networking` | Completed |
| B14 | `feat(docker): configure persistent volumes and health checks` | Partially complete |
| B15 | `test(deployment): verify container startup and database persistence` | Partially complete |
| B16 | `docs(catalog): document replication protocol and test results` | Completed |
| B17 | `docs(deployment): add README and complete setup instructions` | Partially complete |
