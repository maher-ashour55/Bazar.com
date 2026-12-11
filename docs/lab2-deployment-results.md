# Lab 2 deployment verification

The PowerShell deployment test ran on Docker Engine 29.9.2 and Docker Compose v5.6.1. It used the integrated Frontend and Order code at Maher’s revision `54a0d75f7b50f361c712ace8a63d63d5d7ac0312`.

## Reproduce

```powershell
docker compose config --quiet
docker compose config --services
docker compose config --volumes
powershell -NoProfile -ExecutionPolicy Bypass -File .\tests\lab2-deployment.ps1
```

The script uses one randomly named project for `config`, `build`, `up -d --wait`, `ps`, `exec`, `cp`, `restart`, `up -d --force-recreate --wait`, `logs`, and cleanup. It binds Frontend to a temporary loopback port. It records the resolved configuration, service state, startup and operation logs, and read-only SQLite results in the printed evidence directory. The default cleanup removes the test containers, network, and volumes for that project.

To exercise fencing with cache storage disabled, set `$env:CACHE_ENABLED = 'false'` before running the same script. Frontend consistency remains enabled.

## Verified results

| Check | Result |
| --- | --- |
| Static Compose configuration | Five services and four named volumes |
| Cache enabled deployment | 62 passed, 0 failed, 0 skipped, project `bazar-lab2-check-fcbafd3e9080` |
| Cache disabled deployment | 62 passed, 0 failed, 0 skipped, project `bazar-lab2-check-7aa9943cf823` |
| Build and readiness | All five images built and all five containers became healthy on each startup |
| Network and seeds | Frontend responded on its published port. Internal DNS resolved all four backends. Both Catalog replicas returned IDs 1–7. |
| Administrative update | A request to `catalog-2` changed book 2 from quantity 5 to 3 and price 19.25. The Frontend returned the new values after two initial info requests. |
| Purchase and replay | Both calls with key `5b7741f3-ea61-4e01-9f35-b9ae9fc70876` in the cache-enabled run succeeded. Inventory reached quantity 2 and each Order database held exactly one order with matching UUID and timestamp. |
| Restart | All five container IDs stayed the same. All four database snapshots matched their pre-restart records. |
| Force recreation | All five container IDs changed. The four volume names and the verified records stayed the same. The Frontend returned the persisted price and stock. |

The SQL snapshots contained matching seven-book rows on both Catalog replicas. Book 2 was recorded at quantity 2, price 19.25 and version 2. The purchase key was `DONE` on the Catalog coordinator and recorded once in the peer apply table. The same key joined to one order UUID across Order states `SUCCEEDED` and `APPLIED`. The snapshots matched before restart, after restart, and after container recreation.

The selected Catalog and Order log lines for the live request sequence are in [lab2-catalog-output.txt](lab2-catalog-output.txt).
