"""Recompute response statistics, tables and graphs from saved measurements."""

import argparse
from collections import defaultdict
import csv
import json
from math import ceil
from pathlib import Path
from statistics import fmean, median, pstdev


def latency(values, total, wall_ns=None):
    values = sorted(values)

    def rank(percent):
        return values[ceil(percent * len(values)) - 1]

    return {
        "requests": total, "success": len(values), "failed": total - len(values),
        "failure_pct": 100 * (total - len(values)) / total if total else 0,
        "mean_ms": fmean(values) / 1e6 if values else None,
        "median_ms": median(values) / 1e6 if values else None,
        "p95_ms": rank(.95) / 1e6 if values else None,
        "p99_ms": rank(.99) / 1e6 if values else None,
        "min_ms": values[0] / 1e6 if values else None,
        "max_ms": values[-1] / 1e6 if values else None,
        "stddev_ms": pstdev(values) / 1e6 if values else None,
        "throughput_rps": total * 1e9 / wall_ns if wall_ns else None,
    }


def analyze(source):
    environment = json.loads((source / "environment.json").read_text(encoding="utf-8"))
    runs = json.loads((source / "runs.json").read_text(encoding="utf-8"))["runs"]
    groups = defaultdict(list)
    windows = defaultdict(int)
    counters = defaultdict(lambda: defaultdict(int))
    callbacks = defaultdict(list)
    for run in runs:
        mode = run["mode"]
        for task in run["workloads"]:
            if task["phase"] != "measure":
                continue
            name, workers = task["name"], str(task["concurrency"])
            for rep in (str(run["repetition"]), "all"):
                windows[(mode, rep, name, workers)] += task["window_ns"]
            for key, value in task["metrics_delta"].items():
                counters[(mode, name, workers)][key] += value
        for data in run["callbackTimings"].values():
            callbacks[(mode, data["kind"])].append(data)

    with (source / "requests.csv").open(newline="", encoding="utf-8") as raw:
        for row in csv.DictReader(raw):
            if row["phase"] != "measure":
                continue
            for rep in (row["repetition"], "all"):
                key = (row["mode"], rep, row["workload"], row["concurrency"])
                groups[(*key, row["kind"])].append(row)
                groups[(*key, "all")].append(row)
    if not groups or not runs:
        raise ValueError("No recorded primary measurements")

    summary = {}
    for key, samples in sorted(groups.items()):
        all_attempts = len(samples)
        successes = [int(sample["latency_ns"]) for sample in samples if sample["outcome"] == "ok"]
        metric = latency(successes, all_attempts, windows[key[:-1]])
        metric["http_statuses"] = dict(sorted(
            (status, sum(row["status"] == status for row in samples)) for status in {row["status"] for row in samples}))
        metric["pending"] = sum(row["outcome"] == "WRITE_PENDING" for row in samples)
        metric["transport_timeouts"] = sum(row["outcome"] == "transport_timeout" for row in samples)
        summary[key] = metric

    phases = {}
    for key, rows in sorted(callbacks.items()):
        phases[key] = {stage: latency([row[stage] for row in rows], len(rows))
                       for stage in ("fenced", "cache_released", "peer_ack", "write_ack")}
        phases[key]["total_callbacks"] = latency([row["fenced"] + row["cache_released"] for row in rows], len(rows))
        phases[key]["callback_pct"] = 100 * (
            phases[key]["total_callbacks"]["mean_ms"] / phases[key]["write_ack"]["mean_ms"])
    return environment, runs, summary, counters, phases


def save_summary(output, summary, counters, phases):
    output.mkdir(parents=True, exist_ok=True)
    keys = ("mode", "repetition", "workload", "concurrency", "kind")
    rows = [dict(zip(keys, key), **row) for key, row in summary.items()]
    with (output / "summary.csv").open("w", newline="", encoding="utf-8") as file:
        writer = csv.DictWriter(file, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows({**row, "http_statuses": json.dumps(row["http_statuses"], sort_keys=True)} for row in rows)
    (output / "summary.json").write_text(json.dumps({
        "latencies": rows,
        "cache": {"|".join(key): dict(value) for key, value in sorted(counters.items())},
        "callbackTimings": {"|".join(key): value for key, value in sorted(phases.items())},
    }, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def render_tables(output, environment, runs, summary, counters, phases):
    def table(header, rows):
        def cell(value):
            return ("—" if value is None else f"{value:.3f}" if isinstance(value, float) else str(value)).replace("|", " / ")
        return ["| " + " | ".join(map(cell, row)) + " |"
                for row in (header, ["---"] * len(header), *rows)]

    def stats(mode, workload, workers=1, kind="all"):
        return summary[(mode, "all", workload, str(workers), kind)]

    def compare(name, workers=1, kind="all"):
        peers = {mode: stats(mode, name, workers, kind) for mode in ("on", "off")}
        enabled, disabled = (peers[key]["mean_ms"] for key in ("on", "off"))
        change = 100 * (disabled - enabled) / disabled if enabled is not None and disabled else None
        ratio = disabled / enabled if enabled and disabled is not None else None
        return peers, change, ratio

    def latency_rows(names):
        result = []
        for name, label in names:
            peers, change, ratio = compare(name)
            for mode, row in peers.items():
                result.append([label, mode, row["mean_ms"], row["median_ms"], row["p95_ms"], row["p99_ms"],
                               row["requests"], row["failure_pct"], row["throughput_rps"],
                               change if mode == "on" else None, ratio if mode == "on" else None])
        return result

    headings = ["Workload", "Cache", "Mean ms", "Median ms", "p95 ms", "p99 ms", "N", "Failed %",
                "Requests/s", "Improvement %", "Speedup"]
    lines = ["# Lab 2 measured results", "", "## 1. Environment", ""]
    lines += table(["Factor", "Observed setting"], [[key, value] for key, value in environment.items()
                                                    if key not in {"settings", "runtimeImages"}])
    lines += ["", "## 2. Query latency", ""] + table(
        headings, latency_rows([("W1", "Repeated info"), ("W2", "Multiple books"), ("W3", "Topic search")]))
    lines += ["", "## 3. Purchase latency", ""] + table(headings, latency_rows([("W4", "Purchase")]))

    effects = []
    for workload in ("W1", "W2", "W3", "W4", "W5", "W6"):
        levels = sorted({int(workers) for _, name, workers in counters if name == workload})
        for level in levels:
            uncached_calls = counters[("off", workload, str(level))]["backendRequests"]
            for mode in ("on", "off"):
                values = counters[(mode, workload, str(level))]
                hits, misses = values["hits"], values["misses"]
                backend = values["backendRequests"]
                effects.append([workload, mode, level, hits, misses,
                                100 * hits / (hits + misses) if hits + misses else None,
                                values["invalidations"], values["evictions"], backend,
                                100 * (uncached_calls - backend) / uncached_calls if uncached_calls else None])
    lines += ["", "## 4. Cache effectiveness", ""]
    lines += table(["Workload", "Cache", "Clients", "Hits", "Misses", "Hit %", "Invalidations",
                    "Evictions", "Catalog lookup calls", "Lookup call reduction %"], effects)

    overhead = []
    after = []
    for mode in ("on", "off"):
        for name, kind in (("purchase-invalidation", "buy"), ("admin-invalidation", "admin")):
            phases_by_kind = phases[(mode, kind)]
            overhead.append([mode, kind, phases_by_kind["fenced"]["requests"], *[
                phases_by_kind[stage]["mean_ms"] for stage in
                ("fenced", "cache_released", "total_callbacks", "peer_ack", "write_ack")],
                             phases_by_kind["total_callbacks"]["p95_ms"],
                             stats(mode, name, kind=kind)["mean_ms"], phases_by_kind["callback_pct"]])
            warm, first, following = (stats(mode, name, kind=kind)["mean_ms"]
                                      for kind in ("warm_hit", "first_lookup", "subsequent_lookup"))
            after.append([mode, kind, warm, first, following,
                          first - warm if first is not None and warm is not None else None])
    lines += ["", "## 5. Consistency overhead", ""]
    lines += table(["Cache", "Write", "N", "Invalidate ms", "Complete ms", "Callbacks ms", "Catalog peer ACK ms",
                    "Catalog write ms", "Callback p95 ms", "Client write ms", "Callback share %"], overhead)
    lines += ["", "## 6. Post-invalidation lookup", ""]
    lines += table(["Cache", "Write", "Warm ms", "First ms", "Subsequent ms", "Miss penalty ms"], after)
    lines += ["", "Ordinary backend lookup control, with cache storage disabled and consistency still enabled "
              f"(W2): {stats('off', 'W2')['mean_ms']:.3f} ms mean."]
    lines += ["", "## 7. Concurrent and mixed workloads", ""]
    lines += table(["Workload", "Cache", "Clients", "Request", "Requests/s", "Mean ms", "p95 ms",
                    "Failed %", "Pending", "Final replica agreement"], [
        [name, mode, workers, kind, row["throughput_rps"], row["mean_ms"], row["p95_ms"],
         row["failure_pct"], row["pending"],
         all(run["finalDatabase"]["replicaAgreement"] for run in runs if run["mode"] == mode)]
        for (mode, rep, name, workers, kind), row in summary.items()
        if rep == "all" and (name == "W5" and kind in {"lookup", "buy"} or name == "W6" and kind == "all")])
    lines += ["", "## 8. Experimental correctness", ""]
    lines += table(["Cache", "Repetition", "Final stock by ID", "Orders", "Catalog committed",
                    "Replica agreement", "Duplicate orders", "SQLite integrity"], [
        [run["mode"], run["repetition"], ", ".join(f"{row[0]}={row[3]}" for row in run["finalDatabase"]["books"]),
         run["finalDatabase"]["logicalOrders"], run["finalDatabase"]["catalogCommitted"],
         run["finalDatabase"]["replicaAgreement"], run["finalDatabase"]["duplicateLogicalOrders"],
         ", ".join(run["finalDatabase"]["integrity"].values())] for run in runs])
    (output / "tables.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


def render_graphs(directory, summary, counters, phases):
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt

    directory.mkdir(parents=True, exist_ok=True)
    colors = {"on": "#087e8b", "off": "#cf6a30"}
    modes = ("on", "off")
    plt.rcParams.update({"font.size": 10, "axes.spines.top": False, "axes.spines.right": False,
                         "savefig.dpi": 155})

    def value(mode, name, kind="all", workers="1", field="mean_ms"):
        return summary[(mode, "all", name, workers, kind)][field]

    def publish(filename, title, categories, values, y_label="Latency (ms)", spread=None, x_label=None):
        fig, ax = plt.subplots(figsize=(8.2, 4.2), layout="constrained")
        for index, mode in enumerate(modes):
            offset = (index - .5) * .36
            points = [i + offset for i in range(len(categories))]
            yerr = None if spread is None else spread[mode]
            ax.bar(points, values[mode], width=.36, color=colors[mode], label=f"Cache {mode}",
                   yerr=yerr, capsize=3)
        ax.set_xticks(range(len(categories)), categories)
        ax.set(ylabel=y_label, title=title, ylim=(0, None))
        if x_label:
            ax.set_xlabel(x_label)
        ax.grid(axis="y", alpha=.18)
        ax.set_axisbelow(True)
        ax.legend(frameon=False)
        fig.savefig(directory / f"{filename}.png", metadata={"Software": "Bazar Lab 2 analysis"})
        plt.close(fig)

    query = [("W1", "Repeated info"), ("W2", "Multi-book info"), ("W3", "Topic search")]
    publish("query-latency", "Average query response time", [label for _, label in query],
            {mode: [value(mode, name) for name, _ in query] for mode in modes})
    purchase_spread = {mode: [pstdev(row["mean_ms"] for (m, rep, name, _, kind), row in summary.items()
                                     if m == mode and rep != "all" and name == "W4" and kind == "all")]
                       for mode in modes}
    publish("purchase-latency", "Average purchase response time ± SD of run means", ["Purchase"],
            {mode: [value(mode, "W4")] for mode in modes}, spread=purchase_spread)
    publish("cache-effectiveness", "Measured lookup events across W1 and W2",
            ["Hits", "Misses", "Catalog requests"],
            {mode: [sum(counters[(mode, name, "1")][key] for name in ("W1", "W2"))
                    for key in ("hits", "misses", "backendRequests")] for mode in modes}, "Events")
    stage_names = ("fenced", "cache_released", "total_callbacks", "peer_ack")
    publish("consistency-overhead", "Catalog callback timing during purchases",
            ["Invalidate", "Complete", "Callbacks total", "Catalog replication"],
            {mode: [phases[(mode, "buy")][stage]["mean_ms"] for stage in stage_names] for mode in modes})
    cycle = ("warm_hit", "first_lookup", "subsequent_lookup")
    publish("post-invalidation-latency", "Lookup latency around a purchase invalidation",
            ["Before write", "First read after write", "Following read"],
            {mode: [value(mode, "purchase-invalidation", kind) for kind in cycle] for mode in modes})
    level = sorted({int(workers) for _, _, name, workers, _ in summary if name == "W6"})
    publish("throughput-concurrency", "Book lookup throughput by concurrency", [str(n) for n in level],
            {mode: [value(mode, "W6", workers=str(n), field="throughput_rps") for n in level] for mode in modes},
            "Requests per second", x_label="Concurrent clients")
    publish("mixed-workload-latency", "Mixed workload response time by request type",
            ["Book lookup", "Purchase"], {mode: [value(mode, "W5", kind, "5") for kind in ("lookup", "buy")]
                                          for mode in modes})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("raw", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--no-graphs", action="store_true")
    args = parser.parse_args()
    environment, runs, stats, counts, phases = analyze(args.raw)
    save_summary(args.output, stats, counts, phases)
    if not args.no_graphs:
        render_tables(args.output, environment, runs, stats, counts, phases)
        render_graphs(args.output / "graphs", stats, counts, phases)


if __name__ == "__main__":
    main()
