# Bazar.com Lab 2 performance evaluation

The official experiments compare average query and buy time with and without cache, then measure consistency overhead and the first miss after invalidation. The primary comparison uses the same five Docker services in both modes, with internal authentication, replication and cache consistency active. Only storage of lookup values changes. Topic search is measured separately because the cache applies to book information.

## Results at a glance

| Workload | Cache enabled, mean ms | Cache disabled, mean ms | Observed change |
| --- | ---: | ---: | --- |
| W1 repeated book lookup | 3.432 | 11.426 | 70.0% lower, 3.33× speedup |
| W2 multi-book lookup | 2.686 | 9.828 | 72.7% lower, 3.66× speedup |
| W3 topic search | 9.411 | 7.333 | 28.3% higher with cache enabled |
| W4 purchase | 168.900 | 146.388 | 15.4% higher with cache enabled |

All W1–W4 attempts succeeded: 900 requests per query workload and mode, and 300 purchases per mode. Three paired repetitions finished with 13,800 measured requests, 13,686 successes and 114 client-observed HTTP 503s. The separate warm-up had 1,980 requests and 30 HTTP 503s. The runner retained all statuses. Twenty-one ambiguous purchases, including seven in warm-up, were reconciled with their original key outside the measured windows. All 21 returned 200 on replay.

| Workload | Cache-enabled means in reps 1–3 (ms) | Cache-disabled means in reps 1–3 (ms) |
| --- | --- | --- |
| W1 | 4.365, 3.110, 2.822 | 11.057, 11.614, 11.608 |
| W2 | 3.479, 2.578, 2.001 | 10.141, 9.837, 9.506 |
| W3 | 9.632, 9.232, 9.369 | 7.095, 8.394, 6.512 |
| W4 | 146.386, 143.711, 216.603 | 140.908, 147.923, 150.333 |

## Method

Each mode and repetition starts from fresh SQLite volumes and the same application images. The runner alternates the order of modes and supplies the same deterministic request sequence to both modes for each paired repetition. JVM startup, inventory preparation and warm-up are excluded. Each independent purchase has a new UUID. The stock setup changes only isolated fixture inventory via the administrative API. See the [benchmark instructions](../tests/lab2-performance/README.md) for request counts, controls and exact commands.

The host client times complete HTTP responses using `perf_counter_ns()`. For administrative updates, the client inside the Compose network records curl's HTTP duration. Catalog records its own invalidation, completion, peer ACK and end-to-end coordinator-write timings. These measure separate scopes. The sum of the two Catalog callback durations quantifies observed coordination time on the write path, without attributing the whole purchase time or the difference between two cache modes to consistency.

The statistics use validated successful responses for latency, all attempted responses for failure rates, and attempted requests divided by phase wall time for throughput. Pooled percentiles use nearest rank on raw successes. The latency summary preserves individual repetitions and reports population standard deviation. A pending response or a fail-closed lookup is recorded as a failed client attempt even when the protocol behaved correctly.

## Tables and artifacts

- [Generated experimental tables](performance/tables.md) include the environment, query and buy latencies, cache counters, callback and post-invalidation latency, concurrency, and database correctness.
- [Raw response samples](performance/raw/requests.csv), [run metadata and database checks](performance/raw/runs.json), [environment and image identities](performance/raw/environment.json).
- [Summary CSV](performance/summary.csv), [summary JSON](performance/summary.json).

## Figures

![Mean lookup and search latency](performance/graphs/query-latency.png)
![Mean buy latency](performance/graphs/purchase-latency.png)
![Lookup cache and backend request counts](performance/graphs/cache-effectiveness.png)
![Invalidation, completion and replica callback time](performance/graphs/consistency-overhead.png)
![Warm and post-invalidation lookup latency](performance/graphs/post-invalidation-latency.png)
![Throughput by concurrency](performance/graphs/throughput-concurrency.png)
![Mixed-workload latency](performance/graphs/mixed-workload-latency.png)

Regenerate the tables and figures with `python -B tests/lab2-performance/analyze.py docs/performance/raw docs/performance`.

## Interpretation boundaries

The lookup speedup held in all three paired repetitions. In the warmed W1 and W2 populations, the enabled mode recorded 1,800 hits and zero backend lookups. The disabled mode recorded 1,800 Catalog lookup requests. A18 separately captured the first miss. Search is always forwarded, so its observed difference does not establish a direct cache effect. Both modes pay synchronous replication and coordination costs, and purchases are never cached. The third enabled purchase repetition had a substantially higher mean than the first two. The experiment establishes no reliable purchase speedup.

The callback totals for cache-enabled purchases and price updates were 5.840 ms and 4.909 ms, respectively. The corresponding first lookup means were 18.467 ms and 7.836 ms, falling to 5.056 ms and 3.080 ms for the following hit. Disabling value storage while keeping fencing gave callback totals of 5.791 ms for purchases and 4.781 ms for price updates. Each pair of callback durations is measured from the same Catalog write. Division by that coordinator's write time estimates the contribution of those callbacks within that scope. The experiment did not run an unsafe cache-without-invalidation control.

All 114 measured failures occurred in W5. The enabled workload observed 49 lookup and 11 buy responses with 503; the disabled workload observed 51 lookup and 3 buy responses with 503. Counts under “Pending” in generated tables refer to the explicit `WRITE_PENDING` JSON code. Ambiguous HTTP 503 purchases also qualify for same-key reconciliation. Temporary lookup failures reflect fail-closed windows, and the Catalog gate also limits throughput for concurrent writes on different books. The raw pilot in [performance/pilot](performance/pilot) preserves 2,280 requests from the initial trial that stopped on unsettled journals; it is excluded from the paired results. The final runner deliberately recorded reconciliation separately before the read-only database check.

All 180 purchase cycles and 180 price-update cycles used actual operations, and every successful post-write read was checked against the expected fresh fields. In repetition 1, the first through last measured post-purchase quantity for book 2 progressed from 928 to 899, reconstructed from the 30 checked serial decrements and final SQLite value. The measured admin cycles advanced book 5 from a checked price of 46.50 after the first update to 53.75 after the last. Both Catalog replicas and both Order replicas agreed in all six runs, with 197 orders per Order replica and 235 committed Catalog writes per run. The final quantities matched within each paired repetition.

At 10 concurrent lookup clients, storage-enabled throughput reached 1,875 requests/s and disabled throughput reached 574 requests/s. The seven-book data set does not pressure the default 256-entry LRU. Docker Desktop/WSL2 scheduling, resource limits, TCP connection setup and JVM warm-up affect latency. The runs describe this machine and workload. An already-selected cache hit can still be delivered after invalidation if its decision preceded the fence. Catalog and Order keep separate durable state, so these experiments do not establish a cross-service atomic transaction.
