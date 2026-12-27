<p align="center">
  <img src="docs/assets/relay-banner.png" width="100%" alt="Relay">
</p>

<h3 align="center">
  Vendor Payment Approvals for Small Businesses
</h3>

[**Live demo**](https://relay-production-a7376416.up.railway.app/) · [Two-minute walkthrough](#two-minute-walkthrough) · [Local setup](#local-setup) · [AI collaboration](#ai-collaboration)

[![CI](https://github.com/amsokkar/relay/actions/workflows/ci.yml/badge.svg)](https://github.com/amsokkar/relay/actions/workflows/ci.yml)

> Relay is a take-home project for Nymbus. All data is fictional and all payments are simulated.

## Why I built Relay

An invoice for $30,000 comes in today. It’s due next Friday. The business has $12,000 in the bank and expects a customer payment on Wednesday. Should the accountant wait until Wednesday to submit the invoice?

I’d want the owner to know about it today. That’s why I separated recording what the business owes from deciding when to pay it.

Relay gives the accountant and the owner a shared payment queue. Both can see what happened to each request and who needs to act next.

## Two-minute walkthrough

Open the [live demo](https://relay-production-a7376416.up.railway.app/) and choose **Explore as David**. Pacific Coast Construction has $85,000 available and three requests totaling $92,550.50 with fees.

**David Chen, owner** · Decide which payments can go out today.

1. Approve the Pacific Equipment and West Coast Materials wires. Including two $25 fees, they leave **$22,450** available.
2. Select Coastal Logistics. The ACH payment costs $30,000.50. Approval is disabled because David is **$7,550.50 short**. Tomorrow’s deposit hasn’t posted yet.
3. Open **Demo scenarios** and post the $40,000 deposit. Approve the ACH payment. The remaining balance should be **$32,449.50**.

**Sarah Mitchell, accountant** · Correct an invoice without losing the original request.

1. Switch to **Sarah · Preparer**. Open **Changes requested** and select Summit Electrical invoice `INV-3092`.
2. Read David’s feedback, change $9,946.86 to $9,496.86 and resubmit.
3. Switch back to David. Open the revised payment and expand **Payment history** to see the original feedback and version 2.

To start over, choose **Demo scenarios → Reset demo** as David.

Returning to the demo? Your session is kept in this browser for 24 hours, so earlier changes may still be there. Switch to David and choose **Demo scenarios → Reset demo** to restore the starting figures.

---

## Features

| Feature | Status |
|---|---|
| Separate preparer and approver views | ✅ |
| ACH and domestic wire payments to approved vendors | ✅ |
| Invoice search, filters and sorting by priority, date or amount | ✅ |
| Duplicate invoice warnings with matching payment references and inline inspection | ✅ |
| Fee breakdown and available balance after approval | ✅ |
| Due date indicators and projected shortfall across pending payments | ✅ |
| Approval, rejection and requests for changes | ✅ |
| Withdrawal before approval and resubmission with revision history | ✅ |
| Protection against stale approvals and duplicate execution | ✅ |
| Simulated processing, failures and lost confirmations | ✅ |
| Payment history and status verification | ✅ |
| Session-specific demo data, simulated deposit and reset | ✅ |

---

## Screenshots

David starts with three requests awaiting approval out of 27 payments. On desktop, he can compare the selected invoice with the rest of the queue.

| Desktop |
|:---|
| ![David reviewing Pacific Equipment and the projected balance after payment](docs/screenshots/approvals-desktop.png) |

On mobile, David sees the available balance and shortfall above the queue. He can tap a payment to open its details.

| Mobile |
|:---|
| <img src="docs/screenshots/approvals-mobile.png" width="320" alt="David’s available balance, shortfall and payment queue on mobile"> |

---

## Technology stack

Java 21, Spring Boot, PostgreSQL, Flyway, React, TypeScript, Vite, TanStack Query, JUnit, Testcontainers, Vitest, Docker, GitHub Actions and Railway.

## Architecture

```text
React + TypeScript        Payment queue, invoice details and approval dialogs
        ↓ HTTP / JSON
Spring Boot REST API      Session, role checks and request validation
        ↓
Payment workflow          Revisions, approvals and simulated processing
        ↓
PostgreSQL                Payment history, ledger entries and processing jobs
```

I kept the workflow, banking core and simulated processor in one Spring Boot application. Approval checks the revision David reviewed and reserves the payment amount and fee in one transaction. A background worker picks up the processing job and records the outcome.

---

## Local setup

**Requirements:** JDK 21, Node.js 22.22.2 or later in the 22 line, npm 11 and Docker with Compose. The lockfile was written by npm 11, and the npm 10 bundled with Node 22 can fail on it, so the Dockerfile and CI install npm 11 too. The commands below use a macOS or Linux shell.

```bash
java -version                 # 21
node --version                # v22.22.2 or later
npm --version                 # 11.x (npm install -g npm@11)
```

```bash
git clone https://github.com/amsokkar/relay.git
cd relay
docker compose up -d
docker compose ps
```

Once PostgreSQL is healthy on port 5432, start the API in the same terminal. Flyway applies the database migrations on startup.

```bash
cd backend
./mvnw spring-boot:run
```

In a second terminal, start from the repository root.

```bash
cd frontend
npm ci
npm run dev
```

Open [http://localhost:5173](http://localhost:5173). Vite proxies API requests to [Spring Boot on port 8080](http://localhost:8080/api/health). Open a second tab in the same browser to try both roles side by side.

To stop locally, press Ctrl+C in both terminals and run `docker compose stop` from the repository root.

### Quality gates

Run from the repository root with Docker running and frontend dependencies installed.

```bash
(cd backend && ./mvnw -B verify)           # Unit and PostgreSQL integration tests
(cd frontend && npx tsc --noEmit)          # TypeScript checks
(cd frontend && npm run test -- --run)     # Vitest
(cd frontend && npm run build)             # Production frontend build
```

[GitHub Actions](.github/workflows/ci.yml) runs the backend and frontend checks and builds the Docker image.

---

## API overview

The client initializes a demo session, then requests a workspace for the selected perspective. The server scopes the response to that role. New payment commands carry an idempotency key and the workspace generation so retries and stale tabs can be handled separately.

| Endpoint | Description |
|---|---|
| `GET /api/health` | Check application health |
| `GET /api/session` | Start or resume a demo session |
| `GET /api/workspace` | Load payments, due dates and role-specific summaries |
| `GET /api/vendors` | List approved vendors |
| `POST /api/payments/duplicate-check` | Check for a matching invoice |
| `POST /api/payments` | Submit a payment for approval |
| `POST /api/payments/{id}/revisions` | Submit a corrected revision |
| `POST /api/payments/{id}/withdraw` | Withdraw a pending request |
| `POST /api/payments/{id}/review` | Approve, reject or request changes to the reviewed revision |
| `POST /api/payments/{id}/verify` | Check the original processor outcome without resending |
| `POST /api/demo/deposit` | Post the expected deposit once |
| `POST /api/demo/outcome-control` | Select the simulated outcome for the next approval |
| `POST /api/demo/reset` | Restore the starting scenario for this session |

**Health response**

```json
{"status":"ok"}
```

Sessions expire after 24 hours of inactivity. Workspace reads and payment commands on an expired session return HTTP `401` with `SESSION_EXPIRED`. `GET /api/session` doesn't return 401; it starts a replacement session and reports `"sessionExpired": true`. The client then reloads the workspace and tells the user the session expired.

When funds are short, the workspace marks the payment unaffordable and the UI disables **Approve & send**. The server stays authoritative: if the balance changes before an approval commits, it declines with `409 INSUFFICIENT_FUNDS` and the payment stays pending.

---

## Data model

```ts
type PaymentStatus =
  | "PENDING_APPROVAL" | "CHANGES_REQUESTED" | "WITHDRAWN" | "REJECTED"
  | "PROCESSING" | "UNCERTAIN" | "COMPLETED" | "FAILED";

type Rail = "ACH" | "WIRE";
type DueClassification = "OVERDUE" | "DUE_TODAY" | "DUE_SOON" | "NONE";
```

Each payment has a current revision and a history of earlier revisions and decisions. Monetary amounts use Java `BigDecimal` and PostgreSQL `NUMERIC(14,2)`. The default business time zone is `America/Los_Angeles`.

The ledger records the opening balance, posted deposits, reservations, settlements and releases. The initial $85,000 balance excludes the expected $40,000 deposit. Two $25 wire fees and one $0.50 ACH fee bring the three pending requests to $92,550.50.

---

## Product and engineering decisions

| Decision | Reasoning |
|---|---|
| Sarah can submit without seeing the balance | She needs to report what the business owes, even if the cash won’t arrive until later. |
| David returns corrections to Sarah | The person approving an invoice shouldn’t silently change the amount. Sarah’s original submission stays in the history. |
| Warn on matching invoices | Reusing an invoice reference can be intentional. Sarah can review the prior payment before proceeding. |
| Reuse the operation key on retry | A lost response should never cause a second debit. |
| Pin approval to a revision | If Sarah submits a correction while David still has the old version open, he has to review the new amount before approving it. |
| Reserve funds at approval | Two requests can each be affordable on their own and still exceed the balance together. |
| Keep funds reserved while confirmation is pending | A timeout doesn’t tell us whether the vendor was paid. A confirmed failure releases the funds. |
| Deploy one application | I could test the workflow end to end with just the app and PostgreSQL. |

---

## External API decision

I wanted reviewers to reproduce a payment failure or lost confirmation on demand. Relay simulates the bank and processor internally, so there are no API keys to configure.

To try it, reset the demo as David, choose **Lost confirmation · Payment succeeded** in **Demo scenarios** and apply it to the next approval. Approve a payment, then open **Exceptions → Check payment status**. The payment completes without another debit.

---

## Security and known limitations

| Limitation | Impact | Future solution |
|---|---|---|
| Demo role switcher | A visitor can act as either user in their session. | Authenticate each user and assign permissions by company and role. |
| Session-specific sample data | The demo models two perspectives within one browser session. | Support separately authenticated users in a shared company workspace. |
| Simulated banking core and processor | Outcomes demonstrate the workflow but provide no proof of bank settlement. | Integrate a bank sandbox and reconcile processor events against ledger entries. |
| Illustrative fees and delivery estimates | Actual cutoffs and settlement times vary. | Use provider schedules, banking calendars and negotiated fees. |

---

## Kiro spec-driven workflow

I used Kiro to work through the payment rules before implementation. One question that changed the requirements was whether Sarah should see a low-balance warning. Even a warning might discourage her from submitting an invoice David needs to know about.

- **[Requirements](.kiro/specs/relay-payment-workflow/requirements.md)** · User roles, acceptance criteria and financial rules.
- **[Design](.kiro/specs/relay-payment-workflow/design.md)** · API contracts, state transitions, transaction boundaries and error handling.
- **[Tasks](.kiro/specs/relay-payment-workflow/tasks.md)** · Incremental implementation, tests and review checkpoints.

## AI collaboration

- **[Summary](docs/ai-collaboration/README.md)** · Kiro was my primary development environment. I used ChatGPT for discovery, prototypes, prompt refinement and documentation, and Codex for independent review, verification and release preparation.
- **[Session timeline](docs/ai-collaboration/collaboration-log.md)** · The Kiro export covers the first 19 development turns through 14:47 UTC on December 26, 2026. The hooks recorded 18 of those prompts and their stops. A local Node startup failure prevented capture of the first prompt.
- **[Automatic capture](.kiro/hooks/relay.json)** · Four additional prompts on December 27 UTC covered documentation, usability improvements, review and fixes. One has no recorded stop. Through 07:33 UTC that day, the [capture script](scripts/capture.mjs) logged 47 events in total, including 22 development prompts, 21 development stops and two setup pairs. Stop events contain no reply text.
- **[Selected exchanges](docs/ai-collaboration/selected-exchanges.md)** · Six discussions show how I handled scope, account visibility, stale approvals and issues found in review. Raw exports and machine-specific logs stay private.

## Deployment and rollback

GitHub Actions validates each push to `main`: backend tests, frontend checks and a Docker build. Railway performs the deployment. It builds the root [Dockerfile](Dockerfile) from `main`, and its **Wait for CI** setting holds the deploy until the GitHub Actions run passes. Spring Boot serves the compiled React frontend and API from one origin. The production profile receives PostgreSQL connection settings through Railway service references. The health check is `/api/health`.

For rollback, check that the previous application version can run against the current schema. If compatible, revert the offending commit; once CI passes, Railway deploys the revert. If a migration broke compatibility, plan a corrective migration before switching versions. Reverting code alone leaves the database unchanged.

---

## What I’d do next

I’d sit down with an accountant and a business owner and watch them work through a week’s worth of invoices. I’d want to see how they decide what can wait and how often a correction still requires a phone call. That would tell me whether to spend more time on the queue or on the handoff between them.

Before handling real money, I’d add separate user accounts and company-level permissions, then connect a bank sandbox. The first reconciliation case I’d test is a payment confirmation that arrives after David has already checked the status.

---

## Disclaimer

Relay is a demonstration built for the Nymbus hiring exercise. It is unaffiliated with Nymbus products and cannot transfer funds. Use fictional data only.
