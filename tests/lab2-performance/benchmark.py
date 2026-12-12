"""Run paired Bazar workloads on fresh, uniquely named five-service Compose projects."""

import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import csv
import http.client
import json
import os
from pathlib import Path
import platform
import random
import re
import secrets
import subprocess
import sys
import tempfile
from time import perf_counter_ns
from urllib.parse import urlsplit
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from lab2_docker import SERVICES, TOKEN_HEADER, compose, internal, request, snapshot

ROUNDS = 3
KEY = "Idempotency-Key"
STAGES = re.compile(r"operationId=([0-9a-f-]+) stage=(fenced|cache_released|peer_ack|write_ack) .*?elapsedNanos=(\d+)")
TOPICS = ("distributed%20systems", "undergraduate%20school")
FIELDS = ("mode", "repetition", "workload", "phase", "concurrency", "kind", "book", "operation_id",
          "status", "outcome", "latency_ns")


def context_output(*args):
    return subprocess.run(args, text=True, capture_output=True, check=True, timeout=40).stdout.strip()


def record_json(path, value):
    path.write_text(json.dumps(value, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def require_success(result, label):
    status, body, _ = result
    if status != 200:
        raise RuntimeError(f"{label} returned HTTP {status}")
    return body


@contextmanager
def deployment(images, mode, repetition):
    project = f"bazar-p8-perf-{mode}-{repetition}-{uuid4().hex[:8]}"
    with tempfile.TemporaryDirectory(prefix="bazar-p8-compose-") as scratch:
        override = Path(scratch) / "images.json"
        record_json(override, {"services": {service: {"image": f"{images}-{service}"} for service in SERVICES}})
        args = ("-f", "docker-compose.yml", "-f", str(override))
        os.environ.update(INTERNAL_SERVICE_TOKEN=secrets.token_hex(32), CACHE_ENABLED=str(mode == "on").lower(),
                          BAZAR_FRONTEND_BIND_ADDRESS="127.0.0.1", BAZAR_FRONTEND_PORT="0")
        try:
            compose(project, *args, "config", "--quiet")
            compose(project, *args, "up", "-d", "--no-build", "--wait", "--wait-timeout", "150")
            port = int(compose(project, *args, "port", "frontend-service", "8083").strip().rsplit(":", 1)[1])
            yield project, port
        finally:
            compose(project, *args, "down", "--volumes", "--remove-orphans")
            print("Cleaned isolated project", project, flush=True)


class Dataset:
    def __init__(self, directory):
        self.directory = directory
        self.events = directory / "requests.csv"
        self.metadata = {"runs": []}
        with self.events.open("x", newline="", encoding="utf-8") as output:
            csv.DictWriter(output, fieldnames=FIELDS).writeheader()

    def save(self, rows):
        with self.events.open("a", newline="", encoding="utf-8") as output:
            csv.DictWriter(output, fieldnames=FIELDS).writerows(rows)


class Experiment:
    def __init__(self, dataset, config, project, port, mode, repetition):
        self.dataset, self.config, self.project = dataset, config, project
        self.mode, self.repetition = mode, repetition
        self.base = config.frontend_url.format(port=port)
        address = urlsplit(self.base)
        if address.port != port or address.hostname not in {"localhost", "127.0.0.1"}:
            raise ValueError("Frontend URL must use the isolated project's published loopback port")
        self.token = os.environ["INTERNAL_SERVICE_TOKEN"]
        self.records = {"mode": mode, "repetition": repetition, "project": project, "workloads": []}
        self.measurement_keys = {}
        self.successful_purchases = Counter()
        self.replay_candidates = []

    def measure(self, workload, phase, concurrency, kind, book):
        key = str(uuid4()) if kind == "buy" else ""
        path = f"/purchase/{book}" if kind == "buy" else f"/search/{book}" if kind == "search" else f"/info/{book}"
        started = perf_counter_ns()
        try:
            status, value, _ = request(self.base, path, "POST" if key else "GET",
                                       headers={KEY: key} if key else None, timeout=self.config.timeout)
            outcome = value.get("code", "") if isinstance(value, dict) else ""
            if status == 200:
                valid = (kind == "buy" and isinstance(value, dict) and isinstance(value.get("message"), str)
                         or kind == "search" and isinstance(value, list)
                         or kind not in ("buy", "search") and isinstance(value, dict)
                         and {"title", "quantity", "price"} <= value.keys())
                outcome = "ok" if valid else "invalid_payload"
        except TimeoutError:
            status, value, outcome = 0, None, "transport_timeout"
        except (OSError, http.client.HTTPException):
            status, value, outcome = 0, None, "transport_error"
        row = self.row(workload, phase, concurrency, kind, book, key, status, outcome, perf_counter_ns() - started)
        return row, value

    def row(self, workload, phase, concurrency, kind, book, key, status, outcome, elapsed):
        return dict(zip(FIELDS, (self.mode, self.repetition, workload, phase, concurrency, kind, book, key,
                                 status, outcome or ("ok" if status == 200 else "http_error"), elapsed)))

    def metrics(self):
        return require_success(request(self.base, "/internal/cache/metrics", headers={TOKEN_HEADER: self.token}),
                               "cache metrics")

    def block(self, workload, concurrency, warm, measured):
        for phase, sequence in (("warmup", warm), ("measure", measured)):
            before = self.metrics()
            # Create the worker pool before starting the measured wall clock.
            with ThreadPoolExecutor(max_workers=concurrency) as pool:
                start = perf_counter_ns()
                result = pool.map(lambda task: self.measure(workload, phase, concurrency, *task), sequence)
                rows = [row for row, _ in result]
                span = perf_counter_ns() - start
            self.save_phase(workload, phase, concurrency, before, rows, span)

    def save_phase(self, workload, phase, concurrency, before, rows, span):
        self.dataset.save(rows)
        after = self.metrics()
        self.records["workloads"].append({"name": workload, "phase": phase, "concurrency": concurrency,
                                         "window_ns": span, "cache_entries": after["entries"],
                                         "metrics_delta": {name: after[name] - value for name, value in before.items()
                                                           if type(value) is int and name != "entries"}})
        for row in rows:
            if row["kind"] == "buy":
                if row["outcome"] == "ok":
                    self.successful_purchases[int(row["book"])] += 1
                elif row["status"] in (0, 503, 504):
                    self.replay_candidates.append(row)
            if phase == "measure" and row["outcome"] == "ok" and row["operation_id"]:
                self.measurement_keys[row["operation_id"]] = (workload, row["kind"])

    def reconcile(self):
        """Resolve ambiguous purchases serially outside the measured workload."""
        outcomes = []
        for original in self.replay_candidates:
            book, key = original["book"], original["operation_id"]
            finished = False
            for _ in range(3):
                started = perf_counter_ns()
                try:
                    status, body, _ = request(self.base, f"/purchase/{book}", "POST", headers={KEY: key},
                                              timeout=self.config.timeout)
                    outcome = body.get("code", "") if isinstance(body, dict) else ""
                    if status == 200 and isinstance(body, dict) and isinstance(body.get("message"), str):
                        outcome = "ok"
                    elif status == 200:
                        outcome = "invalid_payload"
                except TimeoutError:
                    status, outcome = 0, "transport_timeout"
                except (OSError, http.client.HTTPException):
                    status, outcome = 0, "transport_error"
                self.dataset.save([self.row(original["workload"], "reconcile", 1, "buy", book, key, status,
                                            outcome, perf_counter_ns() - started)])
                if outcome == "ok":
                    self.successful_purchases[int(book)] += 1
                    finished = True
                    break
                if status == 409:
                    finished = True
                    break
            if not finished:
                raise RuntimeError(f"Could not reconcile a purchase with HTTP {status}")
            outcomes.append(status)
        self.records["purchaseReconciliation"] = dict(Counter(outcomes))

    def cycles(self, operation, book, initial_quantity, initial_price):
        expected_qty, expected_price = initial_quantity, initial_price
        for phase, count in (("warmup", 5), ("measure", self.config.cycles)):
            before = self.metrics()
            start = perf_counter_ns()
            results = []
            for _ in range(count):
                for kind in ("prime", "warm_hit"):
                    row, data = self.measure(operation, phase, 1, kind, book)
                    results.append(row)
                    if row["outcome"] != "ok":
                        self.dataset.save(results)
                        raise RuntimeError(f"{operation}: cache preparation returned {row['status']}")
                    assert (data["quantity"], data["price"]) == (expected_qty, expected_price)
                if operation == "purchase-invalidation":
                    row, _ = self.measure(operation, phase, 1, "buy", book)
                    if row["outcome"] == "ok":
                        expected_qty -= 1
                else:
                    key = str(uuid4())
                    expected_price += 0.25
                    status, body, elapsed_ms = internal(self.project, "catalog-1", f"/api/catalog/update/{book}",
                                                        "PUT", {"price": expected_price}, {KEY: key})
                    row = self.row(operation, phase, 1, "admin", book, key, status, "", round(elapsed_ms * 1e6))
                    if status == 200:
                        assert (body["quantity"], body["price"]) == (expected_qty, expected_price)
                results.append(row)
                if row["outcome"] != "ok":
                    self.dataset.save(results)
                    raise RuntimeError(f"{operation}: write returned {row['status']}")
                for kind in ("first_lookup", "subsequent_lookup"):
                    row, data = self.measure(operation, phase, 1, kind, book)
                    results.append(row)
                    if row["outcome"] == "ok" and (data["quantity"], data["price"]) != (expected_qty, expected_price):
                        self.dataset.save(results)
                        raise RuntimeError(f"{operation}: stale value")
            self.save_phase(operation, phase, 1, before, results, perf_counter_ns() - start)
        return expected_qty

    def run(self):
        config = self.config
        seeded = snapshot(self.project)
        assert seeded["logicalOrders"] == 0 and seeded["catalogCommitted"] == 0
        for book in config.book_ids:
            require_success(internal(self.project, "catalog-1", f"/api/catalog/update/{book}", "PUT",
                                     {"quantity": config.stock}, {KEY: str(uuid4())}), "stock preparation")
        first, last = config.book_ids[0], config.book_ids[-1]
        seed = config.seed + self.repetition

        def sequence(kind, count, books):
            randomizer = random.Random(seed)
            return [(kind, randomizer.choice(books)) for _ in range(count)]

        def mixed(count):
            randomizer = random.Random(seed)
            kinds = ["buy"] * (count // 5) + ["lookup"] * (count - count // 5)
            randomizer.shuffle(kinds)
            return [(kind, randomizer.choice(config.book_ids)) for kind in kinds]

        workloads = (
            ("W1", "lookup", config.lookups, [first]),
            ("W2", "lookup", config.lookups, config.book_ids),
            ("W3", "search", config.lookups, TOPICS),
            ("W4", "buy", config.purchases, config.book_ids),
        )
        for name, kind, count, books in workloads:
            self.block(name, 1, sequence(kind, config.warmup, books), sequence(kind, count, books))
        self.block("W5", 5, mixed(config.warmup), mixed(config.mixed))
        for workers in config.concurrency:
            self.block("W6", workers, sequence("lookup", config.warmup, config.book_ids),
                       sequence("lookup", config.lookups, config.book_ids))

        self.reconcile()
        normal = snapshot(self.project)
        lookup = {row[0]: row for row in normal["books"]}
        self.cycles("purchase-invalidation", first, lookup[first][3], lookup[first][4])
        if first == last:
            remaining = config.stock - self.successful_purchases[first]
        else:
            remaining = lookup[last][3]
        self.cycles("admin-invalidation", last, remaining, lookup[last][4])
        final = snapshot(self.project)
        assert final["logicalOrders"] == sum(self.successful_purchases.values())
        for row in final["books"]:
            if row[0] in config.book_ids:
                assert row[3] == config.stock - self.successful_purchases[row[0]], row
        logs = compose(self.project, "logs", "--no-color")
        assert self.token not in logs
        timings = {}
        for key, stage, elapsed in STAGES.findall(logs):
            if key in self.measurement_keys:
                entry = timings.setdefault(key, {})
                assert stage not in entry, (key, stage)
                entry[stage] = int(elapsed)
        required = {key for key, (name, _) in self.measurement_keys.items() if name.endswith("-invalidation")}
        assert all(set(timings.get(key, {})) == {"fenced", "cache_released", "peer_ack", "write_ack"}
                   for key in required), "Missing callback timing"
        self.records.update(finalDatabase=final, initialInventory=config.stock,
                            callbackTimings={key: {**timings[key], "workload": self.measurement_keys[key][0],
                                                   "kind": self.measurement_keys[key][1]} for key in sorted(required)})
        self.dataset.metadata["runs"].append(self.records)
        record_json(self.dataset.directory / "runs.json", self.dataset.metadata)
        print(f"Measured {self.mode} repetition {self.repetition}: {final['logicalOrders']} orders", flush=True)


def options():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--frontend-url", default="http://127.0.0.1:{port}")
    parser.add_argument("--cache-mode", choices=("both", "on", "off"), default="both")
    parser.add_argument("--lookups", type=int, default=300)
    parser.add_argument("--purchases", type=int, default=100)
    parser.add_argument("--mixed", type=int, default=100)
    parser.add_argument("--warmup", type=int, default=35)
    parser.add_argument("--cycles", type=int, default=30)
    parser.add_argument("--stock", type=int, default=1000)
    parser.add_argument("--repetitions", type=int, default=ROUNDS)
    parser.add_argument("--concurrency", type=int, nargs="+", default=[1, 5, 10])
    parser.add_argument("--book-ids", type=int, nargs="+", default=[2, 3, 5])
    parser.add_argument("--seed", type=int, default=381)
    parser.add_argument("--timeout", type=float, default=35)
    parser.add_argument("--images-project", help="Reuse the five images from a verified isolated deployment")
    result = parser.parse_args()
    values = [result.warmup, result.lookups, result.purchases, result.mixed, result.cycles, result.repetitions,
              result.timeout, *result.concurrency]
    if min(values) <= 0 or not set(result.book_ids) <= set(range(1, 8)):
        parser.error("positive counts, timeouts and book IDs 1 through 7 are required")
    if result.stock <= result.purchases + result.warmup + result.mixed // 5 + result.warmup // 5 + result.cycles + 5:
        parser.error("stock must cover the maximum possible number of warm-up and measured purchases per book")
    return result


def main(config):
    config.output.mkdir(parents=True, exist_ok=False)
    dataset = Dataset(config.output)
    images = config.images_project or "bazar-p8-benchmark-images-" + uuid4().hex[:8]
    os.environ["INTERNAL_SERVICE_TOKEN"] = secrets.token_hex(32)
    if config.images_project is None:
        for service in SERVICES:
            compose(images, "build", service)
    image_ids = {service: context_output("docker", "image", "inspect", "--format", "{{.Id}}",
                                         f"{images}-{service}") for service in SERVICES}
    environment = dict(os=platform.platform(), python=platform.python_version(),
                       docker=context_output("docker", "info", "--format", "{{.ServerVersion}} {{.NCPU}} {{.MemTotal}}"),
                       compose=context_output("docker", "compose", "version"),
                       java=context_output("java", "--version").splitlines()[0],
                       maven=context_output("mvn.cmd" if os.name == "nt" else "mvn", "-v").splitlines()[0],
                       revision=context_output("git", "rev-parse", "HEAD"), images=images, runtimeImages=image_ids,
                       settings={key: value for key, value in vars(config).items() if key != "output"},
                       replication=True, cacheConsistency=True, topology=list(SERVICES))
    record_json(config.output / "environment.json", environment)
    for repetition in range(1, config.repetitions + 1):
        modes = ("on", "off") if repetition % 2 else ("off", "on")
        for mode in modes:
            if config.cache_mode not in ("both", mode):
                continue
            with deployment(images, mode, repetition) as (project, port):
                Experiment(dataset, config, project, port, mode, repetition).run()


if __name__ == "__main__":
    main(options())
