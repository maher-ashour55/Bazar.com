"""Verify the packaged Order jar in two disposable JVMs, with an atomic Catalog stub."""

from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import argparse
import json
import os
from pathlib import Path
import socket
import sqlite3
import subprocess
import tempfile
from threading import Barrier, Lock, Thread
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
from uuid import uuid4


def origin(port):
    return f"http://127.0.0.1:{port}"


def request(port, method, path, key=None):
    headers = {"Idempotency-Key": str(key)} if key is not None else {}
    try:
        with urlopen(Request(origin(port) + path, method=method, headers=headers), timeout=10) as response:
            return response.status, json.load(response)
    except HTTPError as response:
        with response:
            return response.code, json.load(response)


class CatalogFixture:
    def __init__(self):
        self.stock = {2: 60, 3: 60, 4: 1, 5: 0, 6: 3}
        self.requests = 0
        self.confirmed = 0
        self.keys = {}
        self.lock = Lock()
        self.last_copy = Barrier(2, timeout=5)
        fixture = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                book = int(self.path.rsplit("/", 1)[1])
                with fixture.lock:
                    quantity = fixture.stock[book]
                if book == 4:
                    fixture.last_copy.wait()
                self.reply(200, fixture.book(book, quantity))

            def do_POST(self):
                book = int(self.path.rsplit("/", 1)[1])
                key = self.headers["Idempotency-Key"]
                if not key:
                    self.reply(400, {"error": "Missing operation identity"})
                    return
                with fixture.lock:
                    fixture.requests += 1
                    if key not in fixture.keys:
                        quantity = fixture.stock[book]
                        fixture.keys[key] = quantity - 1
                        if quantity > 0:
                            fixture.stock[book] -= 1
                            fixture.confirmed += 1
                    remaining = fixture.keys[key]
                if remaining < 0:
                    self.reply(409, {"error": "Item out of stock"})
                else:
                    self.reply(200, fixture.book(book, remaining))

            def reply(self, status, message):
                payload = json.dumps(message).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

            def log_message(self, *_args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.server.server_port
        self.thread = Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    @staticmethod
    def book(book, quantity):
        return {"title": f"Book {book}", "quantity": quantity, "price": 40}

    def close(self):
        self.server.shutdown()
        self.thread.join(timeout=5)
        self.server.server_close()


def allocate_ports():
    with socket.socket() as first, socket.socket() as second:
        first.bind(("127.0.0.1", 0))
        second.bind(("127.0.0.1", 0))
        return first.getsockname()[1], second.getsockname()[1]


def start(jar, directory, id_, port, remote, primary, catalog, token):
    log = directory / f"{id_}.log"
    with log.open("ab") as output:
        process = subprocess.Popen(
            ["java", "-jar", str(jar), "--server.address=127.0.0.1", f"--server.port={port}",
             f"--spring.datasource.url=jdbc:sqlite:{directory / (id_ + '.db')}",
             "--order.replication.enabled=true", "--order.catalog-idempotent-retry-enabled=false",
             f"--order.replica-id={id_}", f"--order.coordinator-base-url={origin(primary)}",
             f"--order.peer-base-url={origin(remote)}", f"--catalog.coordinator-base-url={origin(catalog)}",
             "--HTTP_ORDER_WRITE_TIMEOUT_MS=8000"],
            cwd=directory, stdout=output, stderr=subprocess.STDOUT,
            env={**os.environ, "INTERNAL_SERVICE_TOKEN": token},
            creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0,
        )
    return process


def wait_for(process, port, path):
    deadline = time.monotonic() + 25
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f"Order process {process.pid} exited before {path}")
        try:
            if request(port, "GET", path)[0] == 200:
                return
        except URLError:
            pass
        time.sleep(0.1)
    raise TimeoutError(f"Order process {process.pid} did not answer {path}")


def stop(process):
    if process is not None and process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=8)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=8)


def rows(database, successful_state):
    with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)) as connection:
        assert connection.execute("PRAGMA integrity_check").fetchall() == [("ok",)]
        logical = connection.execute("""
            SELECT operation_id, order_id, book_id, title, purchased_at
            FROM order_operations WHERE state = ? ORDER BY operation_id
            """, (successful_state,)).fetchall()
        physical = connection.execute("SELECT book_id, title, purchased_at FROM orders").fetchall()
        assert Counter(physical) == Counter(row[2:] for row in logical)
        assert len({row[0] for row in logical}) == len(logical)
        assert len({row[1] for row in logical}) == len(logical)
        assert all(row[3] and row[4] for row in logical)
        return logical


def run(jar):
    directory = Path(tempfile.mkdtemp(prefix="bazar-two-order-"))
    print(f"Fixture directory: {directory}", flush=True)
    primary, secondary = allocate_ports()
    catalog = CatalogFixture()
    token = str(uuid4())
    coordinator = peer = None
    outcomes = []
    keys = set()
    result_lock = Lock()

    def purchase(port, book, key=None):
        key = key or uuid4()
        status, body = request(port, "POST", f"/api/order/purchase/{book}", key)
        with result_lock:
            outcomes.append(status)
            keys.add(key)
        return status, body

    def compare(phase):
        one = rows(directory / "order-1.db", "SUCCEEDED")
        two = rows(directory / "order-2.db", "APPLIED")
        assert one == two
        assert coordinator.poll() is None and peer.poll() is None
        print(json.dumps({
            "phase": phase,
            "client_requests": len(outcomes),
            "distinct_operation_ids": len(keys),
            "successful_responses": outcomes.count(200),
            "rejected_responses": outcomes.count(409),
            "pending_responses": sum(status in (503, 504) for status in outcomes),
            "catalog_decrement_requests": catalog.requests,
            "confirmed_catalog_decrements": catalog.confirmed,
            "coordinator_records": len(one),
            "peer_records": len(two),
            "duplicate_order_uuids": 0,
            "logical_records_match": True,
            "sqlite_integrity": "ok/ok",
            "catalog_stock": catalog.stock,
        }, indent=2), flush=True)
        return len(one)

    try:
        peer = start(jar, directory, "order-2", secondary, primary, primary, catalog.port, token)
        wait_for(peer, secondary, "/internal/health/live")
        assert request(secondary, "GET", "/internal/health/ready")[0] == 503
        coordinator = start(jar, directory, "order-1", primary, secondary, primary, catalog.port, token)
        wait_for(coordinator, primary, "/internal/health/ready")
        wait_for(peer, secondary, "/internal/health/ready")
        with ThreadPoolExecutor(max_workers=8) as pool:
            stress = [pool.submit(purchase, primary if i % 2 == 0 else secondary, 2 + i % 2)
                      for i in range(50)]
            assert all(status == 200 for status, _ in [future.result() for future in stress])
        assert len(keys) == len(outcomes) == catalog.requests == catalog.confirmed == 50
        assert catalog.stock == {2: 35, 3: 35, 4: 1, 5: 0, 6: 3}
        assert compare("healthy_concurrent") == 50

        first_key = uuid4()
        first = purchase(primary, 2, first_key)
        assert first[0] == 200
        assert purchase(secondary, 3)[0] == 200
        with ThreadPoolExecutor(max_workers=8) as pool:
            last_copy = [pool.submit(purchase, port, 4) for port in (primary, secondary)]
            assert sorted(future.result()[0] for future in last_copy) == [200, 409]
            duplicates = [pool.submit(purchase, port, 2, first_key)
                          for port in (primary, secondary) * 2]
            replay_responses = [future.result() for future in duplicates]
        replay_pending = 0
        for response in replay_responses:
            if response != first:
                status, body = response
                assert status == 503 and body["code"] == "WRITE_PENDING" and body["operationId"] == str(first_key)
                replay_pending += 1
        assert purchase(secondary, 2, first_key) == first
        assert catalog.stock[4] == 0
        assert purchase(primary, 3, first_key)[0] == 409
        assert purchase(primary, 5)[0] == 409

        # Restart both fixture processes on their original databases while peer apply is pending.
        stop(peer)
        pending_key = uuid4()
        pending_status, pending_body = purchase(primary, 6, pending_key)
        assert pending_status in (503, 504) and pending_body["code"] == "WRITE_PENDING"
        assert request(primary, "GET", "/internal/health/live")[0] == 200
        assert request(primary, "GET", "/internal/health/ready")[0] == 200
        stop(coordinator)
        peer = start(jar, directory, "order-2", secondary, primary, primary, catalog.port, token)
        wait_for(peer, secondary, "/internal/health/live")
        assert request(secondary, "GET", "/internal/health/ready")[0] == 503
        coordinator = start(jar, directory, "order-1", primary, secondary, primary, catalog.port, token)
        wait_for(coordinator, primary, "/internal/health/ready")
        wait_for(peer, secondary, "/internal/health/ready")
        assert purchase(secondary, 6, pending_key)[0] == 200
        assert compare("including_replay_race_and_restarts") == catalog.confirmed == 54
        assert Counter(outcomes)[200] == 59 - replay_pending and Counter(outcomes)[409] == 3
        assert sum(status in (503, 504) for status in outcomes) == 1 + replay_pending
        assert len(keys) == 56 and len(outcomes) == 63 and catalog.requests == 55
        assert catalog.stock == {2: 34, 3: 34, 4: 0, 5: 0, 6: 2}
    finally:
        stop(coordinator)
        stop(peer)
        catalog.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    run(parser.parse_args().jar.resolve(strict=True))
