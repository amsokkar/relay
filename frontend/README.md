# Relay frontend

React 18, TypeScript and Vite single-page application for Relay. Setup, requirements and quality gates are in the [root README](../README.md#local-setup).

## Development

```bash
npm ci
npm run dev            # http://localhost:5173, proxies /api to the backend
npm run test -- --run  # Vitest
npm run build          # tsc, then vite build to dist/
```

The dev server proxies `/api` to `http://localhost:8080`, so the SPA and API share one origin, as they do in production. Set `VITE_API_TARGET` to point the proxy somewhere else, for example `http://host.docker.internal:8080` when Vite runs inside Docker. In production the Dockerfile builds `dist/` into the Spring Boot jar.

## Structure

- **Styling.** Evergreen styles live in `src/evergreen.css`. Tailwind's Preflight is not loaded, so Evergreen owns base element styles. Dialogs and the mobile detail drawer use the native `<dialog>` element through `src/components/Modal.tsx`.
- **Server state.** TanStack Query owns workspace data. Query keys include the tab's role perspective (`src/lib/queryClient.ts`), so one role's payload is never served to the other.
- **View state.** The active tab, search, filters and sort order live in the URL (`src/lib/viewState.ts`). The role perspective is stored per tab in `sessionStorage` (`src/lib/perspective.ts`).
- **Cross-tab updates.** After a successful mutation, `src/lib/workspaceChannel.ts` broadcasts `{ type: 'workspace-invalidated', generation }` over `BroadcastChannel`. It carries no workspace or financial data; each tab refetches its own authorized workspace. The workspace also polls while a payment is processing and refetches on window focus.
- **Estimates.** The payment form shows an estimated fee and total from the published schedule (`src/lib/feeSchedule.ts`). The server's figures are authoritative after submission.

## Mutations and retries

The API client (`src/lib/api.ts`) sends the tab's `X-Relay-Perspective` header on every request.

Each user action creates a `MutationContext` (`src/lib/operationKeys.ts`) with an action id, an operation key and the workspace generation. A context can't be created without a loaded, positive generation, and mutation controls stay disabled until the workspace has loaded.

- A 2xx response resolves. Any non-2xx response rejects with a typed `ApiError` and is never retried automatically.
- Transport failures, where no response arrives, are retried twice under the same operation key.
- If every attempt fails, the key stays pinned to the action. Retrying the same action reuses the original key, so the server's idempotency replay can't create a second payment. A definitive outcome releases the key, and a new action gets a fresh one.
- Callbacks are tied to the role, generation and workspace epoch they started under. A response that arrives after a role switch, reset or session recovery only refreshes data and shows no notifications.
- A `401 SESSION_EXPIRED` triggers a single session re-initialization, clears cached data and shows the expiry notice.

User-facing messages for errors come from `src/lib/errors.ts`; raw network or HTTP text is never shown.

## End-to-end smoke test

`e2e/smoke.mjs` runs the full payment lifecycle in Playwright against a running app. It is not part of CI. See [e2e/README.md](e2e/README.md).
