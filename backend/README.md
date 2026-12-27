# Relay backend

Spring Boot application for the Relay payment workflow: Java 21, Maven Wrapper, PostgreSQL 16 and Flyway. Setup and quality gates are in the [root README](../README.md#local-setup).

## Running locally

Start PostgreSQL from the repository root with `docker compose up -d`. It listens on `127.0.0.1:5432` only, with database, user and password all set to `relay`. Then, from `backend/`:

```bash
./mvnw spring-boot:run   # or run com.relay.RelayApplication from an IDE
./mvnw -B verify         # unit, property and Testcontainers PostgreSQL integration tests
```

On startup Flyway applies `src/main/resources/db/migration/` (V1 to V4). Hibernate runs in `validate` mode only, so the schema is owned entirely by the migrations.

## Configuration

| Setting | Source | Default |
|---|---|---|
| HTTP port | `PORT` | `8080` |
| Database URL | `DB_URL`, or built from `PGHOST`, `PGPORT`, `PGDATABASE` | `jdbc:postgresql://localhost:5432/relay` |
| Database user | `DB_USERNAME`, or `PGUSER` | `relay` |
| Database password | `DB_PASSWORD`, or `PGPASSWORD` | `relay` |
| Secure session cookie | `RELAY_SESSION_COOKIE_SECURE` | `false` (`true` under `prod`) |
| Business time zone | `RELAY_BUSINESS_ZONE` | `America/Los_Angeles` |

`DB_*` variables win when set. Otherwise the application uses the PostgreSQL variables that Railway's Postgres service provides. The local defaults exist only for the Docker Compose database.

### Production profile

The Dockerfile sets `SPRING_PROFILES_ACTIVE=prod`. Under `prod`:

- No local database defaults apply. Startup fails with a clear message unless `DB_URL` or `PGHOST`, plus a user and password, are provided.
- The session cookie is `Secure`. Set `RELAY_SESSION_COOKIE_SECURE=false` only for a plain-HTTP local run of the image.
- `server.forward-headers-strategy: framework` lets Spring honor the proxy's `X-Forwarded-*` headers.

`GET /api/health` returns `{"status":"ok"}` without creating a demo session. Railway uses it as the health check.

All business dates, such as due-date classification and seeded due dates, are derived in the business time zone, so a UTC host doesn't shift the business day. Timestamps are stored as UTC instants. An invalid zone id fails startup.

## Layout

Under `com.relay`:

- `api` handles HTTP requests, role-scoped responses and demo commands.
- `demo` manages sessions, seeding, expiry and the hourly session sweeper.
- `payment` owns revisions, the transition guard, review decisions and idempotency claims.
- `core` and `ledger` reserve, settle and release funds.
- `processing` runs the simulated payment scheduler and resolves uncertain outcomes.

Review decisions live in `payment.PaymentLifecycleService`; there is no separate review module.
