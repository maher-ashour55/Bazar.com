# Bazar.com

Bazar.com is a distributed bookstore for An-Najah National University’s Distributed Operating Systems lab. Frontend exposes book search, book information, and purchase APIs. Lab 2 runs two Catalog replicas and two Order replicas alongside Frontend. Each backend replica stores data in its own SQLite volume.

## Quick start

Start from the root of the integrated `main` branch with Docker Engine and Docker Compose running. Generate an internal token and keep it in the local, Git-ignored `.env` file or in the process environment.

```sh
docker compose config --quiet
docker compose up --build -d --wait
docker compose ps
curl http://localhost:8083/info/2
```

Use `docker compose down` to stop the stack and keep its data. Frontend defaults to `127.0.0.1:8083`. Catalog and Order stay on the Compose network. Clients of public APIs do not need the token. See the setup guide for token generation, timeout settings and the limits of the health probes.

- [Lab 2 setup, APIs, and troubleshooting](docs/lab2-setup.md)
- [Catalog replication, cache coordination, and recovery](docs/lab2-catalog.md)
- [Live deployment results](docs/lab2-deployment-results.md)
- [Integrated deployment and distributed verification](docs/lab2-integration-results.md)
- [Performance experiments and plots](docs/lab2-performance-results.md)
- [Catalog test and service output](docs/lab2-catalog-output.txt)
- [Lab 1 setup notes](docs/setup-notes.md) and [historical program output](docs/program-output.txt)
