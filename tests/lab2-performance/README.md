# Reproduce Lab 2 performance measurements

Run from the repository root with Docker Desktop in Linux-container mode, Java 21, Maven, Python 3, and Matplotlib for figures. Check `docker info` and use a hostname accessible only on loopback. The runner builds a common set of service images and gives each mode and repetition a fresh Compose project, generated internal credential, ephemeral host port and four isolated volumes. It removes each project after reading its final database evidence.

```powershell
python -B tests/lab2-performance/benchmark.py --output docs/performance/raw
python -B tests/lab2-performance/analyze.py docs/performance/raw docs/performance
```

Use `--images-project <project>` to reuse the exact five images retained by a verified integration run. Use a fresh output directory if re-running the workload. To verify generated files from saved measurements, substitute a new summary directory in the analysis command and compare its CSV, JSON, tables and PNG hashes to the published files. Run measurement jobs one at a time.

| Group | Default per mode and independent repetition |
| --- | --- |
| W1 | 35 warm-up and 300 timed same-book lookups, sequential |
| W2 | 35 warm-up and 300 timed seeded multi-book lookups, sequential |
| W3 | 35 warm-up and 300 timed topic searches, sequential and uncached |
| W4 | 35 warm-up and 100 timed independent purchases, sequential |
| W5 | 35 warm-up and 100 timed requests at 5 workers, randomly ordered with 80% lookups and 20% purchases |
| W6 | 35 warm-up and 300 timed lookups at each of 1, 5, 10 workers |
| Post-invalidation | 5 warm-up and 30 timed cycles per purchase and price change, with priming, pre-write read, write, first read and following read |

The default is three independent repetitions, alternating mode order and reusing the same per-repetition seed in both modes. The runner prepares 1000 copies of each selected book through the public Catalog admin API from inside the isolated service network. Preparation, JVM startup and warm-up are outside measured statistics. Journals and initial data are freshly seeded per repetition. Only the cache storage flag differs; fencing, authentication, replicas and timeouts stay enabled. Resetting workloads inside a repetition would remove expected warm-cache state, so the workload order is fixed and documented. Standalone or consistency-disabled results are outside the primary comparison.

Each Host HTTP sample opens a connection and times through full body consumption via `time.perf_counter_ns()`. The independent administration call uses in-network curl's `time_total`, excluding the Docker CLI startup. The Catalog log stage times use `System.nanoTime()`; they cover callbacks and peer ACK separately and correlate by operation ID. Cache metrics are read before and after each quiescent phase, and counters record actual lookup routes. The measurements retain all response statuses, including pending responses, rejected reads and transport timeouts. Successful-latency statistics include only validated HTTP 200 responses. Percentiles use nearest rank over pooled raw successes, the median uses the ordinary middle value(s), the reported standard deviation is population SD, and throughput uses total attempts divided by phase wall time. Throughput for either component of a mixed stream uses the common phase wall time.

After finishing the primary measured phases, the runner resolves purchases with ambiguous 503/504 or transport outcomes serially using the original operation ID. The `reconcile` samples do not replace the original results and are excluded from latency and throughput statistics. Reconciliation makes it possible to assert complete journal and inventory agreement after each repetition.

The runner verifies all four databases read-only after the primary workloads and after the consistency cycles, including replica versions, stock, journals, logical orders and SQLite integrity. Invalidation overhead is measured directly as callback time. The difference between the two cache modes does not isolate the cost of the consistency protocol.
