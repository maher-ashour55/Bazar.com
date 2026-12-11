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
        self.stock = {2: 30, 3: 30, 4: 1, 5: 0, 6: 3}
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


def start(jar, directory, id_, port, remote, primary, catalog):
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


def rows(database):
    with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)) as connection:
        return connection.execute("""
            SELECT operation_id, order_id, book_id, title, purchased_at
            FROM order_operations WHERE state IN ('SUCCEEDED', 'APPLIED') ORDER BY operation_id
            """).fetchall()


def run(jar):
    directory = Path(tempfile.mkdtemp(prefix="bazar-two-order-"))
    print(f"Fixture directory: {directory}", flush=True)
    primary, secondary = allocate_ports()
    catalog = CatalogFixture()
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

    try:
        peer = start(jar, directory, "order-2", secondary, primary, primary, catalog.port)
        wait_for(peer, secondary, "/internal/health/live")
        coordinator = start(jar, directory, "order-1", primary, secondary, primary, catalog.port)
        wait_for(coordinator, primary, "/internal/health/ready")
        wait_for(peer, secondary, "/internal/health/ready")
        first_key = uuid4()
        assert purchase(primary, 2, first_key)[0] == 200
        assert purchase(secondary, 3)[0] == 200
        with ThreadPoolExecutor(max_workers=8) as pool:
            stress = [pool.submit(purchase, primary if i % 2 == 0 else secondary, 2 + i % 2)
                      for i in range(8)]
            assert all(future.result()[0] == 200 for future in stress)
            last_copy = [pool.submit(purchase, port, 4) for port in (primary, secondary)]
            assert sorted(future.result()[0] for future in last_copy) == [200, 409]
        assert catalog.stock[4] == 0
        assert purchase(secondary, 2, first_key)[0] == 200
        assert purchase(primary, 3, first_key)[0] == 409
        assert purchase(primary, 5)[0] == 409

        # A stopped peer cannot ACK. Restart only this fixture's process and replay the same purchase key.
        stop(peer)
        pending_key = uuid4()
        pending_status, pending_body = purchase(primary, 6, pending_key)
        assert pending_status in (503, 504) and pending_body["code"] == "WRITE_PENDING"
        peer = start(jar, directory, "order-2", secondary, primary, primary, catalog.port)
        wait_for(peer, secondary, "/internal/health/ready")
        assert purchase(secondary, 6, pending_key)[0] == 200
        one = rows(directory / "order-1.db")
        two = rows(directory / "order-2.db")
        duplicates = len(one) - len({row[1] for row in one}) + len(two) - len({row[1] for row in two})
        report = {
            "client_requests": len(outcomes),
            "distinct_operation_ids": len(keys),
            "successful_responses": outcomes.count(200),
            "rejected_responses": outcomes.count(409),
            "pending_responses": sum(status in (503, 504) for status in outcomes),
            "catalog_decrement_requests": catalog.requests,
            "confirmed_catalog_decrements": catalog.confirmed,
            "coordinator_records": len(one),
            "peer_records": len(two),
            "duplicate_order_uuids": duplicates,
            "logical_records_match": one == two,
        }
        print(json.dumps(report, indent=2), flush=True)
        assert Counter(outcomes)[200] == 13 and Counter(outcomes)[409] == 3
        assert len(keys) == 14 and len(outcomes) == 17
        assert len(one) == len(two) == catalog.confirmed == 12
        assert one == two and duplicates == 0 and catalog.requests == 13
    finally:
        stop(coordinator)
        stop(peer)
        catalog.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    run(parser.parse_args().jar.resolve(strict=True))
