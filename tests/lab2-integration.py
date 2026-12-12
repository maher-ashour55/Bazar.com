"""Exercise public routing, cache behavior and security on an isolated Compose deployment."""

import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import re
import secrets
from uuid import uuid4

from lab2_docker import TOKEN_HEADER, compose, internal, request, service_token, snapshot

KEY = "Idempotency-Key"
ROUTE = re.compile(r"operation=(search|info|purchase) backend=\w+ method=\w+ status=(\d+).*?replica=([\w-]+):\d+")
TITLES = (
    "How to get a good grade in DOS in 40 minutes a day.",
    "RPCs for Noobs.",
    "Xen and the Art of Surviving Undergraduate School.",
    "Cooking for the Impatient Undergrad.",
    "How to finish Project 3 on time",
    "Why theory classes are so hard.",
    "Spring in the Pioneer Valley",
)


def run(project, base, enabled):
    token = service_token()
    auth = {TOKEN_HEADER: token}
    wrong = {TOKEN_HEADER: secrets.token_hex(32)}
    report = {}

    def public(path, expected=200, method="GET", data=None, headers=None):
        status, body, response_headers = request(base, path, method, data, headers)
        assert status == expected, (path, status, expected, body)
        content_type = next(value for name, value in response_headers.items() if name.lower() == "content-type")
        assert content_type.startswith("application/json")
        return body

    def inside(service, path, expected=200, method="GET", data=None, headers=None):
        status, body, _ = internal(project, service, path, method, data, headers)
        assert status == expected, (service, path, status, expected, body)
        return body

    def metrics():
        return public("/internal/cache/metrics", headers=auth)

    def metric_delta(before):
        return {name: value - before[name] for name, value in metrics().items() if isinstance(value, int)}

    def admin(book, **data):
        return inside("catalog-2", f"/api/catalog/update/{book}", method="PUT", data=data,
                      headers={KEY: str(uuid4())})

    def buy(book, key, expected=200):
        return public(f"/purchase/{book}", expected, "POST", headers={KEY: key})

    def routes():
        return ROUTE.findall(compose(project, "logs", "--no-color", "frontend-service"))

    original = snapshot(project)
    assert tuple(book[1] for book in original["books"]) == TITLES
    for path, method, expected in (("/search/not-a-topic", "GET", 404), ("/info/999", "GET", 404),
                                   ("/info/0", "GET", 400), ("/info/invalid", "GET", 400),
                                   ("/purchase/invalid", "POST", 400), ("/purchase/0", "POST", 400)):
        public(path, expected, method)
    report["publicErrors"] = {"unknownTopic": 404, "unknownBook": 404, "invalidIds": 400}

    assert admin(7, quantity=8)["quantity"] == 8
    mark = len(routes())
    before = metrics()
    value = public("/info/7")
    if enabled:
        for _ in range(100):
            assert public("/info/7") == value
            assert [row["id"] for row in public("/search/distributed%20systems")] == [1, 2, 5]
    else:
        for _ in range(100):
            assert public("/info/7") == value
        for _ in range(100):
            assert [row["id"] for row in public("/search/distributed%20systems")] == [1, 2, 5]
    delta = metric_delta(before)
    assert (delta["hits"], delta["misses"], delta["backendRequests"]) == ((100, 1, 1) if enabled else (0, 0, 101)), delta
    visit = routes()[mark:]
    reads = [replica for operation, status, replica in visit if operation == "search" and status == "200"]
    assert Counter(reads) == {"catalog-1": 50, "catalog-2": 50}
    assert all(left != right for left, right in zip(reads, reads[1:]))
    report["catalogRoutes"] = dict(Counter(reads))
    report["lookupMetrics"] = delta

    epoch = inside("catalog-1", "/internal/catalog/cache-session", headers=auth)["epoch"]
    key = str(uuid4())
    inv = {"operationId": key, "epoch": epoch, "baseVersion": original["books"][5][5]}
    done = {"operationId": key, "epoch": epoch, "outcome": "ABORTED", "version": inv["baseVersion"]}
    before = metrics()
    for credential in ({}, wrong):
        headers = {**credential, KEY: key}
        public("/internal/cache/metrics", 403, headers=credential)
        public("/internal/cache/invalidate/6", 403, "POST", inv, headers)
        inside("catalog-1", "/internal/catalog/cache-session", 403, "POST",
               {"expectedEpoch": epoch, "epoch": str(uuid4())}, headers)
        inside("catalog-2", f"/internal/catalog/operations/{key}", 403, "PUT", {}, headers)
        inside("order-2", f"/internal/order/operations/{key}", 403, "PUT", {}, headers)
        inside("catalog-2", "/api/catalog/decrement/6", 403, "POST",
               headers={**headers, "X-Catalog-Forwarded": "true"})
        inside("order-2", "/api/order/purchase/6", 403, "POST",
               headers={**headers, "X-Order-Forwarded": "true"})
    assert metric_delta(before)["invalidations"] == 0
    assert inside("catalog-1", "/internal/catalog/cache-session", headers=auth)["epoch"] == epoch
    public("/internal/cache/invalidate/6", 400, "POST", {}, {**auth, KEY: key})
    public("/internal/cache/invalidate/6", 200, "POST", inv, {**auth, KEY: key})
    public("/internal/cache/complete/6", 403, "POST", done, {**wrong, KEY: key})
    public("/info/6", 503)
    public("/internal/cache/complete/6", 200, "POST", done, {**auth, KEY: key})
    assert public("/info/6")["quantity"] == original["books"][5][3]
    report["security"] = "Missing/wrong credentials refused, real fence survived unauthorized completion"

    initial = public("/info/5")
    assert admin(5, price=initial["price"] + 1)["price"] == initial["price"] + 1
    assert public("/info/5")["price"] == initial["price"] + 1
    assert admin(5, quantity=3)["quantity"] == 3
    assert public("/info/5")["quantity"] == 3
    assert admin(5, quantity=2, price=31)["price"] == 31
    first = public("/info/5")
    assert (first["price"], first["quantity"]) == (31, 2)
    purchase_key = str(uuid4())
    assert buy(5, purchase_key)["message"].startswith("bought book")
    with ThreadPoolExecutor(max_workers=3) as pool:
        replays = list(pool.map(lambda _: request(base, "/purchase/5", "POST", headers={KEY: purchase_key}), range(6)))
    assert all(status == 200 or (status == 503 and body.get("code") == "WRITE_PENDING")
               for status, body, _ in replays)
    assert buy(5, purchase_key)["message"].startswith("bought book")
    buy(6, purchase_key, 409)
    assert public("/info/5")["quantity"] == 1
    report["duplicateReplayStatuses"] = dict(Counter(status for status, _, _ in replays))

    assert admin(2, quantity=110)["quantity"] == 110
    mark = len(routes())
    for _ in range(100):
        assert buy(2, str(uuid4()))["message"].startswith("bought book")
    orders = [replica for operation, status, replica in routes()[mark:] if operation == "purchase" and status == "200"]
    assert Counter(orders) == {"order-1": 50, "order-2": 50}
    assert all(left != right for left, right in zip(orders, orders[1:]))
    assert public("/info/2")["quantity"] == 10
    report["orderRoutes"] = dict(Counter(orders))

    assert admin(4, quantity=1)["quantity"] == 1
    key1, key2 = str(uuid4()), str(uuid4())
    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(lambda item: internal(project, item[0], "/api/order/purchase/4", "POST",
                                                      headers={KEY: item[1]}), (("order-1", key1), ("order-2", key2))))
    raw_statuses = sorted(status for status, _, _ in results)
    assert raw_statuses[1] in (409, 503) and raw_statuses[0] == 200, raw_statuses
    terminal = [internal(project, replica, "/api/order/purchase/4", "POST", headers={KEY: key})[0]
                for replica, key in (("order-1", key1), ("order-2", key2))]
    assert sorted(terminal) == [200, 409]
    buy(4, str(uuid4()), 409)
    assert public("/info/4")["quantity"] == 0
    final = snapshot(project)
    assert final["logicalOrders"] == original["logicalOrders"] + 102
    assert final["ordersByBook"][4] == 1
    report.update(lastCopyInitial=raw_statuses, lastCopyTerminal=sorted(terminal), database=final)
    for service in ("frontend-service", "catalog-1", "catalog-2", "order-1", "order-2"):
        logs = compose(project, "logs", "--no-color", service)
        assert token not in logs and wrong[TOKEN_HEADER] not in logs
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("project")
    parser.add_argument("frontend")
    parser.add_argument("mode", choices=("true", "false"))
    parser.add_argument("evidence", type=Path)
    args = parser.parse_args()
    evidence = run(args.project, args.frontend, args.mode == "true")
    args.evidence.write_text(json.dumps(evidence, indent=2) + "\n", encoding="utf-8")
    print("Extended Docker verification passed; evidence:", args.evidence)
