# Relay frontend

React 18 + TypeScript + Vite single-page application for Relay, styled with
Tailwind CSS (shadcn/ui-style CSS-variable tokens) and Lucide icons. Server
state is owned by TanStack Query with perspective-scoped workspace query keys
(`src/lib/queryClient.ts`); the API client (`src/lib/api.ts`) sends the tab's
`X-Relay-Perspective` header on every call and binds one operation key per
user-initiated mutating action (`src/lib/operationKeys.ts`), reused across
double-clicks and transport retries. Cross-tab synchronization uses the
`BroadcastChannel` helper in `src/lib/workspaceChannel.ts`, which broadcasts
only `{ type: 'workspace-invalidated', generation }` signals.

Mutation identity and retries: each user action creates a
`MutationContext` (`actionId`, `operationKey`, `generation` captured from the
workspace response — null until the server supplies one) via
`mutationContextFromWorkspace`. Concurrent double-clicks join one in-flight
attempt sequence per `actionId`; genuine transport failures (fetch
rejections) are retried a bounded number of times under the same key, while
any HTTP response — success or business decline such as 400/403/409/500 —
rejects with the typed `ApiError` and is never retried. If every attempt of
an action ends unresolved at the transport level, its operation key stays
pinned so a later manual retry of that same action reuses the ORIGINAL key
and the server's idempotency replay collapses it to one operation; a
definitive outcome releases the key, and a deliberate new action generates a
fresh `actionId` and key.

## Increment 1 UI (Task 1.6)

The Evergreen design from the v3.1 prototype lives in `src/evergreen.css`
(styles only; none of the prototype's script, fixtures, or money math).
Tailwind preflight is not loaded so that stylesheet owns base element styles.
Dialogs and the narrow-viewport detail drawer use the native `<dialog>`
element (`src/components/Modal.tsx`) instead of shadcn primitives. All figures
come from the API. The one exception is the payment form, which shows the
published fee schedule and a labeled "Estimated total" before submission
(`src/lib/feeSchedule.ts`). View state (tab, search, method, due, sort) lives
in the URL and is mapped to API parameters in `src/lib/viewState.ts`. Guide
copy is in `src/lib/guide.ts`.

## shadcn/ui component scaffolding is deferred

By explicit decision, this scaffold intentionally stops at the shadcn base —
Tailwind theme tokens (`src/index.css`, `tailwind.config.js`) and the `cn`
merge utility (`src/lib/utils.ts`) — without installing shadcn primitives,
Radix dependencies, or class-variance-authority yet. Component scaffolding
(dialogs, buttons, badges, selects) happens with the Increment 1 frontend
journey task (Task 1.6), so the partial shadcn base present now is expected,
not an omission.

## Running locally

1. **Postgres (Docker):** from the repo root, `docker compose up -d postgres`
   (container `relay-postgres`, `127.0.0.1:5432`, user/password/db `relay`).
2. **Backend (port 8080):** run `RelayApplication` from your IDE, or build and
   run the jar with Java 21:
   ```bash
   cd backend
   ./mvnw -B -q -DskipTests package
   java -jar target/relay-backend-0.0.1-SNAPSHOT.jar
   ```
3. **Frontend via Docker `node:22`** (host Node is broken, see below). The
   container reaches the host backend through `VITE_API_TARGET`; without it
   the proxy defaults to `http://localhost:8080`.
   ```bash
   cd frontend
   docker run --rm -it -p 5173:5173 \
     -e VITE_API_TARGET=http://host.docker.internal:8080 \
     -v "$PWD":/app -w /app node:22 npx vite --host 0.0.0.0 --port 5173
   ```
4. Open <http://localhost:5173>. The API is at <http://localhost:8080/api>
   (proxied as `/api` by the dev server).

Checks (each inside `docker run --rm -v "$PWD":/app -w /app node:22 …`):
`npx tsc --noEmit`, `npm run build`, `npm run test -- --run`.

Plain npm commands, for a working Node 22 / npm 10:

```bash
npm install
npm run dev     # Vite dev server on http://localhost:5173
npm run build   # type-checks (tsc) then builds to dist/
npm run test -- --run  # Vitest regression tests for src/lib (node environment)
npm run preview # serve the production build
```

## Toolchain note

The host Node runtime is currently unusable (a broken dyld/simdjson
linkage), so every npm/Vite command in this repo must run inside Docker
`node:22` with `frontend/` mounted — the same environment in which
`package-lock.json` was regenerated for the Vite 6 upgrade. Host-based Node
workflows stay broken until that linkage is fixed.

## Backend proxy note

The dev server proxies `/api/*` to the Spring Boot backend at
`http://localhost:8080` by default, or at `VITE_API_TARGET` when set (see
`server.proxy` in `vite.config.ts`), so the SPA
and the REST API share one origin in development exactly as they do in the
single-origin production deployment. Start the backend first if you need real
API responses; `/api` calls otherwise surface the proxy's connection error.

## Dependency audit status
`npm audit` reports 5 advisories (2 moderate, 1 high, 2 critical). None has a
non-breaking fix, so no dependency was changed. `npm audit fix` (without
`--force`) made no changes.

| Package | Severity | Tree | Notes |
| --- | --- | --- | --- |
| `react-router` / `react-router-dom` 6.30.6 | high / moderate | **runtime** (in bundle) | Fixed only in 7.18.3+ / 8.3.1+. The app uses declarative `BrowserRouter`, so the route-matching ReDoS applies; the redirect and SSR advisories apply only to data/framework modes or untrusted redirect targets. |
| `vitest` 3.2.7, `@vitest/mocker` | critical / moderate | dev only | Needs an attacker who can reach the Vite dev server WebSocket. Fixed in vitest 4.1.12+ (major). |
| `tinypool` 1.1.1 | critical | dev only | Test-runner worker pool; needs prototype pollution inside the test process. Fixed in tinypool 2.1.2+ via vitest 4/5. |

Before public deployment, plan the react-router 6 to 7 upgrade (runtime) and
vitest 3 to 4+ (dev). Re-check inside Docker `node:22` with `npm audit` and
`npm audit --omit=dev` (only react-router remains in the production tree).
