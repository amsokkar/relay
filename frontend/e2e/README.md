# Relay smoke journey (Playwright)

`smoke.mjs` drives the running app through the Increment-3 journey: seed figures, duplicate-invoice
continuation, approval with processing completion, insufficient funds, deposit, payment failure,
lost confirmation with verification, and reset (desktop 1440×900), plus a short 390×844 pass.
Each run uses a fresh browser context, so it starts from a freshly seeded session.

Playwright is **not** a project dependency. The script installs it inside a throwaway container.
Start the app first (backend on :8080, Vite on :5173), then from the repo root:

```bash
mkdir -p /tmp/relay-screens/increment3
docker run --rm --ipc=host \
  -e BASE_URL=http://host.docker.internal:5173 \
  -v "$PWD/frontend/e2e":/e2e:ro \
  -v /tmp/relay-screens/increment3:/shots \
  -w /tmp/run mcr.microsoft.com/playwright:v1.49.1-jammy \
  bash -c 'cp /e2e/smoke.mjs . && npm init -y >/dev/null && npm i --no-save --no-audit --no-fund playwright@1.49.1 >/dev/null && node smoke.mjs'
```

- `BASE_URL` defaults to `http://host.docker.internal:5173`.
- `SHOT_DIR` (default `/shots` in the container) receives the screenshots.
- Exit code is 0 when every step passes. The image tag and the installed `playwright` version must match.
- The journey takes about two minutes because it waits for real simulated processing.
