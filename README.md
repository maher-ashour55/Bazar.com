# Bazar.com

Bazar.com is a distributed bookstore for An-Najah National University’s Distributed Operating Systems lab. Frontend exposes book search, book information, and purchase APIs. Lab 2 runs two Catalog replicas and two Order replicas alongside Frontend. Each backend replica stores data in its own SQLite volume.

## Quick start

Start in the repository root with Docker Engine and Docker Compose running.

```sh
docker compose config --quiet
docker compose up --build -d --wait
docker compose ps
curl http://localhost:8083/info/2
```

Use `docker compose down` to stop the stack and keep its data. Frontend uses host port 8083. The Catalog and Order endpoints are available on the private Compose network.

- [Lab 2 setup, APIs, and troubleshooting](docs/lab2-setup.md)
- [Catalog replication, cache coordination, and recovery](docs/lab2-catalog.md)
- [Live deployment results](docs/lab2-deployment-results.md)
- [Catalog test and service output](docs/lab2-catalog-output.txt)
- [Lab 1 setup notes](docs/setup-notes.md) and [historical program output](docs/program-output.txt)
