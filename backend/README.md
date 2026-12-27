# Relay backend

Spring Boot modular monolith for the Relay payment workflow demo. Java 21, Maven Wrapper,
PostgreSQL 16, Flyway-managed schema.

## Prerequisites

- Java 21 (e.g. via jenv; the repo root `.java-version` pins 21)
- Docker (for the local PostgreSQL; the app itself also runs from any IDE against that database)

## Local database

```bash
docker compose up -d          # from the repository root
docker compose ps              # relay-postgres should report running/healthy
```

PostgreSQL listens on `localhost:5432` only (loopback binding; the port is not published on
other interfaces) with database/user/password `relay`/`relay`/`relay` and
persists data in the named volume `relay-pgdata`.

## Running the backend

From the `backend/` directory:

```bash
./mvnw spring-boot:run
```

From an IDE: run `com.relay.RelayApplication` (plain `main` class; no Docker for the app itself).

On startup Flyway applies `src/main/resources/db/migration/` (foundation schema in V1,
database-integrity constraints in V2) and Hibernate runs
in `validate` mode only — the schema is owned exclusively by Flyway migrations; application code
never creates or alters tables.

## Hosted deployments

Hosted deployments (for example Railway) must provide real database credentials through the
`DB_URL`/`DB_USERNAME`/`DB_PASSWORD` environment variables; the local defaults below exist only
for the bundled Docker Compose development database and must never be relied upon in production.

## Maven Wrapper

Only `mvnw`/`mvnw.cmd` plus `.mvn/wrapper/maven-wrapper.jar` and `.mvn/wrapper/maven-wrapper.properties`
belong in the tree; the jar is pinned by the wrapper version and distribution URL recorded in
`.mvn/wrapper/maven-wrapper.properties`, so no extra checksum-pinning files are tracked.

## Environment variables

| Variable       | Default                                          |
| -------------- | ------------------------------------------------ |
| `DB_URL`       | `jdbc:postgresql://localhost:5432/relay`        |
| `DB_USERNAME` | `relay`                                          |
| `DB_PASSWORD` | `relay`                                          |

The server listens on port 8080 (`server.port`).

The business time zone is `relay.business-zone` (default `America/Los_Angeles`; override with the
`RELAY_BUSINESS_ZONE` environment variable or `application.yml`). Every business date, such as
due-date classification and the seeded demo due dates, is derived in that zone rather than the
server's zone, so a UTC host does not shift the business day. Timestamps stay UTC instants. An
invalid zone id fails startup with a clear message. The workspace response reports the date and
zone as `businessDate` and `businessZone`.

## Building and testing

```bash
./mvnw verify        # build + unit/context tests, plus Testcontainers-backed schema integrity tests
```

## Layout

`com.relay` is the package root; domain packages `api`, `payment`, `review`, `ledger`, `core`,
`processing`, and `demo` follow the design's module boundaries. This increment ships the
scaffold and schema only; domain code arrives with later increments.
