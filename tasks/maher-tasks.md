# Package A — Maher Ashour

**Branch:** `feature/lab2-frontend-order`  
**Estimated effort:** Approximately 60% of total implementation effort  
**Planned implementation commits:** 22

## Scope and responsibilities

Lab 1 completion covers Frontend HTTP and JSON handling, the specified Order availability check, request logging and regression evidence. Lab 2 ownership covers Frontend routing and caching, invalidation handling, Order replication, cross-service validation, experiments and final delivery. The mandatory deliverables include actual source with inline documentation, program output, design report and performance evidence in `docs/`. Coordinate GitHub delivery after validation.

## Exclusive ownership

- `frontend-service/**` and `order-service/**`, including their Dockerfiles and service tests.
- New cross-service test assets `tests/lab1-regression.ps1`, `tests/lab2-integration.ps1` and `tests/lab2-performance/**`.
- New artifacts `docs/lab1-regression-results.md`, `docs/order-recovery.md`, `docs/lab2-integration-results.md`, `docs/lab2-performance/**`, `docs/lab2-design-report.pdf` and `docs/lab2-program-output.txt`.

**Out of scope:** Catalog code, Catalog tests, Catalog evidence, root Compose configuration, deployment tests and root README belong to Mahmoud. Preserve the existing Lab 1 PDF, program output, setup notes and test script as historical artifacts. Store new evidence in the paths above.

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

### A01 — Correct error translation at the HTTP boundary

**Planned commit message:** `fix(frontend): improve HTTP error handling and JSON responses`

**Objective:** Correct error translation at the HTTP boundary.

**Tasks:**

- [x] Correct search and information request error handling.
- [x] Preserve backend HTTP status codes.
- [x] Preserve JSON response content types.
- [x] Handle unavailable backend services appropriately.
- [x] Prevent unexpected HTTP 500 responses for known client errors.

**Acceptance criteria:**

- [x] Stub 404, 409 and unavailable peers; verify status and JSON media type.
- [x] Record the test command and observed result for A01; verify the change stays within the listed ownership.

**Evidence:** `mvn -B -ntp -f frontend-service/pom.xml test` passed all 12 tests, including 11 MVC and backend-stub tests.

**Owned files:** `frontend-service/src/main/java/org/example/frontendservice/{Controller,Service,config}/`.

**Dependencies:** independent.

**Status:** Completed.

### A02 — Follow the Lab 1 availability-query sequence while keeping decrement authoritative

**Planned commit message:** `fix(order): improve purchase workflow and stock verification`

**Objective:** Follow the Lab 1 availability-query sequence while keeping decrement authoritative.

**Tasks:**

- [x] Review the purchase workflow against the Lab 1 specification.
- [x] Verify book availability before purchasing.
- [x] Preserve the Catalog atomic decrement operation as the authoritative stock check.
- [x] Handle missing books and insufficient stock.
- [x] Improve purchase failure handling.
- [x] Document existing distributed failure limitations.
- [x] Treat GET as a precheck only; let the conditional decrement settle races.

**Acceptance criteria:**

- [x] Test call order, a missing item, and a race where the final copy disappears after lookup.
- [x] Record the test command and observed result for A02; verify the change stays within the listed ownership.

**Evidence:** `mvn -B -ntp -f order-service/pom.xml test` passed all 11 tests with a temporary SQLite datasource. The loopback Catalog tests cover request order, a last-copy rejection, ambiguous timeout, and persistence failure. See [purchase failure window](../docs/order-lab1-failure-window.md).

**Owned files:** `order-service/src/main/java/dos/project/{Client,Service}/`.

**Dependencies:** A01 error contract; Catalog mock.

**Status:** Completed.

### A03 — Make requests traceable across both services

**Planned commit message:** `feat(logging): add frontend and order request logging`

**Objective:** Make requests traceable across both services.

**Tasks:**

- [x] Frontend request and response logging.
- [x] Order request logging.
- [x] Successful purchase logging.
- [x] Failed purchase logging.
- [x] Meaningful service identifiers.
- [x] Avoid logging sensitive information.

**Acceptance criteria:**

- [x] Capture success and failure logs; verify service identity and absence of sensitive data.
- [x] Record the test command and observed result for A03; verify the change stays within the listed ownership.

**Evidence:** `mvn -B -ntp -f frontend-service/pom.xml package` passed 12 tests; the same command with `order-service/pom.xml` and a temporary datasource passed 11. Captured logs verified Frontend success, connection failure and timeout, and Order persistence, stock rejection and persistence failure.

**Owned files:** `frontend-service/src/main/java/`, `order-service/src/main/java/`.

**Dependencies:** independent.

**Status:** Completed.

### A04 — Capture Lab 1 regression evidence in new artifacts

**Planned commit message:** `test(lab1): extend regression tests and document results`

**Objective:** Capture Lab 1 regression evidence in new artifacts.

**Tasks:**

- [x] Existing search functionality.
- [x] Existing book information functionality.
- [x] Successful purchases.
- [x] Missing book errors.
- [x] Out-of-stock errors.
- [x] Concurrent purchases.
- [x] Backend unavailability.
- [x] Preserve the original Lab 1 submission artifacts.

**Acceptance criteria:**

- [x] Run the cases against disposable data and verify that the original submission files are unchanged.
- [x] Record the test command and observed result for A04; verify the change stays within the listed ownership.

**Evidence:** `tests/lab1-regression.ps1` passed 10 assertions against three real services with temporary SQLite files, including the original five checks. See the [commands, output and limitations](../docs/lab1-regression-results.md).

**Owned files:** `tests/lab1-regression.ps1`, `docs/lab1-regression-results.md`.

**Dependencies:** A01–A03; use isolated fixtures.

**Status:** Completed.

## Phase 2 — Frontend Replication and Load Balancing

### A05 — Make replica address lists configurable

**Planned commit message:** `feat(frontend): support multiple backend replicas`

**Objective:** Make replica address lists configurable.

**Tasks:**

- [x] Configurable Catalog replica addresses.
- [x] Configurable Order replica addresses.
- [x] Independent backend client configuration.
- [x] Compatibility with existing public endpoints.

**Acceptance criteria:**

- [x] Test replica list parsing and compatibility with a single backend address.
- [x] Record the test command and observed result for A05; verify the change stays within the listed ownership.

**Evidence:** `mvn -B -ntp -f frontend-service/pom.xml package` passed 31 tests. Startup tests cover the documented replica environment lists, legacy properties, validation and endpoint paths. A05 uses the first configured address pending A06.

**Owned files:** `frontend-service/src/main/resources/application.properties`, `frontend-service/src/main/java/`.

**Dependencies:** shared configuration contract.

**Status:** Completed.

### A06 — Distribute requests across healthy configured targets using round-robin selection

**Planned commit message:** `feat(frontend): implement round-robin load balancing`

**Objective:** Distribute requests across healthy configured targets using round-robin selection.

**Tasks:**

- [x] Catalog round-robin distribution.
- [x] Order round-robin distribution.
- [x] Thread-safe replica selection.
- [x] Replica selection logging.
- [x] Predictable behavior under concurrent requests.

**Acceptance criteria:**

- [x] Use two stubs per service; verify alternating selection and valid selection under parallel calls.
- [x] Record the test command and observed result for A06; verify the change stays within the listed ownership.

**Evidence:** `mvn -B -ntp -f frontend-service/pom.xml package` passed 44 tests. The real HTTP stubs received 50/50 sequential and 12/12 concurrent calls per group. The selector returned 400 selections per replica across three replicas, and the isolated Lab 1 regression passed all 10 checks. See [routing evidence](../docs/frontend-load-balancing.md).

**Owned files:** `frontend-service/src/main/java/`.

**Dependencies:** A05.

**Status:** Completed.

## Phase 3 — Caching and Cache Consistency

### A07 — Serve recent book lookups from an ID-keyed cache

**Planned commit message:** `feat(cache): implement thread-safe in-memory cache`

**Objective:** Serve recent book lookups from an ID-keyed cache.

**Tasks:**

- [x] In-memory book information cache.
- [x] Cache keys based on book identifiers.
- [x] Cache hit handling.
- [x] Cache miss handling.
- [x] Thread-safe cache access.
- [x] Read-only caching.
- [x] No caching of purchase or update operations.

**Acceptance criteria:**

- [x] Count backend calls for repeated lookup and demonstrate that each purchase still reaches Order.
- [x] Record the test command and observed result for A07; verify the change stays within the listed ownership.

**Evidence:** `BookInfoCache.java`, the Frontend wiring and tests passed `mvn -B -ntp -f frontend-service/pom.xml package` with 90 tests. Isolated HTTP stubs received 1 Catalog call for 100 lookups with caching enabled and 100 with caching disabled. Purchases remained uncached. The real Lab 1 regression passed 10 checks with caching disabled. See [commands, results and consistency limits](../docs/frontend-cache.md).

**Owned files:** `frontend-service/src/main/java/`.

**Dependencies:** A05; mock Catalog.

**Status:** Completed.

### A08 — Accept Catalog invalidation and completion requests

**Planned commit message:** `feat(cache): implement server-push invalidation endpoints`

**Objective:** Accept Catalog invalidation and completion requests.

**Tasks:**

- [x] Internal invalidation endpoint.
- [x] Internal completion endpoint.
- [x] Operation identifiers.
- [x] Invalidation acknowledgements.
- [x] Removal of outdated entries.
- [x] Compatibility with the agreed Catalog protocol.

**Acceptance criteria:**

- [x] Assert ACK schemas and entry removal with a mock Catalog sender.
- [x] Record the test command and observed result for A08; verify the change stays within the listed ownership.

**Evidence:** `mvn -B -ntp -f frontend-service/pom.xml package` passed 98 tests including eight receiver cases. Mock notifications verified the proposed JSON ACKs, eviction, idempotency and validation. Coordinated reads remain closed until A09.

**Owned files:** `frontend-service/src/main/java/`.

**Dependencies:** A07; shared invalidation contract; mock sender.

**Status:** Completed.

### A09 — Fence cache reads and fills while writes are unresolved

**Planned commit message:** `feat(cache): prevent stale reads during concurrent writes`

**Objective:** Fence cache reads and fills while writes are unresolved.

**Tasks:**

- [x] Coordinate reads and invalidations.
- [x] Prevent stale in-flight responses from repopulating the cache.
- [x] Handle concurrent updates to the same book.
- [x] Handle duplicate invalidation requests.
- [x] Handle failed or interrupted writes.
- [x] Prevent premature cache reactivation.

**Acceptance criteria:**

- [x] Pause an old lookup across invalidation; verify that it cannot publish stale data or clear a newer fence.
- [x] Record the test command and observed result for A09; verify the change stays within the listed ownership.

**Evidence:** `mvn -B -ntp -f frontend-service/pom.xml package` passed 106 tests. Eight deterministic coordination cases exercised stale-response fencing and recovery with Catalog stubs, including 12 forced in-flight invalidation rounds. See [Frontend consistency](../docs/frontend-cache-consistency.md).

**Owned files:** `frontend-service/src/main/java/`.

**Dependencies:** A07–A08; shared fencing and recovery agreement.

**Status:** Completed.

### A10 — Expose a reproducible cache toggle and useful metrics

**Planned commit message:** `feat(cache): add cache configuration and metrics`

**Objective:** Expose a reproducible cache toggle and useful metrics.

**Tasks:**

- [x] Enable or disable caching through configuration.
- [x] Cache hit counters.
- [x] Cache miss counters.
- [x] Invalidation counters.
- [x] Cache-related timing measurements.
- [x] Meaningful cache logs.

**Acceptance criteria:**

- [x] Check hit, miss and invalidation counter deltas with cache enabled and disabled.
- [x] Record the test command and observed result for A10; verify the change stays within the listed ownership.

**Evidence:** `mvn -B -ntp -f frontend-service/pom.xml package` passed 116 tests. Three focused runs each passed 38 tests. Enabled stub metrics were 99 hits / 1 miss at 100 requests and 100 hits / 2 misses after invalidation at 102 requests. The real Lab 1 regression passed 10 checks with coordination and storage off. See [cache metrics](../docs/frontend-cache-metrics.md).

**Owned files:** `frontend-service/src/main/java/`, `frontend-service/src/main/resources/application.properties`.

**Dependencies:** A07–A09.

**Status:** Completed.

## Phase 4 — Order Replication

### A11 — Run Order instances with independently configured SQLite files

**Planned commit message:** `feat(order): configure independent order replicas`

**Objective:** Run Order instances with independently configured SQLite files.

**Tasks:**

- [x] Configure two Order instances.
- [x] Independent SQLite database paths.
- [x] Replica identifiers.
- [x] Peer replica configuration.
- [x] Compatible Dockerfile and runtime configuration.

**Acceptance criteria:**

- [x] Start isolated instances in future implementation tests and verify different IDs, files and peer URLs.
- [x] Record the test command and observed result for A11; verify the change stays within the listed ownership.

**Evidence:** `mvn -B -ntp -f order-service/pom.xml package` passed all 14 tests with disposable SQLite data, including default and fixed roles, invalid configuration and independent initialization with a preserved legacy row.

**Owned files:** `order-service/src/main/resources/`, `order-service/src/main/java/`, `order-service/Dockerfile`.

**Dependencies:** shared replica configuration; independent of Catalog implementation.

**Status:** Completed.

### A12 — Replicate saved order records and gate success on acknowledgement

**Planned commit message:** `feat(order): implement synchronous order replication`

**Objective:** Replicate saved order records and gate success on acknowledgement.

**Tasks:**

- [x] Internal REST replication endpoint.
- [x] Replicate successful order records.
- [x] Preserve consistent order identifiers.
- [x] Prevent replication loops.
- [x] Require replication acknowledgement before successful completion.

**Acceptance criteria:**

- [x] Mock the peer ACK; assert identical records and no success before ACK or on timeout.
- [x] Record the test command and observed result for A12; verify the change stays within the listed ownership.

**Evidence:** Order packaged with 16 passing tests. Two actual Spring Order instances with independent SQLite databases and a Catalog stub verified direct and forwarded purchases, the same key, matching records, durability before ACK and withheld success. Frontend packaged with 117 tests, including pending-key forwarding.

**Owned files:** `order-service/src/main/java/`, `order-service/src/main/resources/schema.sql`.

**Dependencies:** A11; shared replication contract; mock peer.

**Status:** Completed.

### A13 — Sequence concurrent purchases and assign stable operation IDs

**Planned commit message:** `feat(order): coordinate concurrent order writes`

**Objective:** Sequence concurrent purchases and assign stable operation IDs.

**Tasks:**

- [x] Coordinate concurrent order creation.
- [x] Generate unique operation identifiers.
- [x] Preserve order record consistency.
- [x] Support concurrent requests through both Order replicas.
- [x] Coordinate safely with Catalog stock operations.

**Acceptance criteria:**

- [x] Send simultaneous purchases to both instances; verify distinct order IDs and single stock mutation per operation.
- [x] Record the test command and observed result for A13; verify the change stays within the listed ownership.

**Evidence:** The full Order package passed 19 tests. Deterministic latch tests verified one winner in the last-copy race and one decrement per admitted key. The 24-request concurrent run through both ingress services produced matching logical records with zero duplicates.

**Owned files:** `order-service/src/main/java/`, `order-service/src/main/resources/schema.sql`.

**Dependencies:** A12; agree Catalog operation-ID propagation; mock Catalog.

**Status:** Completed.

### A14 — Recover or surface ambiguous Order writes without duplicating sales

**Planned commit message:** `fix(order): handle replication failures and duplicate operations`

**Objective:** Recover or surface ambiguous Order writes without duplicating sales.

**Tasks:**

- [x] Idempotent replication requests.
- [x] Duplicate order prevention.
- [x] Timeout handling.
- [x] Partial failure handling.
- [x] Safe retry behavior.
- [x] Document cross-service consistency limitations and recovery behavior.

**Acceptance criteria:**

- [x] Drop an ACK after apply and replay the same ID; verify one order and one Catalog decrement.
- [x] Record the test command and observed result for A14; verify the change stays within the listed ownership.

**Evidence:** The final Order package passed 26 tests, and three focused repeats passed 10 each. Two packaged JVMs verified 17 requests, 12 matching distinct orders, and safe same-key recovery after peer restart. Frontend passed 117 tests and real Lab 1 regression passed 10 checks. Uncertain Catalog decrements remain pending by default. See [recovery and limits](../docs/order-replication-recovery.md).

**Owned files:** `order-service/src/main/java/`, `order-service/src/main/resources/schema.sql`, `docs/order-recovery.md`.

**Dependencies:** A12–A13; shared failure contract.

**Status:** Completed.

## Phase 5 — Testing

### A15 — Cover frontend routing, caching and errors with isolated tests

**Planned commit message:** `test(frontend): verify caching and load balancing`

**Objective:** Cover frontend routing, caching and errors with isolated tests.

**Tasks:**

- [x] Cache hit tests.
- [x] Cache miss tests.
- [x] Cache disabled tests.
- [x] Catalog load balancing tests.
- [x] Order load balancing tests.
- [x] Backend error forwarding tests.
- [x] Mock Catalog testing.

**Acceptance criteria:**

- [x] Assert cache counters, replica routes and backend call counts using mock peers.
- [x] Record the test command and observed result for A15; verify the change stays within the listed ownership.

**Evidence:** [Frontend routing and cache verification](../docs/frontend-verification.md). Full Frontend package passed 117 test cases. Both replica groups split 200 sequential requests 100/100.

**Owned files:** `frontend-service/src/test/java/`.

**Dependencies:** A05–A10; mock peers.

**Status:** Completed.

### A16 — Exercise cache fencing under concurrent and interrupted writes

**Planned commit message:** `test(cache): verify consistency under concurrent requests`

**Objective:** Exercise cache fencing under concurrent and interrupted writes.

**Tasks:**

- [x] Cache invalidation tests.
- [x] Concurrent read/write tests.
- [x] Stale response prevention.
- [x] Duplicate invalidation tests.
- [x] Interrupted update tests.
- [x] Post-invalidation cache miss tests.

**Acceptance criteria:**

- [x] Use deterministic barriers to test delayed responses, duplicate messages and fence recovery.
- [x] Record the test command and observed result for A16; verify the change stays within the listed ownership.

**Evidence:** [Cache consistency verification](../docs/cache-consistency-verification.md). Full Frontend package passed 120 test cases. Five focused repetitions passed all 49 cases per run.

**Owned files:** `frontend-service/src/test/java/`.

**Dependencies:** A08–A10; mock sender.

**Status:** Completed.

### A17 — Exercise Order replication, retries and persistence independently

**Planned commit message:** `test(order): verify replication and concurrent purchases`

**Objective:** Exercise Order replication, retries and persistence independently.

**Tasks:**

- [x] Order replica synchronization.
- [x] Concurrent purchase requests.
- [x] Duplicate operation handling.
- [x] Replication failure handling.
- [x] Order persistence.
- [x] Mock Catalog integration.

**Acceptance criteria:**

- [x] Use two disposable SQLite files and mock Catalog; compare stored records after reopen and replay.
- [x] Record the test command and observed result for A17; verify the change stays within the listed ownership.

**Evidence:** [Order replication verification](../docs/order-replication-verification.md) and [independent quality gate](../docs/lab2-independent-verification.md). Order package passed 28 cases, five focused rounds passed 14 cases each, both SQLite databases matched in three real two-JVM runs, and the real Lab 1 regression passed 10 assertions.

**Owned files:** `order-service/src/test/java/`.

**Dependencies:** A11–A14; mock Catalog.

**Status:** Completed.

### A18 — Validate the integrated system against the mandatory functional requirements

**Planned commit message:** `test(integration): verify end-to-end system consistency`

**Objective:** Validate the integrated system against the mandatory functional requirements.

**Tasks:**

- [x] Run the complete five-service system after integration.
- [x] Verify all seven books.
- [x] Verify both Catalog replicas.
- [x] Verify both Order replicas.
- [x] Verify cache consistency.
- [x] Verify purchases and administrative updates.
- [x] Verify concurrent purchases without overselling.
- [x] Verify existing Lab 1 functionality.
- [x] Verify documented failure behavior.
- [x] Compare book IDs, prices, quantities and order records across peers; exercise cache consistency with price updates, stock updates and purchases.

**Acceptance criteria:**

- [x] Exercise all seven books, both replica pairs, purchases and admin updates; compare final quantities and order rows after last-copy contention.
- [x] Record the test command and observed result for A18; verify the change stays within the listed ownership.

**Evidence:** [Full integration results](../docs/lab2-integration-results.md), [actual Docker evidence](../docs/integration/docker-evidence.json), [deployment harness](../tests/lab2-deployment.ps1), and [deterministic JVM recovery](../tests/lab2-recovery-check.py). Both live Docker cache modes passed 69 checks and matched all four SQLite databases. All Maven suites and the original Lab 1 regression passed.

**Owned files:** `tests/lab2-integration.ps1`, `docs/lab2-integration-results.md`.

**Dependencies:** final integration only, after A15–A17 and Mahmoud’s package is completed and integrated.

**Status:** Completed.

## Phase 6 — Performance Evaluation

### A19 — Build reproducible paired query and purchase latency workloads

**Planned commit message:** `test(performance): implement response time measurement scripts`

**Objective:** Build reproducible paired query and purchase latency workloads.

**Tasks:**

- [x] Average query response time with caching disabled.
- [x] Average query response time with caching enabled.
- [x] Average purchase response time with caching disabled.
- [x] Average purchase response time with caching enabled.
- [x] Reproducible workloads.
- [x] Consistent test conditions.
- [x] Safe database initialization for experiments.
- [x] Control warm-up, request mix and stock; use temporary databases or a dedicated Compose project.

**Acceptance criteria:**

- [x] Run a small fixture and verify the same workload, warmup policy, sample counts and initial stock in both cache modes.
- [x] Record the test command and observed result for A19; verify the change stays within the listed ownership.

**Evidence:** [Runner and instructions](../tests/lab2-performance/README.md), [raw paired runs](../docs/performance/raw/runs.json), and [results](../docs/lab2-performance-results.md). Used the actual Docker images for A18 commit `f4039d9` in three paired repetitions with isolated data, fixed workload seeds, complete warm-up/measurement counts and consistency enabled in both cache modes.

**Owned files:** `tests/lab2-performance/`.

**Dependencies:** script development independent; real measurement requires A18.

**Status:** Completed.

### A20 — Measure invalidation cost and latency of the first subsequent miss

**Planned commit message:** `test(performance): measure cache invalidation overhead`

**Objective:** Measure invalidation cost and latency of the first subsequent miss.

**Tasks:**

- [x] Measure cache invalidation overhead.
- [x] Measure subsequent cache miss latency.
- [x] Verify cache consistency after purchases.
- [x] Verify cache consistency after stock updates.
- [x] Record raw experimental data.
- [x] Document measurement methodology.
- [x] Separate invalidation ACK overhead from synchronized-write latency; record sample counts and the latency of the first uncached read.

**Acceptance criteria:**

- [x] Record ACK timing, first post-write lookup timing and fresh returned values for purchase and admin update cases.
- [x] Record the test command and observed result for A20; verify the change stays within the listed ownership.

**Evidence:** [Callback and post-invalidation tables](../docs/performance/tables.md#5-consistency-overhead), [raw timings and final databases](../docs/performance/raw/runs.json), and [protocol analysis](../docs/lab2-performance-results.md). Recorded 90 measured purchase cycles and 90 admin cycles per cache mode with separate Catalog ACK timings.

**Owned files:** `tests/lab2-performance/`, `docs/lab2-performance/`.

**Dependencies:** instrumentation independent; actual runs require A18–A19.

**Status:** Completed.

### A21 — Report actual experimental measurements with tables and plots

**Planned commit message:** `docs(performance): add experimental results and graphs`

**Objective:** Report actual experimental measurements with tables and plots.

**Tasks:**

- [x] Execute performance experiments against the integrated system.
- [x] Produce actual results tables.
- [x] Produce performance graphs.
- [x] Calculate caching improvement.
- [x] Explain experimental conditions.
- [x] Explain limitations.
- [x] Store results in the `docs` directory.
- [x] Never fabricate measurements.

**Acceptance criteria:**

- [x] Recompute means and improvement from raw samples; verify labels, units and workload conditions.
- [x] Record the test command and observed result for A21; verify the change stays within the listed ownership.

**Evidence:** [Experimental report](../docs/lab2-performance-results.md), [statistics](../docs/performance/summary.csv), and [seven plots](../docs/performance/graphs/). Recomputed all outputs from saved raw data and verified matching hashes without rerunning the workloads.

**Owned files:** `docs/lab2-performance/`.

**Dependencies:** final experiments require A18–A20 on the integrated system.

**Status:** Completed.

## Phase 7 — Final Delivery

### A22 — Assemble Lab 2 source, report, logs and evidence for delivery

**Planned commit message:** `docs(delivery): finalize design report and program output`

**Objective:** Assemble Lab 2 source, report, logs and evidence for delivery.

**Tasks:**

- [ ] Prepare the approximately two-to-three-page Lab 2 design report.
- [ ] Describe the complete system architecture.
- [ ] Describe how the system works.
- [ ] Describe design tradeoffs.
- [ ] Explain caching and load balancing.
- [ ] Explain Catalog and Order replication.
- [ ] Explain consistency mechanisms.
- [ ] Describe known failure scenarios.
- [ ] Describe possible future improvements.
- [ ] Include clear execution instructions.
- [ ] Collect actual program output.
- [ ] Collect relevant service logs.
- [ ] Include experimental evidence.
- [ ] Review all mandatory Lab 2 requirements.
- [ ] Verify the optional Dockerization part.
- [ ] Verify the final repository structure.
- [ ] Coordinate final integration and submission.
- [ ] Record the tested revision and check submission artifacts against Lab 2 pp. 3–4; link Mahmoud’s setup instructions.

**Acceptance criteria:**

- [ ] Review the two-to-three-page report, follow setup from a clean checkout, and check that output covers mandatory work and optional Dockerization.
- [ ] Record the test command and observed result for A22; verify the change stays within the listed ownership.

**Owned files:** `docs/lab2-design-report.pdf`, `docs/lab2-program-output.txt`.

**Dependencies:** final integration and delivery after A18–A21 and B15–B17.

**Status:** Not started.

## Definition of Done

The owned changes meet their acceptance criteria, follow the agreed REST and configuration contracts, and include readable inline documentation where behavior needs explanation. Run targeted tests against isolated databases and mock peers during independent work. Report actual outcomes, tested revisions and remaining limitations. Keep each commit focused on its stated behavior.

## Final package delivery checklist

- [ ] Confirm owned Lab 1 corrections and assigned Lab 2 requirements against the PDFs.
- [ ] Provide reproducible test commands and actual evidence from owned work.
- [ ] Verify public compatibility and shared contract with the other owner.
- [ ] Run the integrated tests and experiments, produce the final report and output in docs, and coordinate GitHub submission.
- [ ] Review the diff for exclusive ownership and preserved Lab 1 deliverables.

## Progress tracking

| Commit | Planned message | Status |
|---|---|---|
| A01 | `fix(frontend): improve HTTP error handling and JSON responses` | Completed |
| A02 | `fix(order): improve purchase workflow and stock verification` | Completed |
| A03 | `feat(logging): add frontend and order request logging` | Completed |
| A04 | `test(lab1): extend regression tests and document results` | Completed |
| A05 | `feat(frontend): support multiple backend replicas` | Completed |
| A06 | `feat(frontend): implement round-robin load balancing` | Completed |
| A07 | `feat(cache): implement thread-safe in-memory cache` | Completed |
| A08 | `feat(cache): implement server-push invalidation endpoints` | Completed |
| A09 | `feat(cache): prevent stale reads during concurrent writes` | Completed |
| A10 | `feat(cache): add cache configuration and metrics` | Completed |
| A11 | `feat(order): configure independent order replicas` | Completed |
| A12 | `feat(order): implement synchronous order replication` | Completed |
| A13 | `feat(order): coordinate concurrent order writes` | Completed |
| A14 | `fix(order): handle replication failures and duplicate operations` | Completed |
| A15 | `test(frontend): verify caching and load balancing` | Completed |
| A16 | `test(cache): verify consistency under concurrent requests` | Completed |
| A17 | `test(order): verify replication and concurrent purchases` | Completed |
| A18 | `test(integration): verify end-to-end system consistency` | Completed |
| A19 | `test(performance): implement response time measurement scripts` | Completed |
| A20 | `test(performance): measure cache invalidation overhead` | Completed |
| A21 | `docs(performance): add experimental results and graphs` | Completed |
| A22 | `docs(delivery): finalize design report and program output` | Not started |
