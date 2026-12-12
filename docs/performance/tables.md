# Lab 2 measured results

## 1. Environment

| Factor | Observed setting |
| --- | --- |
| cacheConsistency | True |
| compose | Docker Compose version v5.6.1 |
| docker | 29.9.2 16 8174563328 |
| images | bazar-lab2-check-2c950c8dd006 |
| java | java 21.0.2 2024-01-16 LTS |
| maven | Apache Maven 3.9.11 (3e54c93a704957b63ee3494413a2b544fd3d825b) |
| os | Windows-10-10.0.19045-SP0 |
| python | 3.13.3 |
| replication | True |
| revision | f4039d9018ddc3f40f5523eab826a18a438270ba |
| topology | ['frontend-service', 'catalog-1', 'catalog-2', 'order-1', 'order-2'] |

## 2. Query latency

| Workload | Cache | Mean ms | Median ms | p95 ms | p99 ms | N | Failed % | Requests/s | Improvement % | Speedup |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Repeated info | on | 3.432 | 2.695 | 5.583 | 19.762 | 900 | 0.000 | 288.577 | 69.964 | 3.329 |
| Repeated info | off | 11.426 | 9.806 | 28.129 | 34.267 | 900 | 0.000 | 87.236 | — | — |
| Multiple books | on | 2.686 | 1.948 | 4.161 | 20.691 | 900 | 0.000 | 368.327 | 72.670 | 3.659 |
| Multiple books | off | 9.828 | 7.677 | 25.775 | 34.762 | 900 | 0.000 | 101.377 | — | — |
| Topic search | on | 9.411 | 6.934 | 27.546 | 32.078 | 900 | 0.000 | 105.846 | -28.326 | 0.779 |
| Topic search | off | 7.333 | 5.058 | 21.666 | 29.119 | 900 | 0.000 | 135.718 | — | — |

## 3. Purchase latency

| Workload | Cache | Mean ms | Median ms | p95 ms | p99 ms | N | Failed % | Requests/s | Improvement % | Speedup |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Purchase | on | 168.900 | 149.038 | 256.345 | 266.345 | 300 | 0.000 | 5.918 | -15.378 | 0.867 |
| Purchase | off | 146.388 | 145.944 | 169.443 | 176.237 | 300 | 0.000 | 6.828 | — | — |

## 4. Cache effectiveness

| Workload | Cache | Clients | Hits | Misses | Hit % | Invalidations | Evictions | Catalog lookup calls | Lookup call reduction % |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| W1 | on | 1 | 900 | 0 | 100.000 | 0 | 0 | 0 | 100.000 |
| W1 | off | 1 | 0 | 0 | — | 0 | 0 | 900 | 0.000 |
| W2 | on | 1 | 900 | 0 | 100.000 | 0 | 0 | 0 | 100.000 |
| W2 | off | 1 | 0 | 0 | — | 0 | 0 | 900 | 0.000 |
| W3 | on | 1 | 0 | 0 | — | 0 | 0 | 0 | — |
| W3 | off | 1 | 0 | 0 | — | 0 | 0 | 0 | — |
| W4 | on | 1 | 0 | 0 | — | 300 | 0 | 0 | — |
| W4 | off | 1 | 0 | 0 | — | 300 | 0 | 0 | — |
| W5 | on | 5 | 153 | 40 | 79.275 | 49 | 0 | 40 | 79.381 |
| W5 | off | 5 | 0 | 0 | — | 57 | 0 | 194 | 0.000 |
| W6 | on | 1 | 900 | 0 | 100.000 | 0 | 0 | 0 | 100.000 |
| W6 | off | 1 | 0 | 0 | — | 0 | 0 | 900 | 0.000 |
| W6 | on | 5 | 900 | 0 | 100.000 | 0 | 0 | 0 | 100.000 |
| W6 | off | 5 | 0 | 0 | — | 0 | 0 | 900 | 0.000 |
| W6 | on | 10 | 900 | 0 | 100.000 | 0 | 0 | 0 | 100.000 |
| W6 | off | 10 | 0 | 0 | — | 0 | 0 | 900 | 0.000 |

## 5. Consistency overhead

| Cache | Write | N | Invalidate ms | Complete ms | Callbacks ms | Catalog peer ACK ms | Catalog write ms | Callback p95 ms | Client write ms | Callback share % |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| on | buy | 90 | 2.947 | 2.893 | 5.840 | 18.176 | 66.309 | 6.968 | 169.136 | 8.807 |
| on | admin | 90 | 2.361 | 2.547 | 4.909 | 16.302 | 63.078 | 6.281 | 65.414 | 7.782 |
| off | buy | 90 | 2.868 | 2.923 | 5.791 | 13.786 | 52.377 | 7.651 | 133.499 | 11.056 |
| off | admin | 90 | 2.309 | 2.472 | 4.781 | 12.920 | 48.463 | 5.970 | 50.523 | 9.865 |

## 6. Post-invalidation lookup

| Cache | Write | Warm ms | First ms | Subsequent ms | Miss penalty ms |
| --- | --- | --- | --- | --- | --- |
| on | buy | 3.415 | 18.467 | 5.056 | 15.052 |
| on | admin | 2.551 | 7.836 | 3.080 | 5.285 |
| off | buy | 8.454 | 16.044 | 10.499 | 7.590 |
| off | admin | 5.967 | 7.314 | 5.735 | 1.347 |

Ordinary backend lookup control, with cache storage disabled and consistency still enabled (W2): 9.828 ms mean.

## 7. Concurrent and mixed workloads

| Workload | Cache | Clients | Request | Requests/s | Mean ms | p95 ms | Failed % | Pending | Final replica agreement |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| W5 | off | 5 | buy | 10.456 | 412.620 | 565.353 | 5.000 | 0 | True |
| W5 | off | 5 | lookup | 41.822 | 15.715 | 36.926 | 21.250 | 0 | True |
| W6 | off | 1 | all | 129.427 | 7.691 | 22.210 | 0.000 | 0 | True |
| W6 | off | 10 | all | 573.781 | 16.902 | 28.337 | 0.000 | 0 | True |
| W6 | off | 5 | all | 428.093 | 11.474 | 24.095 | 0.000 | 0 | True |
| W5 | on | 5 | buy | 9.608 | 542.016 | 930.845 | 18.333 | 0 | True |
| W5 | on | 5 | lookup | 38.434 | 8.416 | 35.759 | 20.417 | 0 | True |
| W6 | on | 1 | all | 381.853 | 2.592 | 5.689 | 0.000 | 0 | True |
| W6 | on | 10 | all | 1875.239 | 5.161 | 7.408 | 0.000 | 0 | True |
| W6 | on | 5 | all | 1456.762 | 3.318 | 4.319 | 0.000 | 0 | True |

## 8. Experimental correctness

| Cache | Repetition | Final stock by ID | Orders | Catalog committed | Replica agreement | Duplicate orders | SQLite integrity |
| --- | --- | --- | --- | --- | --- | --- | --- |
| on | 1 | 1=10, 2=899, 3=945, 4=8, 5=959, 6=7, 7=8 | 197 | 235 | True | 0 | ok, ok, ok, ok |
| off | 1 | 1=10, 2=899, 3=945, 4=8, 5=959, 6=7, 7=8 | 197 | 235 | True | 0 | ok, ok, ok, ok |
| off | 2 | 1=10, 2=909, 3=947, 4=8, 5=947, 6=7, 7=8 | 197 | 235 | True | 0 | ok, ok, ok, ok |
| on | 2 | 1=10, 2=909, 3=947, 4=8, 5=947, 6=7, 7=8 | 197 | 235 | True | 0 | ok, ok, ok, ok |
| on | 3 | 1=10, 2=921, 3=930, 4=8, 5=952, 6=7, 7=8 | 197 | 235 | True | 0 | ok, ok, ok, ok |
| off | 3 | 1=10, 2=921, 3=930, 4=8, 5=952, 6=7, 7=8 | 197 | 235 | True | 0 | ok, ok, ok, ok |
