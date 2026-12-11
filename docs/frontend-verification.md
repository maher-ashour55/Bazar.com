# Frontend routing and cache verification

A15 uses MockMvc for the public Frontend API and local HTTP stubs with independent counters for the backend replicas. The Maven package command `mvn -B -ntp -f frontend-service/pom.xml package` passed 117 test cases with zero failures, errors or skips.

| Requirement | Verification |
| --- | --- |
| Configuration and selection | `BackendReplicaConfigurationTests` checks defaults, precedence, malformed and duplicate URLs, and encoded search paths. `RoundRobinSelectorTests` checks wraparound and independent selectors. Its 1,200 concurrent selections yielded 400 per replica. |
| HTTP routing | `FrontendReplicaRoutingTests` checks exact replica sequences, single-replica behavior, and concurrent HTTP requests. The sequential test now sends 200 requests per group and asserts 100 per replica for each group. |
| API and failure behavior | `FrontendControllerTests` checks JSON forwarding, 400, 404, 409, 503, 504 and sanitized error responses. `FrontendReplicaRoutingTests` checks that a timed-out purchase is sent once, a subsequent explicit retry forwards the same key, and omitted keys produce distinct UUIDs. |
| Cache eligibility and resilience | `FrontendCacheHttpTests` checks exact cached payloads, uncached search and purchases, malformed bodies, backend errors, connection failure, timeout and concurrent hits and misses. `BookInfoCacheTests` checks defensive copies, concurrent access and bounded LRU eviction. |

| Scenario | Client requests | Catalog 1 | Catalog 2 | Order 1 | Order 2 | Hits | Misses | Failed | Result |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| Sequential routing | 400 | 100 | 100 | 100 | 100 | — | — | 0 | Pass |
| Concurrent routing | 48 | 12 | 12 | 12 | 12 | — | — | 0 | Pass |
| Repeated info, cache enabled | 100 | 1 | 0 | 0 | 0 | 99 | 1 | 0 | Pass |
| Repeated info, cache disabled | 100 | 50 | 50 | 0 | 0 | 0 | 0 | 0 | Pass |
| Mixed info, search and purchase | 10 | 2 | 2 | 1 | 1 | 4 | 3 | 1 | Pass |

An em dash marks an unmeasured cache counter. The mixed workload includes one expected 404. Its hit ratio was 4/7, with zero capacity evictions. This workload confirms routing and cache behavior with controlled backend responses. The live replicated topology and latency measurements remain integration work.
