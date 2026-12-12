"""Verify selected Lab 2 failure boundaries with five disposable JVMs and loopback proxies."""

import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import socket
import sqlite3
import subprocess
import tempfile
from threading import Barrier, Event, Thread
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
from uuid import uuid4


TOKEN_HEADER = "X-Internal-Service-Token"
KEY_HEADER = "Idempotency-Key"
LIVE = "/internal/health/live"
READY = "/internal/health/ready"
WRITE_AVAILABLE = "/internal/health/write-availability"


def origin(port):
    return f"http://127.0.0.1:{port}"


def request(port, path, method="GET", data=None, headers=None, timeout=12):
    headers = dict(headers or {})
    payload = None
    if data is not None:
        payload = json.dumps(data).encode()
        headers["Content-Type"] = "application/json"
    try:
        response = urlopen(Request(origin(port) + path, payload, headers, method=method), timeout=timeout)
    except HTTPError as error:
        response = error
    with response:
        return response.status, json.load(response)


def ports(count):
    with ExitStack() as stack:
        listeners = [stack.enter_context(socket.socket()) for _ in range(count)]
        for listener in listeners:
            listener.bind(("127.0.0.1", 0))
        return [listener.getsockname()[1] for listener in listeners]


class Proxy:
    def __init__(self, target, observe):
        class Handler(BaseHTTPRequestHandler):
            def handle_request(self):
                method, path = self.command, self.path
                headers = {name: self.headers[name] for name in (TOKEN_HEADER, KEY_HEADER, "Content-Type")
                           if name in self.headers}
                body = self.read_body() or None
                action = observe(path, headers)
                if action == "unavailable":
                    self.reply(503, b'{"error":"Fixture peer is unavailable"}')
                    return
                try:
                    result = urlopen(Request(origin(target) + path, body, headers, method=method), timeout=8)
                except HTTPError as error:
                    result = error
                except (URLError, TimeoutError, OSError):
                    self.reply(503, b'{"error":"Fixture target is unavailable"}')
                    return
                with result:
                    status, payload = result.status, result.read()
                if action == "lose" and status == 200:
                    self.close_connection = True
                    return
                if callable(action):
                    action()
                self.reply(status, payload)

            do_GET = do_POST = do_PUT = handle_request

            def read_body(self):
                if self.headers.get("Transfer-Encoding", "").lower() != "chunked":
                    return self.rfile.read(int(self.headers.get("Content-Length", 0)))
                chunks = []
                while True:
                    length = int(self.rfile.readline().split(b";", 1)[0], 16)
                    if length == 0:
                        while self.rfile.readline() not in (b"\r\n", b""):
                            pass
                        return b"".join(chunks)
                    chunks.append(self.rfile.read(length))
                    self.rfile.read(2)

            def reply(self, status, payload):
                try:
                    self.send_response(status)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                    pass

            def log_message(self, *_args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.server.server_port
        self.thread = Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=5)


def stop(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=7)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=7)


def await_status(process, port, path, status=200):
    deadline = time.monotonic() + 25
    while time.monotonic() < deadline:
        assert process.poll() is None, f"JVM {process.pid} exited while waiting for {path}"
        try:
            result, _ = request(port, path, timeout=5)
            if result == status:
                return
        except (OSError, URLError, TimeoutError):
            pass
        time.sleep(0.1)
    raise AssertionError(f"Port {port} did not return {status} for {path}")


def run(frontend, catalog, order, cache):
    folder = Path(tempfile.mkdtemp(prefix="bazar-hardening-jvms-"))
    print(f"Fixture logs and SQLite files: {folder}", flush=True)
    front, c1, c2, o1, o2, invalid = ports(6)
    token = secrets.token_hex(32)
    auth = {TOKEN_HEADER: token}
    compromised = secrets.token_hex(32)
    lose_key = str(uuid4())
    lose_next = Event()
    block_catalog_peer = Event()
    hold_key = str(uuid4())
    lose_apply_key = str(uuid4())
    old_info_captured = Event()
    release_old_info = Event()
    slow_info_captured = Event()
    release_slow_info = Event()
    read_unavailable = Event()
    lose_apply_ack = Event()
    completion_applied = Event()
    release_ack = Event()
    last_copy_lookups = Barrier(2, timeout=5)
    children = {}

    def after_decrement(path, headers):
        if path == "/api/catalog/info/4":
            return last_copy_lookups.wait
        if path == "/api/catalog/decrement/2" and headers.get(KEY_HEADER) == lose_key and lose_next.is_set():
            lose_next.clear()
            return "lose"
        return None

    def catalog_peer_fault(path, headers):
        if path == f"/internal/catalog/operations/{lose_apply_key}" and lose_apply_ack.is_set():
            lose_apply_ack.clear()
            return "lose"
        return "unavailable" if block_catalog_peer.is_set() and path.startswith("/internal/catalog/operations/") else None

    def frontend_read_fault(path, _headers):
        if path == "/api/catalog/info/7" and not slow_info_captured.is_set():
            def hold_slow_response():
                slow_info_captured.set()
                assert release_slow_info.wait(9), "Timed-out read was not released"
            return hold_slow_response
        if path == "/api/catalog/info/7" and read_unavailable.is_set():
            return "unavailable"
        if path == "/api/catalog/info/1" and not old_info_captured.is_set():
            def hold_response():
                old_info_captured.set()
                assert release_old_info.wait(5), "Old read response was not released"
            return hold_response
        return None

    def frontend_fault(path, headers):
        def hold_completion():
            completion_applied.set()
            assert release_ack.wait(4), "Completion acknowledgement was not released"

        if path == "/internal/cache/complete/5" and headers.get(KEY_HEADER) == hold_key:
            return hold_completion
        return None

    def launch(name, jar, port, settings, credential=token):
        env = dict(os.environ)
        env["INTERNAL_SERVICE_TOKEN"] = credential
        with (folder / f"{name}.log").open("ab") as log:
            process = subprocess.Popen(
                ["java", "-jar", str(jar), "--server.address=127.0.0.1", f"--server.port={port}",
                 f"--spring.datasource.url=jdbc:sqlite:{folder / (name + '.db')}", *settings],
                cwd=folder, env=env, stdout=log, stderr=subprocess.STDOUT,
                creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0)
        children[name] = process
        return process

    def sql(name, query, args=()):
        with closing(sqlite3.connect((folder / (name + ".db")).as_uri() + "?mode=ro", uri=True)) as db:
            return db.execute(query, args).fetchall()

    def book(name, book_id):
        return sql(name, """
            SELECT b.quantity, b.price, COALESCE(v.version, 0) FROM books b
            LEFT JOIN catalog_versions v ON v.book_id=b.id WHERE b.id=?
        """, (book_id,))[0]

    def order_records(name):
        return sql(name, """
            SELECT operation_id, order_id, book_id, title, purchased_at FROM order_operations
            WHERE state IN ('SUCCEEDED', 'APPLIED') ORDER BY operation_id
        """)

    def check_operation(key, book_id, pending_version):
        assert book("catalog-1", book_id) == book("catalog-2", book_id)
        assert book("catalog-1", book_id)[2] == pending_version
        assert sql("catalog-1", "SELECT phase,version FROM catalog_writes WHERE operation_id=?", (key,)) == [
            ("DONE", pending_version)]
        assert sql("catalog-2", "SELECT version FROM catalog_applies WHERE operation_id=?", (key,)) == [
            (pending_version,)]

    def call_purchase(port, book_id, key, through_frontend=False):
        prefix = "" if through_frontend else "/api/order"
        return request(port, f"{prefix}/purchase/{book_id}", "POST", headers={KEY_HEADER: key})

    def rejected(port, path, method, data, headers):
        status, message = request(port, path, method, data, headers)
        assert status == 403 and message == {"error": "Internal service authentication required"}

    with ExitStack() as cleanup:
        route_catalog = Proxy(c1, after_decrement)
        cleanup.callback(route_catalog.close)
        route_peer = Proxy(c2, catalog_peer_fault)
        cleanup.callback(route_peer.close)
        route_frontend = Proxy(front, frontend_fault)
        cleanup.callback(route_frontend.close)
        frontend_reads = [Proxy(port, frontend_read_fault) for port in (c1, c2)]
        for proxy in frontend_reads:
            cleanup.callback(proxy.close)
        cleanup.callback(lambda: [stop(process) for process in children.values()])
        cleanup.callback(release_old_info.set)
        cleanup.callback(release_slow_info.set)
        cleanup.callback(release_ack.set)
        catalog1 = [f"--COORDINATOR_BASE_URL={origin(c1)}",
                    f"--PEER_BASE_URL={origin(route_peer.port)}",
                    f"--FRONTEND_BASE_URL={origin(route_frontend.port)}",
                    "--CATALOG_RECOVERY_DELAY_MS=60000"]
        catalog2 = ["--catalog.replica-id=catalog-2", f"--COORDINATOR_BASE_URL={origin(c1)}",
                    f"--PEER_BASE_URL={origin(c1)}"]
        def order_args(name, peer):
            return [f"--order.replica-id={name}", "--order.replication.enabled=true",
                    "--order.catalog-idempotent-retry-enabled=true", f"--order.coordinator-base-url={origin(o1)}",
                    f"--order.peer-base-url={origin(peer)}",
                    f"--catalog.coordinator-base-url={origin(route_catalog.port)}"]

        frontend_args = ["--cache.consistency-enabled=true", f"--cache.enabled={str(cache).lower()}",
                         f"--catalog.coordinator-base-url={origin(c1)}",
                         "--catalog.replica-urls=" + ",".join(origin(proxy.port) for proxy in frontend_reads),
                         f"--order.replica-urls={origin(o1)},{origin(o2)}"]
        await_status(launch("catalog-1", catalog, c1, catalog1), c1, READY)
        await_status(launch("catalog-2", catalog, c2, catalog2), c2, READY)
        await_status(launch("order-1", order, o1, order_args("order-1", o2)), o1, READY)
        await_status(launch("order-2", order, o2, order_args("order-2", o1)), o2, READY)
        assert request(c1, WRITE_AVAILABLE)[0] == 503
        await_status(launch("frontend", frontend, front, frontend_args), front, READY)
        for port in (c1, c2, o1, o2):
            assert request(port, WRITE_AVAILABLE)[0] == 200, f"Dependencies unavailable on port {port}"

        for name, jar, options in (("frontend", frontend, frontend_args), ("catalog", catalog, catalog1),
                                   ("order", order, order_args("order-1", o2))):
            fixture = f"missing-token-{name}"
            missing = launch(fixture, jar, invalid, options, "")
            assert missing.wait(timeout=15) != 0
            assert "INTERNAL_SERVICE_TOKEN is required" in (folder / f"{fixture}.log").read_text(encoding="utf-8")
        session_path = "/internal/catalog/cache-session"
        epoch = request(c1, session_path, headers=auth)[1]["epoch"]
        fake_key = str(uuid4())
        fake_epoch = {KEY_HEADER: fake_key}
        fake_inv = {"operationId": fake_key, "epoch": epoch, "baseVersion": 0}
        fake_done = {"operationId": fake_key, "epoch": epoch, "outcome": "COMMITTED", "version": 1}
        snapshot = {"bookId": 2, "baseVersion": 0, "version": 1, "price": 1, "quantity": 1}
        fake_order = {"orderId": str(uuid4()), "bookId": 2, "title": "Fixture",
                      "purchasedAt": "2026-12-12T00:00:00Z"}
        assert request(front, "/info/2")[1]["quantity"] == 5
        for credentials in ({}, {TOKEN_HEADER: compromised}):
            headers = {**fake_epoch, **credentials}
            rejected(front, "/internal/cache/invalidate/2", "POST", fake_inv, headers)
            rejected(front, "/internal/cache/complete/2", "POST", fake_done, headers)
            rejected(c1, session_path, "POST", {"expectedEpoch": epoch, "epoch": str(uuid4())}, headers)
            rejected(c1, "/internal/catalog/books/2/read-state", "GET", None, headers)
            rejected(c2, f"/internal/catalog/operations/{fake_key}", "PUT", snapshot, headers)
            rejected(o2, f"/internal/order/operations/{fake_key}", "PUT", fake_order, headers)
            rejected(c2, "/api/catalog/decrement/2", "POST", None, {**headers, "X-Catalog-Forwarded": "true"})
            rejected(o2, "/api/order/purchase/2", "POST", None, {**headers, "X-Order-Forwarded": "true"})
        period = "/internal/cache/invalidate/2;fixture=1"
        rejected(front, period, "POST", fake_inv, fake_epoch)
        for path, data in (("/internal/cache/invalidate/2", {}), ("/internal/cache/complete/2", {})):
            assert request(front, path, "POST", data, {**auth, **fake_epoch})[0] == 400
        assert request(c2, f"/internal/catalog/operations/{fake_key}", "PUT", {}, {**auth, **fake_epoch})[0] == 400
        assert request(o2, f"/internal/order/operations/{fake_key}", "PUT", {}, {**auth, **fake_epoch})[0] == 400
        assert request(c1, session_path, headers=auth)[1]["epoch"] == epoch
        assert sql("catalog-2", "SELECT COUNT(*) FROM catalog_applies") == [(0,)]
        assert sql("order-2", "SELECT COUNT(*) FROM order_operations") == [(0,)]
        assert request(front, "/info/2")[1]["quantity"] == 5
        assert request(front, "/search/distributed%20systems")[0] == 200
        print("PASS E: startup, authentication, rejected mutations, public search/info", flush=True)

        lose_next.set()
        first_status, first_body = call_purchase(front, 2, lose_key, True)
        assert first_status in (503, 504) and first_body["operationId"] == lose_key, (first_status, first_body)
        assert not lose_next.is_set()
        check_operation(lose_key, 2, 1)
        assert order_records("order-1") == order_records("order-2") == []
        assert call_purchase(front, 2, lose_key, True)[0] == 200
        assert len(order_records("order-1")) == 1
        assert order_records("order-1") == order_records("order-2")
        assert book("catalog-1", 2)[0] == 4
        print("PASS A: lost committed Catalog reply, one decrement and one order per replica", flush=True)

        write_key = str(uuid4())
        assert request(front, "/info/3")[1]["quantity"] == 7
        block_catalog_peer.set()
        pending_status, pending_body = request(c1, "/api/catalog/update/3", "PUT", {"quantity": 9}, {KEY_HEADER: write_key})
        assert pending_status == 503 and pending_body["code"] == "WRITE_PENDING"
        assert book("catalog-1", 3)[0] == 9 and book("catalog-2", 3)[0] == 7
        assert request(front, "/info/3") == (503, {"error": "Book information is temporarily unavailable"})
        stop(children["frontend"])
        await_status(launch("frontend", frontend, front, frontend_args), front, READY)
        assert request(c1, session_path, headers=auth)[1]["epoch"] != epoch
        delayed = {"operationId": write_key, "epoch": epoch, "outcome": "COMMITTED", "version": 1}
        assert request(front, "/internal/cache/complete/3", "POST", delayed, {**auth, KEY_HEADER: write_key})[0] == 409
        assert request(front, "/info/3") == (503, {"error": "Book information is temporarily unavailable"})
        block_catalog_peer.clear()
        assert request(c1, "/api/catalog/update/3", "PUT", {"quantity": 9}, {KEY_HEADER: write_key})[0] == 200
        assert request(front, "/info/3")[1]["quantity"] == 9
        check_operation(write_key, 3, 1)
        print("PASS B: Frontend restart restores pending Catalog fence", flush=True)

        assert request(c2, "/api/catalog/update/4", "PUT", {"quantity": 1})[0] == 200
        last_keys = [str(uuid4()), str(uuid4())]
        with ThreadPoolExecutor(max_workers=2) as workers:
            results = list(workers.map(lambda args: call_purchase(args[0], 4, args[1]), zip((o1, o2), last_keys)))
        assert Counter(status for status, _ in results) == Counter({200: 1, 409: 1}), results
        last_winner = last_keys[[status for status, _ in results].index(200)]
        check_operation(last_winner, 4, 2)
        assert book("catalog-1", 4)[0] == 0
        assert len(order_records("order-1")) == 2
        assert order_records("order-1") == order_records("order-2")
        print("PASS C: last copy through both Order replicas, 200/409", flush=True)

        failed_peer_key = str(uuid4())
        stop(children["order-2"])
        assert request(o1, READY)[0] == 200
        assert request(o1, WRITE_AVAILABLE)[0] == 503
        pending_status, pending_body = call_purchase(o1, 6, failed_peer_key)
        assert pending_status in (503, 504) and pending_body["operationId"] == failed_peer_key
        assert sql("order-1", "SELECT state FROM order_operations WHERE operation_id=?", (failed_peer_key,)) == [
            ("LOCAL_SAVED",)]
        check_operation(failed_peer_key, 6, 1)
        await_status(launch("order-2", order, o2, order_args("order-2", o1)), o2, READY)
        assert request(o1, WRITE_AVAILABLE)[0] == 200
        assert call_purchase(o2, 6, failed_peer_key)[0] == 200
        assert book("catalog-1", 6)[0] == 6
        assert len(order_records("order-1")) == 3
        assert order_records("order-1") == order_records("order-2")
        print("PASS D: Order peer failure and keyed recovery", flush=True)

        assert request(front, "/info/5")[1]["quantity"] == 6
        with ThreadPoolExecutor(max_workers=1) as pool:
            update = pool.submit(request, c1, "/api/catalog/update/5", "PUT", {"quantity": 11},
                                 {KEY_HEADER: hold_key})
            try:
                assert completion_applied.wait(5)
                assert request(front, "/info/5")[0] == 503
            finally:
                release_ack.set()
            assert update.result(timeout=6)[0] == 200
        assert request(front, "/info/5")[1]["quantity"] == 11
        check_operation(hold_key, 5, 1)
        print("PASS D06: release-before-DONE returns 503 then fresh info", flush=True)

        read_update = str(uuid4())
        with ThreadPoolExecutor(max_workers=1) as worker:
            old = worker.submit(request, front, "/info/1")
            try:
                assert old_info_captured.wait(5)
                assert request(c1, "/api/catalog/update/1", "PUT", {"quantity": 12},
                               {KEY_HEADER: read_update})[0] == 200
            finally:
                release_old_info.set()
            assert old.result(timeout=6) == (503, {"error": "Book information changed during lookup"})
        assert request(front, "/info/1")[1]["quantity"] == 12
        check_operation(read_update, 1, 1)
        print("PASS stale in-flight lookup after invalidation was discarded", flush=True)

        lose_apply_ack.set()
        pending_status, pending_message = request(c1, "/api/catalog/decrement/1", "POST",
                                                  headers={KEY_HEADER: lose_apply_key})
        assert pending_status in (503, 504) and pending_message["operationId"] == lose_apply_key
        assert book("catalog-1", 1) == book("catalog-2", 1)
        assert sql("catalog-1", "SELECT phase FROM catalog_writes WHERE operation_id=?", (lose_apply_key,)) == [
            ("APPLIED",)]
        stop(children["catalog-1"])
        await_status(launch("catalog-1", catalog, c1, catalog1), c1, READY)
        assert request(front, "/info/1")[0] == 503
        assert request(c1, "/api/catalog/decrement/1", "POST", headers={KEY_HEADER: lose_apply_key})[0] == 200
        check_operation(lose_apply_key, 1, 2)
        assert request(front, "/info/1")[1]["quantity"] == 11
        print("PASS lost durable Catalog apply ACK, coordinator restart and same-key recovery", flush=True)

        with ThreadPoolExecutor(max_workers=1) as worker:
            timed = worker.submit(request, front, "/info/7")
            try:
                assert slow_info_captured.wait(5)
                assert timed.result(timeout=7) == (504, {"error": "Backend request timed out"})
            finally:
                release_slow_info.set()
        read_unavailable.set()
        assert request(front, "/info/7")[0] == 503
        read_unavailable.clear()
        assert request(front, "/info/7")[1]["quantity"] == 8
        print("PASS public timeout 504 and unavailable dependency 503 without caching errors", flush=True)

        for name in ("catalog-1", "catalog-2", "order-1", "order-2"):
            assert sql(name, "PRAGMA integrity_check") == [("ok",)]
        for book_id in range(1, 8):
            assert book("catalog-1", book_id) == book("catalog-2", book_id)
            assert book("catalog-1", book_id)[0] >= 0
        logical = order_records("order-1")
        assert logical == order_records("order-2") and len({row[1] for row in logical}) == 3
        for name in ("order-1", "order-2"):
            assert Counter(sql(name, "SELECT book_id,title,purchased_at FROM orders")) == Counter(row[2:] for row in logical)
    for path in folder.glob("*.log"):
        log = path.read_text(encoding="utf-8", errors="replace")
        assert token not in log and compromised not in log, "Fixture credentials leaked into logs"
    print(f"PASS integrity, exact logical records, and log redaction (cache={cache})", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("frontend", type=Path)
    parser.add_argument("catalog", type=Path)
    parser.add_argument("order", type=Path)
    parser.add_argument("--cache-disabled", action="store_true")
    args = parser.parse_args()
    run(*(jar.resolve(strict=True) for jar in (args.frontend, args.catalog, args.order)),
        cache=not args.cache_disabled)
