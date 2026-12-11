# Order replication

## Replica configuration

Order replication is disabled by default. Legacy deployments retain the existing Catalog URL, single SQLite database and purchase workflow.

| Property | Environment | Default or role |
|---|---|---|
| `order.replication.enabled` | `ORDER_REPLICATION_ENABLED` | `false`; opt in only on isolated or approved deployments |
| `order.replica-id` | `REPLICA_ID` | `order-1`; `order-1` is the fixed coordinator and `order-2` the peer |
| `order.coordinator-base-url` | `COORDINATOR_BASE_URL` | Required when enabled; HTTP(S) origin of `order-1` |
| `order.peer-base-url` | `PEER_BASE_URL` | Required when enabled; origin of the other replica |
| `spring.datasource.url` | `SPRING_DATASOURCE_URL` | Legacy `jdbc:sqlite:orders.db`; replication requires an explicit dedicated SQLite file |
| `HTTP_CONNECT_TIMEOUT_MS` | same | `500` ms |
| `HTTP_INTERNAL_TIMEOUT_MS` | same | `1500` ms for peer apply |
| `HTTP_ORDER_WRITE_TIMEOUT_MS` | same | `30000` ms ingress budget; Order forwarding is capped at `25000` ms |

Suggested private network origins are `http://order-1:8082` and `http://order-2:8082`. On the peer, the coordinator and peer URL refer to the same remote service. Use independent volumes if both containers use `jdbc:sqlite:/app/data/orders.db`, or different files and ports for local processes. One process cannot check that a second process uses a different physical file. No root Compose or Dockerfile changes are needed for this configuration checkpoint.

A11 verified fresh SQLite schema initialization and reopening a database containing a legacy order without changing that row. The Order packaging command passed 14 tests with a temporary `SPRING_DATASOURCE_URL`.
