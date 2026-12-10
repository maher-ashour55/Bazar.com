# Lab 2 REST and configuration contract

**Status** — Proposed. The baseline routes below were verified in the controllers at `84c59b7`. Internal routes, normalized errors and idempotency are proposed.

## Baseline and public contract

Let `F`, `C`, and `O` denote Frontend, Catalog, and Order. An item ID is an integer and `topic` is a URL-encoded path segment. The empty request body stays empty for reads, decrement and purchase.

| Method and URL | Owner ← callers | Body → HTTP 200 response | Verified baseline errors | Proposed errors |
|---|---|---|---|---|
| `GET /search/{topic}` | F ← client | None → search array | Backend HTTP errors escape as exceptions; status can become 500 | 400, 404, 503, 504 |
| `GET /info/{id}` | F ← client | None → book | Malformed integer 400; Catalog 404 can escape as 500 | 400, 404, 503, 504 |
| `POST /purchase/{id}` | F ← client | None → purchase message | 400 on binding; downstream 404/409/503 status forwarded as string body; I/O exception can escape | 400, 404, 409, 503, 504 |
| `GET /api/catalog/search/{topic}` | C ← F, test client | None → search array | 404 for unknown topic | 400, 404, 503, 504 |
| `GET /api/catalog/info/{id}` | C ← F, O, test client | None → book | 400 on binding; 404 on missing book | 400, 404, 503, 504 |
| `PUT /api/catalog/update/{id}` | C ← admin/test client or C secondary | At least one of `price`, `quantity` → book | 400 empty/malformed, 404 missing book; negative values currently accepted | 400, 404, 409, 503, 504 |
| `POST /api/catalog/decrement/{id}` | C ← O or C secondary | None → book | 400 on binding, 404 missing book, 409 out of stock | 400, 404, 409, 503, 504 |
| `POST /api/order/purchase/{id}` | O ← F, test client or O secondary | None → purchase message | 400 on binding, 404 missing, 409 out of stock, 503 on Catalog failure; local save failure can escape | 400, 404, 409, 503, 504 |

Verified baseline evidence lives in `FrontendController.java:18–34`, `FrontendService.java:25–47`, `CatalogController.java:16–53`, Catalog `GlobalExceptionHandler.java:13–22`, `OrderController.java:12–25` and `OrderService.java:36–69` under the respective service Java trees. Catalog `UpdateRequest` uses nullable `Integer quantity` and `Double price`; the proposed update rejects negative values and nonfinite prices. Quantity remains an absolute value. The title/topic seed is outside API writes.

```json
[{"id":2,"title":"RPCs for Noobs."}]
```
```json
{"title":"RPCs for Noobs.","quantity":4,"price":50.0}
```
```json
{"quantity":10,"price":55.0}
```
```json
{"message":"bought book RPCs for Noobs."}
```

Use `Content-Type: application/json` on JSON request bodies and all JSON responses including errors. Callers send `Accept: application/json` or may omit it. Binding or validation failures return 400. Use 404 for missing item/topic, and 409 for out of stock or a conflicting reuse of an operation ID. Use 503 for a known unavailable or fenced service and 504 for a timed-out upstream wait. After possible mutation, return a 503 or 504 with `code: "WRITE_PENDING"` and the operation ID. Terminal application failures persist their original status and payload where an operation has been accepted. Unexpected local errors may return 500 with a generic JSON message; after a potentially committed write, report an indeterminate outcome if it can be identified.

```json
{"error":"The purchase outcome is still pending","code":"WRITE_PENDING","operationId":"3c458b19-6f3f-4f19-ab18-3b6a7217f145"}
```

Public writes accept an optional UUID `Idempotency-Key` request header. Ingress generates and echoes the key on write responses if omitted. Service-to-service writes and retries always pass it. Journal keys are unique within a write coordinator and bind the operation to method, route and normalized payload, including the book ID. An exact replay returns the original terminal result or a pending response. Conflicting reuse returns 409 with `code: "KEY_CONFLICT"`. If a legacy client loses the entire first response and never supplied a key, a subsequent keyless purchase is a new purchase. Pure reads carry no operation ID and may be retried once on connection failure, 503 or 504 within the caller deadline. Read failure never uses an old cached value as a fallback. Public mutations have no blind automatic retries; callers may retry with the original key. Order's recovery may replay its Catalog decrement with that same key.

## Internal endpoints

All internal JSON bodies use the media type above. Mutation examples use the same UUID as the header, abbreviated `op` in prose. Session registration and read checks use the session epoch or version in lieu of a purchase operation ID. Peer routes apply transmitted state once and never call a public write route. No bearer credentials are part of this local private-network proposal.

| Method and URL | Owner ← caller | Request → response | Status, retry and failure rules |
|---|---|---|---|
| `POST /internal/cache/invalidate/{id}` | F ← C1 | `{operationId,epoch,baseVersion}` → `{operationId,epoch,state:"FENCED"}` | 200 after the fence is installed; same request ACKs without another generation advance; 400 malformed, 409 stale epoch/conflict, 503 bootstrapping without a matching snapshot. On timeout replay same payload before writing. |
| `POST /internal/cache/complete/{id}` | F ← C1 | `{operationId,epoch,outcome,version}` → `{operationId,epoch,state:"RELEASED"}` | 200 after confirmed release; replay returns the same ACK without clearing a newer fence. 400 malformed, 409 stale/unknown/conflicting completion, 503 bootstrapping without a matching snapshot. Lost ACK leaves coordinator work pending; retry exact completion. |
| `GET /internal/catalog/cache-session` | C1 ← F | None → `{epoch:null}` or `{epoch:"boot-f-1"}` | 200; 503 while journal is loading. Read-only, repeat within budget. |
| `POST /internal/catalog/cache-session` | C1 ← F | `{expectedEpoch,epoch}` → `{epoch,pending:[{id,operationId,baseVersion}]}` | 200 for atomic compare-and-set or same active epoch replay; 400 invalid, 409 changed epoch, 503 busy. Repeat on timeout with the same startup epoch and reread on CAS conflict. Never reuse an epoch across boots. |
| `GET /internal/catalog/books/{id}/read-state` | C1 ← C2 | None → `{version:8}` | 200 for a settled book; 400 invalid, 404 missing, 503 fenced or recovering, 504 for caller timeout. Secondary returns info only after its snapshot version equals the returned settled version. Idempotent read. |
| `PUT /internal/catalog/operations/{operationId}` | C2 ← C1 | Catalog apply example below → `{operationId,state:"APPLIED"}` | 200 after durable transaction or exact replay; 400 invalid, 409 unexpected predecessor, version or conflicting key, 503 unavailable. Timeout may follow apply, so resend exact payload. |
| `PUT /internal/order/operations/{operationId}` | O2 ← O1 | Order apply example below → `{operationId,state:"APPLIED"}` | 200 after durable apply or exact replay; 400 invalid, 409 conflicting key/order ID, 503 unavailable. On timeout replay the original record, never the Catalog mutation from this handler. |
| `GET /internal/health/ready` | F/C/O ← Compose or operator | None → `{status:"UP",service:"catalog-1"}` | 200 after boot and local dependencies are ready; otherwise 503 with `status:"DOWN"`. No idempotency key. Poll every 5 s with 1 s timeout. Readiness is not a global consistency assertion. |

The operation routes require the key header to match the path UUID; cache mutation routes require it to match the body UUID. All `epoch` values in deployment are UUIDs; the shortened values in examples illustrate fields. `version` and `baseVersion` are nonnegative integers. Completion uses `COMMITTED` with the new durable version or `ABORTED` with the unchanged base version, never `ABORTED` for an ambiguous mutation.

```json
{"operationId":"3c458b19-6f3f-4f19-ab18-3b6a7217f145","epoch":"boot-f-1","baseVersion":7}
```
```json
{"operationId":"3c458b19-6f3f-4f19-ab18-3b6a7217f145","epoch":"boot-f-1","outcome":"COMMITTED","version":8}
```
```json
{"expectedEpoch":null,"epoch":"boot-f-1"}
```
```json
{"epoch":"boot-f-1","pending":[{"id":2,"operationId":"3c458b19-6f3f-4f19-ab18-3b6a7217f145","baseVersion":7}]}
```
```json
{"bookId":2,"baseVersion":7,"version":8,"price":50.0,"quantity":4}
```
```json
{"orderId":"6f493254-e94b-44de-b394-b7420402cf98","bookId":2,"title":"RPCs for Noobs.","purchasedAt":"2026-12-10T10:00:00Z"}
```

## Environment contract

Use complete base URLs without endpoint suffixes for all Lab 2 variables. Keep legacy `CATALOG_BASE_URL` and `ORDER_BASE_URL` fallback with existing suffix conventions in single-instance Lab 1 fixtures.

| Variable | Applies to | Proposed value or meaning |
|---|---|---|
| `CATALOG_REPLICA_URLS` | F | `http://catalog-1:8081,http://catalog-2:8081` |
| `ORDER_REPLICA_URLS` | F | `http://order-1:8082,http://order-2:8082` |
| `REPLICA_ID` | C/O | Exact Compose DNS label; use `frontend-service` as the Frontend health identity |
| `COORDINATOR_BASE_URL` | C/O | `http://catalog-1:8081` or `http://order-1:8082`; local role follows the fixed configured identity |
| `CATALOG_COORDINATOR_BASE_URL` | F/O | `http://catalog-1:8081` for F startup and Order precheck/decrement |
| `PEER_BASE_URL` | C/O | URL of the other replica in that service pair |
| `FRONTEND_BASE_URL` | C | `http://frontend-service:8083` |
| `SPRING_DATASOURCE_URL` | C/O | `jdbc:sqlite:/app/data/catalog.db` or `jdbc:sqlite:/app/data/orders.db`, with distinct mounts |
| `CACHE_ENABLED` | F | `true` by default; `false` bypasses lookup storage and keeps fencing active |
| `HTTP_CONNECT_TIMEOUT_MS` | F/C/O | 500 |
| `HTTP_INTERNAL_TIMEOUT_MS` | F/C/O | 1500 per replication, cache notification, session, read check or direct lookup call |
| `HTTP_CATALOG_WRITE_TIMEOUT_MS` | C/O | 15000 for Order to Catalog or one Catalog secondary forward |
| `HTTP_ORDER_WRITE_TIMEOUT_MS` | F/O | 30000 ingress budget for one purchase path; an Order forward uses at most 25000 of it |

All request budgets include connection setup. A Frontend info request to C2 allows 3500 ms to cover C2's nested version check; ordinary direct internal lookups use 1500 ms. Recovery outside the caller deadline uses the same ID and bounded individual attempts, with backoff and operator intervention after three consecutive automatic failures. Configure test fixtures with shorter budgets. Frontend readiness requires a registered and installed startup snapshot. Catalog/Order readiness requires local schema initialization and journal scan; outstanding records are separately fenced and can return 503. C1 serves cache session registration after local initialization even while F is unready. Avoid circular Compose readiness dependencies; peers start independently and can report temporary unavailability.
