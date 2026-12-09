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

- [ ] Reject negative prices.
- [ ] Reject negative stock quantities.
- [ ] Validate administrative update requests.
- [ ] Return appropriate HTTP errors.

**Acceptance criteria:**

- [ ] Verify 400 for negative price, negative quantity and empty update; confirm no database mutation.
- [ ] Record the test command and observed result for B01; verify the change stays within the listed ownership.

**Owned files:** `catalog-service/src/main/java/dos/catalogserver/{Controller,Service,Model,Exception}/`.

**Dependencies:** independent.

**Status:** Not started.

### B02 — Apply combined changes atomically and preserve conditional decrement

**Planned commit message:** `fix(catalog): improve atomic updates and database queries`

**Objective:** Apply combined changes atomically and preserve conditional decrement.

**Tasks:**

- [ ] Make combined price and stock updates atomic.
- [ ] Preserve atomic stock decrement.
- [ ] Prevent negative inventory.
- [ ] Review database query correctness.
- [ ] Preserve existing API compatibility.

**Acceptance criteria:**

- [ ] Test paired field updates, failed updates and competing last-copy decrements.
- [ ] Record the test command and observed result for B02; verify the change stays within the listed ownership.

**Owned files:** `catalog-service/src/main/java/dos/catalogserver/{Repository,Service}/`, `catalog-service/src/main/resources/schema.sql`.

**Dependencies:** B01.

**Status:** Not started.

### B03 — Return consistent Catalog errors and log operation outcomes

**Planned commit message:** `feat(catalog): improve error handling and request logging`

**Objective:** Return consistent Catalog errors and log operation outcomes.

**Tasks:**

- [ ] Consistent Catalog errors.
- [ ] Missing book handling.
- [ ] Invalid update handling.
- [ ] Search request logging.
- [ ] Information request logging.
- [ ] Stock update logging.

**Acceptance criteria:**

- [ ] Test missing book, invalid update and success; verify operation logs carry request context.
- [ ] Record the test command and observed result for B03; verify the change stays within the listed ownership.

**Owned files:** `catalog-service/src/main/java/dos/catalogserver/{Controller,Exception,Service}/`.

**Dependencies:** B01–B02.

**Status:** Not started.

## Phase 2 — Catalog Replication

### B04 — Seed exactly the seven required books on fresh replicas

**Planned commit message:** `feat(catalog): add three new books`

**Objective:** Seed exactly the seven required books on fresh replicas.

**Tasks:**

- [ ] How to finish Project 3 on time
- [ ] Why theory classes are so hard.
- [ ] Spring in the Pioneer Valley
- [ ] Preserve the original four books.
- [ ] Initialize seven books consistently.
- [ ] Define reasonable prices, stock quantities, and topics if unspecified.
- [ ] Document any assumptions.
- [ ] Prevent duplicate initialization.
- [ ] Allocate stable IDs 5–7 in title order, or agree on an equivalent migration that preserves IDs 1–4; record the chosen topics, prices and stock.

**Acceptance criteria:**

- [ ] Initialize twice and compare both catalogs; assert title spelling and stable IDs after restart.
- [ ] Record the test command and observed result for B04; verify the change stays within the listed ownership.

**Owned files:** `catalog-service/src/main/resources/data.sql`, `docs/lab2-catalog.md`.

**Dependencies:** independent; agree stable IDs and document seed defaults.

**Status:** Not started.

### B05 — Configure independent Catalog replicas using identical seeds

**Planned commit message:** `feat(catalog): configure independent catalog replicas`

**Objective:** Configure independent Catalog replicas using identical seeds.

**Tasks:**

- [ ] Configure two Catalog instances.
- [ ] Independent SQLite database paths.
- [ ] Replica identifiers.
- [ ] Peer replica configuration.
- [ ] Identical initial catalog data.
- [ ] Compatible Dockerfile and runtime configuration.

**Acceptance criteria:**

- [ ] Verify separate database files, replica IDs and identical seeded data.
- [ ] Record the test command and observed result for B05; verify the change stays within the listed ownership.

**Owned files:** `catalog-service/src/main/resources/`, `catalog-service/src/main/java/`, `catalog-service/Dockerfile`.

**Dependencies:** B04; shared deployment configuration.

**Status:** Not started.

### B06 — Apply all Catalog writes to both replicas before returning success

**Planned commit message:** `feat(catalog): implement synchronous catalog replication`

**Objective:** Apply all Catalog writes to both replicas before returning success.

**Tasks:**

- [ ] Internal REST replication endpoints.
- [ ] Replicate price updates.
- [ ] Replicate stock updates.
- [ ] Replicate purchase-related stock decrements.
- [ ] Require replica acknowledgement.
- [ ] Prevent replication loops.

**Acceptance criteria:**

- [ ] Test price, quantity and decrement replication with a delayed ACK and assert no replication loops.
- [ ] Record the test command and observed result for B06; verify the change stays within the listed ownership.

**Owned files:** `catalog-service/src/main/java/`, `catalog-service/src/main/resources/schema.sql`.

**Dependencies:** B05; shared replica-write contract.

**Status:** Not started.

### B07 — Order conflicting writes across both Catalog instances

**Planned commit message:** `feat(catalog): coordinate concurrent writes and prevent overselling`

**Objective:** Order conflicting writes across both Catalog instances.

**Tasks:**

- [ ] Coordinate writes across both replicas.
- [ ] Prevent conflicting concurrent updates.
- [ ] Preserve atomic stock decrement.
- [ ] Prevent selling the last available copy twice.
- [ ] Ensure consistent inventory across replicas.

**Acceptance criteria:**

- [ ] Send two last-copy decrements through different replicas; verify one success and equal nonnegative stock.
- [ ] Record the test command and observed result for B07; verify the change stays within the listed ownership.

**Owned files:** `catalog-service/src/main/java/`, `catalog-service/src/main/resources/schema.sql`.

**Dependencies:** B06; agree coordinator and ordering rules.

**Status:** Not started.

### B08 — Fence Frontend lookup data before Catalog writes

**Planned commit message:** `feat(catalog): implement server-push cache invalidation`

**Objective:** Fence Frontend lookup data before Catalog writes.

**Tasks:**

- [ ] Send invalidation requests before database writes.
- [ ] Wait for the required invalidation acknowledgement.
- [ ] Notify the Frontend after successful synchronized writes.
- [ ] Handle operation identifiers.
- [ ] Follow the shared cache consistency contract.
- [ ] Cover both purchases and administrative updates.

**Acceptance criteria:**

- [ ] With a mock Frontend, assert invalidate ACK precedes mutation and completion follows peer synchronization.
- [ ] Record the test command and observed result for B08; verify the change stays within the listed ownership.

**Owned files:** `catalog-service/src/main/java/`, `catalog-service/src/main/resources/application.properties`.

**Dependencies:** B06–B07; shared invalidation contract; mock Frontend.

**Status:** Not started.

### B09 — Make Catalog retries idempotent and define recovery after partial apply

**Planned commit message:** `fix(catalog): handle replication failures and duplicate operations`

**Objective:** Make Catalog retries idempotent and define recovery after partial apply.

**Tasks:**

- [ ] Idempotent replication operations.
- [ ] Duplicate update prevention.
- [ ] Timeout handling.
- [ ] Safe retry behavior.
- [ ] Partial replication failure handling.
- [ ] Document recovery behavior.
- [ ] Avoid reporting successful writes when required synchronization fails.

**Acceptance criteria:**

- [ ] Drop a peer ACK after apply, retry the same ID, and verify identical replicas with no repeated decrement.
- [ ] Record the test command and observed result for B09; verify the change stays within the listed ownership.

**Owned files:** `catalog-service/src/main/java/`, `catalog-service/src/main/resources/schema.sql`, `docs/lab2-catalog.md`.

**Dependencies:** B06–B08; agree retry and reconciliation semantics.

**Status:** Not started.

## Phase 3 — Catalog Testing

### B10 — Cover Catalog queries and admin updates on disposable databases

**Planned commit message:** `test(catalog): verify search and administrative updates`

**Objective:** Cover Catalog queries and admin updates on disposable databases.

**Tasks:**

- [ ] Search tests.
- [ ] Book information tests.
- [ ] Price update tests.
- [ ] Stock update tests.
- [ ] Invalid input tests.
- [ ] Missing book tests.
- [ ] Verify all seven books.
- [ ] Check the four original titles and the three exact Lab 2 additions on a fresh database.

**Acceptance criteria:**

- [ ] Assert seven titles, search and info payloads, valid updates, invalid inputs and missing IDs.
- [ ] Record the test command and observed result for B10; verify the change stays within the listed ownership.

**Owned files:** `catalog-service/src/test/java/`.

**Dependencies:** B01–B04.

**Status:** Not started.

### B11 — Cover cross-replica stock and price consistency

**Planned commit message:** `test(catalog): verify replica synchronization and concurrent purchases`

**Objective:** Cover cross-replica stock and price consistency.

**Tasks:**

- [ ] Replica database consistency.
- [ ] Replicated price changes.
- [ ] Replicated stock changes.
- [ ] Concurrent decrements.
- [ ] Concurrent requests through different replicas.
- [ ] Last-copy purchase protection.
- [ ] Overselling prevention.

**Acceptance criteria:**

- [ ] Compare both databases after parallel decrements, replicated updates and last-copy contention.
- [ ] Record the test command and observed result for B11; verify the change stays within the listed ownership.

**Owned files:** `catalog-service/src/test/java/`.

**Dependencies:** B05–B09; independent fixtures.

**Status:** Not started.

### B12 — Cover invalidation sequencing and interrupted writes

**Planned commit message:** `test(catalog): verify invalidation ordering and failure scenarios`

**Objective:** Cover invalidation sequencing and interrupted writes.

**Tasks:**

- [ ] Verify invalidation occurs before writes.
- [ ] Verify completion occurs after synchronization.
- [ ] Mock Frontend testing.
- [ ] Duplicate replication requests.
- [ ] Invalidation failure handling.
- [ ] Replica unavailability.
- [ ] Interrupted write behavior.

**Acceptance criteria:**

- [ ] With mock Frontend and replica, verify pre-write ACK, post-sync completion and behavior for unavailable or interrupted peers.
- [ ] Record the test command and observed result for B12; verify the change stays within the listed ownership.

**Owned files:** `catalog-service/src/test/java/`.

**Dependencies:** B08–B09; mock Frontend and peer.

**Status:** Not started.

## Phase 4 — Docker and Deployment

### B13 — Describe the five-container network from the agreed configuration contract

**Planned commit message:** `feat(docker): configure five service containers and networking`

**Objective:** Describe the five-container network from the agreed configuration contract.

**Tasks:**

- [ ] One Frontend container.
- [ ] Two Catalog containers.
- [ ] Two Order containers.
- [ ] Docker Compose networking.
- [ ] Configurable service addresses.
- [ ] Replica environment variables.
- [ ] Consistent service names and ports.
- [ ] Preserve existing public Frontend access.

**Acceptance criteria:**

- [ ] Validate Compose syntax and resolved environment mappings with placeholder services or static checks.
- [ ] Record the test command and observed result for B13; verify the change stays within the listed ownership.

**Owned files:** `docker-compose.yml`.

**Dependencies:** shared configuration contract; Compose preparation independent of Maher’s implementations.

**Status:** Not started.

### B14 — Attach separate persistent volumes and meaningful health checks

**Planned commit message:** `feat(docker): configure persistent volumes and health checks`

**Objective:** Attach separate persistent volumes and meaningful health checks.

**Tasks:**

- [ ] Two independent Catalog volumes.
- [ ] Two independent Order volumes.
- [ ] Database persistence.
- [ ] Service health checks.
- [ ] Appropriate startup dependencies.
- [ ] Container readiness behavior.

**Acceptance criteria:**

- [ ] Verify four distinct mounts and that readiness distinguishes startup from a usable service.
- [ ] Record the test command and observed result for B14; verify the change stays within the listed ownership.

**Owned files:** `docker-compose.yml`, `catalog-service/Dockerfile`.

**Dependencies:** B13; agree readiness interfaces with Maher.

**Status:** Not started.

### B15 — Verify real deployment and persistence using isolated test volumes

**Planned commit message:** `test(deployment): verify container startup and database persistence`

**Objective:** Verify real deployment and persistence using isolated test volumes.

**Tasks:**

- [ ] Validate Docker Compose configuration.
- [ ] Verify container startup.
- [ ] Verify service connectivity.
- [ ] Verify independent database volumes.
- [ ] Verify persistence after restart.
- [ ] Verify persistence after container recreation.
- [ ] Collect actual deployment evidence.
- [ ] Avoid destructive operations on existing Lab 1 data.
- [ ] Use a separate Compose project and dedicated volumes; record the tested revision and commands.

**Acceptance criteria:**

- [ ] Before integration validate config; after integration compare seeded and mutated records across restart and container recreation.
- [ ] Record the test command and observed result for B15; verify the change stays within the listed ownership.

**Owned files:** `tests/lab2-deployment.ps1`, `docs/lab2-deployment-results.md`.

**Dependencies:** static checks after B13–B14; live deployment requires Maher’s completed services and joint integration.

**Status:** Not started.

## Phase 5 — Documentation

### B16 — Record Catalog protocol, tradeoffs and actual test evidence

**Planned commit message:** `docs(catalog): document replication protocol and test results`

**Objective:** Record Catalog protocol, tradeoffs and actual test evidence.

**Tasks:**

- [ ] Catalog architecture documentation.
- [ ] Catalog replication protocol.
- [ ] Write coordination.
- [ ] Overselling prevention.
- [ ] Cache invalidation sender behavior.
- [ ] Failure scenarios.
- [ ] Recovery limitations.
- [ ] Catalog test results.
- [ ] Actual Catalog program output.

**Acceptance criteria:**

- [ ] Trace a purchase decrement and admin update through invalidate, replication and completion in the documented evidence.
- [ ] Record the test command and observed result for B16; verify the change stays within the listed ownership.

**Owned files:** `docs/lab2-catalog.md`, `docs/lab2-catalog-output.txt`.

**Dependencies:** B10–B12; record actual test evidence.

**Status:** Not started.

### B17 — Write reproducible setup and deployment instructions

**Planned commit message:** `docs(deployment): add README and complete setup instructions`

**Objective:** Write reproducible setup and deployment instructions.

**Tasks:**

- [ ] Project prerequisites.
- [ ] Docker Compose instructions.
- [ ] Environment variables.
- [ ] Service names and ports.
- [ ] Database volume configuration.
- [ ] Startup and shutdown instructions.
- [ ] Health verification.
- [ ] Deployment troubleshooting.
- [ ] Persistence verification.
- [ ] Instructions for running the completed system.

**Acceptance criteria:**

- [ ] Check exact commands, prerequisites, environment variables, ports, volumes, health checks and troubleshooting; rerun instructions after integration.
- [ ] Record the test command and observed result for B17; verify the change stays within the listed ownership.

**Owned files:** `README.md`, `docs/lab2-setup.md`.

**Dependencies:** draft from B13–B14 and shared contract; verify final instructions after B15.

**Status:** Not started.

## Definition of Done

The owned changes meet their acceptance criteria, follow the agreed REST and configuration contracts, and include readable inline documentation where behavior needs explanation. Run targeted tests against isolated databases and mock peers during independent work. Report actual outcomes, tested revisions and remaining limitations. Keep each commit focused on its stated behavior.

## Final package delivery checklist

- [ ] Confirm owned Lab 1 corrections and assigned Lab 2 requirements against the PDFs.
- [ ] Provide reproducible test commands and actual evidence from owned work.
- [ ] Verify public compatibility and shared contract with the other owner.
- [ ] Validate all five containers and four independent volumes after integration, deliver the README and Catalog notes, and hand deployment evidence to Maher.
- [ ] Review the diff for exclusive ownership and preserved Lab 1 deliverables.

## Progress tracking

| Commit | Planned message | Status |
|---|---|---|
| B01 | `fix(catalog): validate price and stock updates` | Not started |
| B02 | `fix(catalog): improve atomic updates and database queries` | Not started |
| B03 | `feat(catalog): improve error handling and request logging` | Not started |
| B04 | `feat(catalog): add three new books` | Not started |
| B05 | `feat(catalog): configure independent catalog replicas` | Not started |
| B06 | `feat(catalog): implement synchronous catalog replication` | Not started |
| B07 | `feat(catalog): coordinate concurrent writes and prevent overselling` | Not started |
| B08 | `feat(catalog): implement server-push cache invalidation` | Not started |
| B09 | `fix(catalog): handle replication failures and duplicate operations` | Not started |
| B10 | `test(catalog): verify search and administrative updates` | Not started |
| B11 | `test(catalog): verify replica synchronization and concurrent purchases` | Not started |
| B12 | `test(catalog): verify invalidation ordering and failure scenarios` | Not started |
| B13 | `feat(docker): configure five service containers and networking` | Not started |
| B14 | `feat(docker): configure persistent volumes and health checks` | Not started |
| B15 | `test(deployment): verify container startup and database persistence` | Not started |
| B16 | `docs(catalog): document replication protocol and test results` | Not started |
| B17 | `docs(deployment): add README and complete setup instructions` | Not started |
