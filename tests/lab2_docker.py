"""HTTP and read-only SQLite helpers for isolated Bazar Compose projects."""

from collections import Counter
from contextlib import closing
import http.client
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import tempfile
from urllib.parse import urlsplit

SERVICES = ("frontend-service", "catalog-1", "catalog-2", "order-1", "order-2")
TOKEN_HEADER = "X-Internal-Service-Token"


def compose(project, *args, **kwargs):
    return subprocess.run(["docker", "compose", "-p", project, *args],
                          capture_output=True, text=True, encoding="utf-8", errors="replace",
                          check=True, timeout=240, **kwargs).stdout


def request(base, path, method="GET", data=None, headers=None, timeout=35):
    address = urlsplit(base)
    if address.scheme not in ("http", "https") or not address.hostname:
        raise ValueError("Expected an HTTP(S) Frontend origin")
    client = http.client.HTTPSConnection if address.scheme == "https" else http.client.HTTPConnection
    with closing(client(address.hostname, address.port, timeout=timeout)) as connection:
        headers = dict(headers or {})
        payload = None
        if data is not None:
            headers["Content-Type"] = "application/json"
            payload = json.dumps(data)
        connection.request(method, path, payload, headers)
        response = connection.getresponse()
        body = response.read()
        try:
            value = json.loads(body) if body else None
        except ValueError:
            value = None
        return response.status, value, dict(response.getheaders())


def internal(project, target, path, method="GET", data=None, headers=None):
    # Keep credentials out of process arguments and Compose evidence.
    port = 8081 if target.startswith("catalog-") else 8082 if target.startswith("order-") else 8083
    options = ["silent", "show-error", "max-time = 30", f'request = "{method}"',
               f'url = "http://{target}:{port}{path}"',
               'write-out = "\\n%{http_code} %{time_total}"']
    headers = dict(headers or {})
    if data is not None:
        headers["Content-Type"] = "application/json"
        options.append("data-binary = " + json.dumps(json.dumps(data)))
    for name, value in headers.items():
        options.append("header = " + json.dumps(f"{name}: {value}"))
    output = compose(project, "exec", "-T", "frontend-service", "curl", "--config", "-",
                     input="\n".join(options) + "\n")
    body, _, result = output.rstrip("\n").rpartition("\n")
    status, seconds = result.split()
    return int(status), json.loads(body) if body else None, float(seconds) * 1000


def snapshot(project):
    """Copy quiescent fixture databases, then compare logical rows and integrity."""
    with tempfile.TemporaryDirectory(prefix="bazar-p8-sqlite-") as scratch:
        for service in SERVICES[1:]:
            name = "catalog.db" if service.startswith("catalog-") else "orders.db"
            compose(project, "cp", f"{service}:/app/data/{name}", str(Path(scratch) / f"{service}.db"))

        def rows(service, query):
            name = Path(scratch) / f"{service}.db"
            with closing(sqlite3.connect(name.resolve().as_uri() + "?mode=ro", uri=True)) as database:
                return database.execute(query).fetchall()

        integrity = {service: rows(service, "PRAGMA integrity_check")[0][0] for service in SERVICES[1:]}
        assert set(integrity.values()) == {"ok"}, integrity
        books = [rows(service, """
            SELECT b.id,b.title,b.topic,b.quantity,b.price,COALESCE(v.version,0)
            FROM books b LEFT JOIN catalog_versions v ON b.id=v.book_id ORDER BY b.id
        """) for service in ("catalog-1", "catalog-2")]
        assert books[0] == books[1] and [row[0] for row in books[0]] == list(range(1, 8)), books
        assert all(row[3] >= 0 for row in books[0])
        c1 = rows("catalog-1", "SELECT operation_id,book_id,version,phase FROM catalog_writes ORDER BY operation_id")
        c2 = rows("catalog-2", "SELECT operation_id,book_id,version FROM catalog_applies ORDER BY operation_id")
        assert all(row[-1] in {"DONE", "ABORTED"} for row in c1), "Unsettled Catalog journal"
        assert [row[:3] for row in c1 if row[-1] == "DONE"] == c2
        assert len({(book, version) for _, book, version in c2}) == len(c2)
        journals = [rows(service, """
            SELECT operation_id,order_id,book_id,title,purchased_at,state
            FROM order_operations ORDER BY operation_id
        """) for service in ("order-1", "order-2")]
        assert all(row[-1] in {"SUCCEEDED", "REJECTED"} for row in journals[0]), "Unsettled Order journal"
        assert all(row[-1] == "APPLIED" for row in journals[1])
        orders = [row[:-1] for row in journals[0] if row[-1] == "SUCCEEDED"]
        assert orders == [row[:-1] for row in journals[1]] and len({row[1] for row in orders}) == len(orders)
        catalog_keys = {row[0]: row[1] for row in c2}
        assert all(catalog_keys[row[0]] == row[2] for row in orders)
        for service in ("order-1", "order-2"):
            assert Counter(rows(service, "SELECT book_id,title,purchased_at FROM orders")) == Counter(
                row[2:] for row in orders)
        return {"books": books[0], "logicalOrders": len(orders), "ordersByBook": dict(Counter(row[2] for row in orders)),
                "catalogCommitted": len(c2), "catalogAborted": len(c1) - len(c2),
                "catalogStates": dict(Counter(row[-1] for row in c1)),
                "orderStates": [dict(Counter(row[-1] for row in journal)) for journal in journals],
                "replicaAgreement": True, "duplicateLogicalOrders": 0, "integrity": integrity}


def service_token():
    token = os.environ.get("INTERNAL_SERVICE_TOKEN")
    if not token:
        raise ValueError("INTERNAL_SERVICE_TOKEN is required in the environment")
    return token
