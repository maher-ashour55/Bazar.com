# Bazar.com Lab 2 architecture

**Status** — Proposed for joint review by Maher Ashour and Mahmoud Toma. Baseline `84c59b7ee440cdca21611efab44dadba376f1f22`. No implementation or runtime validation is represented here.

## Current system

The root `docker-compose.yml` runs one instance each of Frontend (8083), Catalog (8081) and Order (8082). Frontend sends search and info to Catalog and purchase to Order. Order calls Catalog's atomic decrement and writes the purchase to its own SQLite file. The backends each mount a volume at `/app/data`; there is no application cache or peer replication. All three Dockerfiles build with Maven on Temurin 21 and run the jar on a Temurin 21 JRE. The Maven projects target Java 17 and use Spring Boot 4.0.6. The two backends use Spring JDBC and SQLite JDBC.

```mermaid
flowchart LR
    Client --> F["Frontend :8083"]
    F --> C["Catalog :8081"]
    F --> O["Order :8082"]
    O --> C
    C --> CD[("catalog.db")]
    O --> OD[("orders.db")]
```

## Proposed system

```mermaid
flowchart LR
    Client --> F["Frontend :8083 / in-memory lookup cache"]
    F --> C1["Catalog 1 / write coordinator"]
    F --> C2["Catalog 2 / read replica"]
    F --> O1["Order 1 / write coordinator"]
    F --> O2["Order 2 / request ingress"]
    O2 -->|forward purchase| O1
    O1 -->|apply order| O2
    O1 -->|precheck and decrement| C1
    C2 -->|forward writes and validate lookup version| C1
    C1 -->|apply book snapshot| C2
    C1 -->|fence and complete| F
    C1 --> CD1[("catalog-1-data")]
    C2 --> CD2[("catalog-2-data")]
    O1 --> OD1[("order-1-data")]
    O2 --> OD2[("order-2-data")]
```

Frontend owns request routing, independent atomic round-robin counters, lookup cache, fences and timing metrics. On a cache miss it reads one Catalog replica. Searches are passed through and only expose immutable identity/title data under the current API. On a purchase it selects one Order ingress and carries the same operation ID through all downstream steps. Catalog owns item inventory and write ordering. Order owns the purchase workflow and durable order records. Secondaries accept normal ingress requests, forward mutations to their fixed coordinator, and apply only explicitly replicated records. A coordinator never forwards its own write to a secondary's public endpoint.

### Deployment configuration

| Compose service / DNS | Port | Host port | Role | SQLite path | Named volume |
|---|---:|---:|---|---|---|
| `frontend-service` | 8083 | 8083 | Frontend and cache | None | None |
| `catalog-1` | 8081 | — | Catalog coordinator | `/app/data/catalog.db` | `catalog-1-data` |
| `catalog-2` | 8081 | — | Catalog secondary | `/app/data/catalog.db` | `catalog-2-data` |
| `order-1` | 8082 | — | Order coordinator | `/app/data/orders.db` | `order-1-data` |
| `order-2` | 8082 | — | Order secondary | `/app/data/orders.db` | `order-2-data` |

Compose DNS names double as replica IDs. Use generated container names and one Compose network. Use a container-side client for direct backend API tests. Frontend publishes on loopback by default. The bearer token `X-Internal-Service-Token` authenticates protocol requests and forwarding markers. It establishes group membership, and holders can act as any participating service. Plain HTTP provides neither transport confidentiality nor individual service identity. Keep the network trusted and avoid routing internal paths in an external deployment. The [API contract](lab2-api-contract.md) specifies environments, readiness and timeouts.

### Requirements and design choices

| Source | Requirement | Design and evidence owner |
|---|---|---|
| Lab 1 pp. 1–2, 6 | Four original titles in two topics, search/info/purchase, Catalog query/update, Order availability query followed by decrement | Maher Frontend/Order, Mahmoud Catalog; preserve schemas and original titles |
| Lab 1 pp. 2–5 | Web framework, REST and JSON, concurrent requests, persistence, separately deployable services, three Linux Compose containers for Lab 1, host demo/logs and GitHub | Existing three-service baseline; targeted corrections and isolated regressions in both packages |
| Lab 1 p. 5 | Commented source, readable query output, purchase message, design and run instructions, output and report in `docs/` | Preserve submitted files; record new regression evidence separately |
| Lab 2 pp. 1–2 | Three additional titles, a single Frontend, two replicas of each backend and their data, load balancing, in-memory lookup cache, pre-write push invalidation, replica synchronization and REST | Per-instance SQLite and synchronized writes; detailed test ownership in the development plan |
| Lab 2 p. 3 | Optional packaging of components in Docker | In scope by team agreement; five Linux containers, four isolated volumes. The cache runs inside Frontend |
| Lab 2 pp. 3–4 | Compare mean query and buy latency with and without caching; measure invalidation overhead and first subsequent miss; document results in tables and plots | Maher runs and reports matched experiments |
| Lab 2 pp. 3–4 | Submit inline-documented source on GitHub, output covering each part, approximately two-to-three-page design with tradeoffs, improvements and execution instructions, and performance results in `docs/` | Maher delivers with Mahmoud's setup and deployment evidence |

Lab 1 recommends a lightweight framework and simple storage, allows a command-line client, and asks teams to discuss a different language/framework beforehand. Existing local evidence cannot establish whether Spring Boot was discussed in advance. Lab 2 allows cache replacement features such as LRU as optional enhancements. The project selects integrated caching, round-robin, fixed primaries, synchronous acknowledgements, and health endpoints. These are design decisions in service of the requirements.

Fixed coordination simplifies serialization and recovery at the cost of throughput and write availability. Reads can be rejected during partial writes. Each backend database owns its own transactions and operation journal; a purchase spans both services. There is no automatic primary promotion, consensus, distributed transaction, or automatic compensation. Loss of a database volume requires operator-assisted reconciliation before rejoining. This design assumes a trusted private network, stable replica identities and compatible code/schema versions. See the [consistency protocol](lab2-consistency-protocol.md).
