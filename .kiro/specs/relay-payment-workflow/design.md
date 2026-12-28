# Design Document

## Overview

Relay is a React single-page application served by a Spring Boot backend from one origin, deployed as a modular monolith on Railway with PostgreSQL, containing an in-process simulated banking core and an append-only minimal ledger. The design goal is financial correctness with the smallest possible mechanism: one derived cash position per demo session, one explicit payment state machine, operation-identity-based idempotency, revision-token-based review decisions, and deterministic simulated processing with predetermined uncertain-outcome resolution.

### Key decisions

1. **Modular monolith, one deployable.** Domains live as packages with explicit interfaces; the simulated banking core is a component inside the application. No message broker, no microservices, no outbox — nothing in the requirements justifies them.
2. **Append-only ledger, derived balance, no stored mutable balance.** Available Balance is computed from immutable entries using the Requirement 5.3 definition — opening balance plus posted inflows minus settled debits minus active reservations — which makes every financial rule checkable by replay and gives idempotency and exclusivity guarantees via unique constraints rather than application discipline.
3. **One global lock order: session cash-position row first, payment row second**, for every transaction that needs both. Consistent ordering removes circular wait among these locks as a mechanism; correctness never depends on that claim alone, because every mutation is also guarded by state checks and ledger uniqueness constraints inside one transaction.
4. **Idempotency by operation identity with stored-outcome replay.** Every mutating endpoint accepts an operation key; retries replay the stored outcome — including business declines — and never re-execute domain logic or authorize anything the original attempt did not.
5. **Review decisions carry a revision token.** Approve / reject / request-changes commands include the revision the Approver reviewed; the backend rejects mismatches as stale with no mutation.
6. **Simulated processing with persisted, atomically-created jobs and predetermined outcomes.** Rails differ only in fee and duration; the Outcome Control fixes both the outcome of the next approved payment and, for uncertain outcomes, the result the Verification Action later retrieves.
7. **Per-tab Role Perspective with server-side authorization on every request.** Perspective travels with each request; the server validates it, authorizes the command, and assembles the role-scoped response.
8. **Server-side demo session cookie with 24-hour inactivity expiry** measured from user-initiated activity, transactional reset, and per-session processing-job cancellation.

### Stack confirmation and challenges

Your stack is adopted with two adjustments you already endorsed (single-origin deployment, selective property-based testing). Remaining notes:

- **shadcn/ui pulls in Radix primitives and class-variance-authority beyond hand-rolled Tailwind.** For a two-role workspace the component count is small, but it buys accessible primitives (dialogs, selects, badges, toasts) that materially raise polish-per-hour. Kept.
- **Playwright stays scoped to one deterministic smoke journey.** Behavioral depth lives in backend integration tests that run in seconds; Playwright verifies wiring and UX, not financial logic.
- **One challenge to your idempotency framing:** storing only "the current payment state" as the replay result would silently turn a replayed decline into a later success after conditions change. The design therefore stores the original outcome envelope and returns it verbatim, with the current resource representation attached as informational data. This preserves both your no-regression rule and your rule that a lost-response decline must not later authorize the payment.

Everything else — Java 21, Spring Boot, Maven Wrapper, PostgreSQL with Flyway, React/TypeScript/Vite, Tailwind, Lucide, JUnit/Mockito, Vitest, jqwik (selectively), GitHub Actions, Railway — is used as given.

## Architecture

The system is a modular monolith: one Spring Boot deployable containing the payment, review, ledger, banking-core, processing, and demo domains as packages with explicit interfaces, plus one React SPA bundled into that deployable's static resources and served from the same origin. Dependency direction always points inward toward the ledger, which nothing but the banking core writes.

## Components and Interfaces

### Component diagram

```mermaid
flowchart TD
  subgraph SingleOrigin["Spring Boot deployable (Railway)"]
    subgraph SPA["React SPA served from /static"]
      UI[Workspace UI: list, detail pane, summaries, demo controls]
      API[API client: fetch wrapper with idempotency keys, revision tokens, perspective header]
    end
    RS[REST API layer: perspective resolution, role-scoped DTO assembly, error mapping]
    PAY[Payment module: requests, revisions, state machine]
    REV[Review module: decisions, reasons, stale-revision guard]
    LEDGER[Ledger module: append-only entries, derived balance]
    CORE[Simulated banking core: atomic reserve/settle/release/post-inflow]
    PROC[Processing module: persisted jobs, rail timing, outcome control, verification]
    DEMO[Demo module: sessions, seeding, reset, expiry, controls]
  end

  DB[(PostgreSQL via Flyway)]

  UI --> API
  API --> RS
  RS --> PAY
  RS --> REV
  RS --> PROC
  RS --> DEMO
  REV --> CORE
  PROC --> CORE
  CORE --> LEDGER
  PAY --> DB
  REV --> DB
  LEDGER --> DB
  PROC --> DB
  DEMO --> DB
```

### Domain boundaries and component responsibilities

- **Payment module** owns Payment Request aggregates: identity, amount, rail, invoice number, note, due date, and the ordered list of Revisions — each revision capturing the vendor and all submitted content immutably — with exactly one current pointer. Commands: `submitPayment` (idempotent), `appendRevision`, `withdraw`; queries for lists, details, duplicate matches. It does not know about money movement.
- **Review module** owns review decisions: approve, request changes, reject, each with a required reason and a revision token. It validates transitions jointly with the Payment state machine and calls the banking core only after all guards pass.
- **Ledger module** owns the append-only entry table and the derived-balance computation. Read-only balance queries plus uniqueness constraints; only the banking core writes entries.
- **Simulated banking core** is the transactional façade for money movement: `reserve(sessionId, paymentId, totalCommitment)`, `settle(paymentId)`, `release(paymentId)`, `postInflow(sessionId, amount)`. Each opens one transaction, locks the session cash-position row first, appends exactly one entry, and returns the new derived balance. No accounting concepts exist beyond these operations.
- **Processing module** owns persisted processing jobs and simulated rail execution: job creation (inside the approval transaction), a scheduler that completes due jobs, outcome-control consumption, the Approver-only verification command, and job cancellation on reset.
- **Demo module** owns session lifecycle (cookie resolution, creation, seeding, activity timestamps, expiry, reset), the deposit control, and the outcome-control store.
- **REST API layer** owns request parsing, perspective resolution, idempotency replay, role-scoped response assembly, and error mapping. Domain modules never see HTTP concerns.

## Payment lifecycle and revision management

### State machine

```mermaid
stateDiagram-v2
  [*] --> PENDING_APPROVAL: submit (valid fields)
  PENDING_APPROVAL --> PROCESSING: approve (reservation + job committed atomically)
  PENDING_APPROVAL --> CHANGES_REQUESTED: request changes (reason)
  PENDING_APPROVAL --> WITHDRAWN: withdraw (preparer)
  PENDING_APPROVAL --> REJECTED: reject (reason)
  CHANGES_REQUESTED --> PENDING_APPROVAL: resubmit (new revision)
  PROCESSING --> COMPLETED: confirmed success
  PROCESSING --> FAILED: confirmed failure
  PROCESSING --> UNCERTAIN: uncertain outcome
  UNCERTAIN --> COMPLETED: verification retrieves success
  UNCERTAIN --> FAILED: verification retrieves failure
  WITHDRAWN --> [*]
  REJECTED --> [*]
  COMPLETED --> [*]
  FAILED --> [*]
```

Notes on the machine:

- Approval commits the reservation, the state transition to `PROCESSING`, and the processing job in one transaction; there is no separate `APPROVED` state. The UI labels it "Approved — processing" from commit onward, satisfying Requirement 5.1.
- `WITHDRAWN`, `REJECTED`, `COMPLETED`, `FAILED` are absorbing states; any command against them is rejected with `INVALID_TRANSITION` (Requirements 3.6, 3.7).
- The transition table is data in code (a guarded-transition enum); a single `TransitionGuard` validates every command against current state, actor perspective, and revision token before any domain mutation (Requirements 3.7, 3.8, 3.9).

### Revision management

Revisions are immutable rows capturing the full submitted content at that point: `payment_id`, `revision_number`, vendor code and display name, amount, rail, invoice number, note, due date, submitted_at. Submit creates revision 1; resubmit after `CHANGES_REQUESTED` appends the next revision and advances the pointer inside the same transaction as the transition back to `PENDING_APPROVAL`. History presentation collapses prior revisions behind an expandable summary. Revision numbers strictly increase and never rewind, which is what makes the review-decision token sound. Duplicate matching reads the current revision's vendor and invoice number.

## Financial Ledger and Available Balance

The ledger is one append-only table whose rows are all session-scoped, plus a lock-only cash-position row per session. Amounts are stored as positive magnitudes with type-determined meaning; no entry stores a signed value. Finalization never mutates entries: a reservation is settled or released purely by inserting its settlement or release row, and the derivation reads both.

### Derived balance

`available = SUM(OPENING) + SUM(INFLOW_POSTED) − SUM(SETTLEMENT) − SUM(active RESERVATION)`, where an active reservation is a `RESERVATION` row whose payment has neither a `SETTLEMENT` nor a `RELEASE` row. Released reservations stop subtracting; settled ones keep subtracting through their `SETTLEMENT` row instead. This is the Requirement 5.3 definition — opening plus posted inflows minus settled debits minus active reservations — expressed once, in SQL over the entry table, and used everywhere balance appears: approval checks, the Approver summary, and the projected balance.

Worked regression scenario, to be asserted verbatim in tests: opening $85,000; approving Pacific Equipment's $50,000 wire reserves and subtracts the $50,025 total commitment, leaving $34,975 available; after the payment settles successfully, `SETTLEMENT` = $50,025 replaces the active reservation and available remains exactly $34,975. Money never becomes spendable again by settling.

### Ledger correctness constraints

- `UNIQUE(payment_id)` on `RESERVATION` rows: at most one reservation per payment.
- `UNIQUE(payment_id)` on finalized rows, where `SETTLEMENT` and `RELEASE` share a discriminator: settlement and release are mutually exclusive and at-most-once per payment (Requirement 6.5).
- `UNIQUE(session_id)` on `INFLOW_POSTED` rows: the deposit posts exactly once.
- Insert-only access path in application code; a repository test asserts no update or delete of ledger rows exists in any business command. Reset is the one operation that removes session data, and it deletes whole synthetic rows rather than mutating entries (see the demo section).
- The cash-position row holds no balance value; it exists as the lock target. Storing a mutable balance would create a second source of truth.

### Historical-activity boundary (v3.1 scoping note)

Seeded terminal payments (Completed, Failed, Rejected, Withdrawn) and seeded Changes Requested payments represent activity that precedes the opening-balance snapshot. The $85,000 `OPENING` entry is the post-history balance, so a historical Completed payment's debit is already reflected in it and must never be subtracted again.

- **Historical payments carry no ledger entries and no processing jobs.** Their outcomes exist only as history events: `APPROVED`, `COMPLETED`, or `FAILED` with a detail marker such as `{"historical": true}`, alongside the usual `SUBMITTED`, `CHANGES_REQUESTED`, `REJECTED`, and `WITHDRAWN` events.
- **Scope of the invariants.** The derived-balance formula, the reservation-per-payment and settlement-or-release uniqueness constraints, "confirmed success settles the reservation" (Requirement 7.2), "confirmed failure releases the reservation" (Requirement 7.3), and the processing-job rules apply to in-session financial activity only, meaning payments approved after the session starts (Requirement 9.17). A `COMPLETED` or `FAILED` status therefore does not imply a `SETTLEMENT` or `RELEASE` row.
- **No schema conflict.** No existing constraint requires a `COMPLETED` payment to have a `SETTLEMENT` entry or a `FAILED` payment a `RELEASE`; uniqueness constraints only limit duplicates. No migration is needed. Tests that assert "completed implies settled" must be scoped to payments approved in-session.
- **No active obligations at start.** Seeding creates no jobs and no reservations (Requirement 9.15); the opening derived balance is exactly $85,000, and pending obligations are the three seeded Pending Approval payments only.

### Alternatives considered

- **Stored mutable balance.** Faster reads, but every bug becomes silent divergence between stored and true balance, and idempotency cannot be verified by replay. Rejected at this scale.
- **Double-entry journal.** Would model counterparties, fee expense accounts, and an AP subledger that nothing reads. Rejected as over-modeling.
- **Optimistic versioning with retry loops on the balance.** Correct but adds retry complexity to a path that is naturally serial per session. A single-row lock on the session's cash position gives linearizable approvals within a session with no retry logic, and cross-session contention does not exist by construction. Chosen.

## Data Models

```mermaid
erDiagram
  DEMO_SESSION ||--o{ PAYMENT_REQUEST : seeds
  DEMO_SESSION ||--|| CASH_POSITION : "one lockable row"
  DEMO_SESSION ||--o{ LEDGER_ENTRY : owns
  DEMO_SESSION ||--o{ EXPECTED_INFLOW : "one pending record"
  DEMO_SESSION ||--o{ IDEMPOTENT_OPERATION : "session-scoped keys"
  DEMO_SESSION ||--o| OUTCOME_CONTROL : "consumed once"
  PAYMENT_REQUEST ||--o{ PAYMENT_REVISION : "ordered immutable revisions"
  PAYMENT_REQUEST ||--o{ HISTORY_EVENT : "reasons, outcomes, declines"
  PAYMENT_REQUEST ||--|| PROCESSING_JOB : "created with approval"
  PAYMENT_REQUEST ||--o{ IDEMPOTENT_OPERATION : "via session"
  PROCESSING_JOB ||--o{ LEDGER_ENTRY : "settlement or release"
  DEMO_SESSION {
    uuid id PK
    int generation "bumped on reset"
    timestamptz last_activity_at
    timestamptz created_at
  }
  CASH_POSITION {
    uuid session_id FK
  }
  PAYMENT_REQUEST {
    bigint id PK
    uuid session_id FK
    string status
    bigint current_revision_id FK
    int version
  }
  PAYMENT_REVISION {
    bigint id PK
    bigint payment_id FK
    int revision_number
    string vendor_code
    string vendor_name
    numeric amount "NUMERIC(14,2)"
    string rail
    string invoice_number
    date due_date
    string note
  }
  LEDGER_ENTRY {
    bigint id PK
    uuid session_id FK
    bigint payment_id FK "nullable for balance entries"
    string entry_type "OPENING|INFLOW_POSTED|RESERVATION|SETTLEMENT|RELEASE"
    numeric amount "positive magnitude, NUMERIC(14,2)"
    timestamptz recorded_at
  }
  PROCESSING_JOB {
    bigint payment_id PK "UNIQUE per payment"
    uuid session_id FK
    int generation
    string rail
    string status "PENDING|AWAITING_VERIFICATION|RESOLVED"
    string outcome "SUCCESS|FAILURE|UNCERTAIN"
    string resolution "predetermined for UNCERTAIN"
    timestamptz ready_at
  }
  HISTORY_EVENT {
    bigint id PK
    bigint payment_id FK
    string actor_role
    string kind "SUBMITTED|REVISED|WITHDRAWN|CHANGES_REQUESTED|REJECTED|APPROVED|COMPLETED|FAILED|APPROVAL_DECLINED_FUNDS|RESERVED|SETTLED|RELEASED|OUTCOME_UNKNOWN|RESOLVED"
    string reason
    string detail_json "role-filtered at serialization"
  }
  IDEMPOTENT_OPERATION {
    string session_id PK
    string operation_key PK "composite with session"
    string operation_kind "SUBMIT|REVISE|WITHDRAW|REVIEW|VERIFY|DEPOSIT|RESET|OUTCOME_CONTROL"
    string request_hash
    string outcome_code
    jsonb stored_response
    timestamptz created_at
  }
  OUTCOME_CONTROL {
    uuid session_id PK
    string outcome "FAILURE|UNCERTAIN"
    string resolution "predetermined result for UNCERTAIN"
    boolean consumed
  }
```

Monetary values are `BigDecimal` in Java mapped to `NUMERIC(14,2)`; amounts are validated to positive two-decimal values at the boundary and never pass through floating point. Status enumerations are constrained check-style enums in code with varchar columns.

## Transaction boundaries and concurrent approvals

**Lock order (global):** session cash-position row first, payment row second. Every transaction that needs both acquires them in that order; commands that need only one take just that one, which cannot create a cycle with two-lock transactions. Consistent ordering is the deadlock-avoidance mechanism for these resources; the design does not rely on that alone — each mutation is also guarded by a state check and ledger uniqueness inside the same transaction, so a wrong ordering would surface as a rejected command, never as duplicated money.

Command-by-command boundaries:

- **Approve:** begin → lock cash-position row → lock payment row → validate state `PENDING_APPROVAL`, perspective Approver, revision token current → derive available balance → if sufficient: append `RESERVATION`, insert `PROCESSING_JOB` (`PENDING`, rail timing, outcome from any unconsumed `OUTCOME_CONTROL` claimed now with compare-and-set), insert history events, set status `PROCESSING`, insert idempotent record with success outcome, commit. If insufficient: append the `APPROVAL_DECLINED_FUNDS` history event and the idempotent record with the decline outcome, leave status and ledger untouched, commit — the decline is a business outcome, not a rollback.
- **Withdraw:** begin → lock payment row → validate state, perspective Preparer → set `WITHDRAWN`, history event, idempotent record, commit. No cash lock, no ledger entry.
- **Request changes / reject:** begin → lock payment row → validate state, perspective Approver, revision token → transition, history event with reason, idempotent record, commit. No ledger involvement.
- **Settlement / release (job completion or verification):** begin → lock cash-position row → lock payment row → re-validate state (`PROCESSING` for settlement/failure, `UNCERTAIN` for verification resolution) → append `SETTLEMENT` or `RELEASE` entry, mark job `RESOLVED` and the reservation finalized via its discriminator, history event, commit. Ledger uniqueness makes a repeated completion harmless: the insert fails the unique constraint and the transaction aborts without effect, satisfying Requirement 6.6.
- **Verification:** begin → lock cash-position row → lock payment row → validate state `UNCERTAIN` and perspective Approver → read the job's predetermined resolution → apply settlement or release exactly as above, mark resolved, idempotent record, commit.
- **Deposit:** begin → lock cash-position row → assert no existing `INFLOW_POSTED` entry → append entry, idempotent record, commit. Single lock.
- **Reset:** begin → lock cash-position row → bump the session's workspace generation → delete the session's processing jobs, payments, revisions, history, outcome control, ledger entries, and expected-inflow record (idempotency records are retained) → re-seed the scenario → insert reset idempotent record, commit. Holding the cash lock means any in-flight approval or settlement for this session either committed before reset (and its rows are then deleted with the rest) or waits and afterwards operates on the freshly seeded state where its guards will reject it.

Concurrency resolutions:

- **Approve vs. withdraw (6.2):** the approval takes both locks; the withdrawal takes only the payment lock. Whichever transaction locks the payment row first proceeds; the other re-reads committed state, fails its guard, and receives `INVALID_TRANSITION` carrying the payment's current status. Reservation append happens strictly after all guards, inside the same transaction.
- **Competing review decisions (6.3):** identical mechanism; exactly one commits.
- **Collectively-unaffordable approvals (6.1):** approvals serialize on the cash-position lock; the second recomputes the derived balance after the first commits and takes the declined path. Over-reservation is structurally impossible because balance check and reservation insert share one transaction and one lock.
- **Affordable concurrent approvals (6.7):** serialization is brief and correctness-neutral; both approvals commit because each sees the other's committed reservation reflected in the derived balance and still finds sufficient funds.

```mermaid
sequenceDiagram
  participant D as David (tab A)
  participant API as REST layer
  participant CORE as Banking core
  participant PAY as Payment module
  D->>API: POST /payments/42/review {APPROVE, revisionId: 3, Idempotency-Key}
  API->>CORE: Begin transaction and lock session cash row
  API->>PAY: lock payment 42
  PAY-->>API: status=PENDING_APPROVAL, current_revision_id=4
  API-->>D: 409 STALE_REVISION (stored decline, no mutation)
  Note over D: David re-opens revision 4 and issues a new decision with revisionId 4
```

## Idempotency, replays, and declines

A single `IdempotentOperation` mechanism serves every mutating endpoint: submit, revise, withdraw, review, verify, deposit, outcome control, and reset. Perspective selection is purely client-side state carried per request, so it has no endpoint and no idempotency key.

- **Key scope:** uniqueness is `(session_id, operation_key)`. Keys generated by the SPA are UUIDs; cross-session reuse of the same UUID cannot collide and cannot leak an outcome across sessions (Requirement 10.1).
- **Simultaneous duplicates of one key (conflict-safe claiming):** every mutating command runs under `READ COMMITTED` and begins by claiming the operation with `INSERT ... ON CONFLICT (session_id, operation_key) DO NOTHING` inside the command transaction. A claimed row means this transaction owns the operation before any domain mutation runs; the claim, the domain mutations, and the stored outcome commit atomically or not at all. When the insert affects zero rows, the conflicting row's owning transaction has already committed or aborted (PostgreSQL's conflict handling waits for that outcome), so the stored row is visible and the loser returns the identical stored outcome — no uniqueness-violation recovery inside a live transaction. In the residual window where the owner has not yet committed, the claim blocks until it does; if it aborts, the claim succeeds and the command executes normally.
- **Request identity validation:** the stored `request_hash` covers the operation kind, the target resource identifier (payment path id where applicable), and the payload. Replay under a key whose hash differs — wrong endpoint, wrong payment, changed payload — returns `409 IDEMPOTENCY_CONFLICT` and executes nothing.
- **Replay semantics:** the stored row holds the original outcome envelope — status code, outcome code, and the role-scoped resource snapshot taken at completion — and is returned verbatim on any later replay of that key with the same request hash. The response additionally carries the resource's current representation under a separate `current` field, informational only. Consequences: a replayed approval that succeeded returns the success envelope (never a second reservation); a replayed declined approval returns the decline envelope even after the deposit arrives — the retry does not authorize anything, and David must issue a new decision under a new operation key after reviewing the updated balance (Requirement 6.9); a replayed review returns the payment's then-state while `current` shows its progressed state, so nothing regresses (Requirement 6.4).
- **Payload mismatch:** replay with a different `request_hash` returns `409 IDEMPOTENCY_CONFLICT` and executes nothing.
- **Authorization on replay:** replay re-resolves the request's perspective and re-checks role permissions before returning the stored outcome; a Preparer-perspective replay of an Approver command returns `403 FORBIDDEN_ROLE` rather than the stored Approver-scoped payload, which also keeps role-filtered snapshots from leaking.
- **Declines vs. transient failures:** business declines — validation errors, stale revision, invalid transition, insufficient funds — are committed outcomes recorded in the idempotent store and replayed as-is. Transient technical failures (connection loss, timeout before commit) leave no stored record; retrying the same key then executes the command fresh, which is safe precisely because the original attempt committed nothing.
- **Client retry policy:** the SPA retries transport failures only, always with the same operation key; it never retries business declines automatically.

## Stale revision protection

Review commands include `revisionId` taken from the payment detail the Approver is viewing. The Review module compares it to `current_revision_id` under the transaction's payment-row lock before any state or ledger mutation; a mismatch commits a stale-decline idempotent outcome and returns `409 STALE_REVISION` with a message pointing to the current revision (Requirements 3.9-3.10). The check and the mutation share one transaction and one lock, so no resubmission can slip between check and apply. The UI surfaces stale responses as an inline banner that refreshes the detail pane to the current revision rather than a dead-end error.

## Asynchronous processing and uncertain outcomes

- The processing job row is created inside the approval transaction together with the reservation and state transition; a crash immediately after commit cannot leave a reserved payment without a job, because they are one commit (Requirement 7.1 timing: wire ≈ 3s, ACH ≈ 8s, stored as `ready_at`). Jobs are optional until approval: no payment carries a job row before its approval commits.
- **Job statuses:** `PENDING` (awaiting automatic execution), `AWAITING_VERIFICATION` (uncertain outcome awaiting the Approver's verification), `RESOLVED` (settled or released). Only `PENDING` jobs are eligible for scheduler execution and restart recovery; `AWAITING_VERIFICATION` jobs are resolved exclusively by the verification command.
- **Restart recovery:** at startup the Processing module scans `PENDING` jobs of the current generation only and re-registers them with the scheduler; due jobs execute with the same guarded transaction as normal completion. Because completion is ledger-uniqueness-guarded, a job that partially executed before a crash settles or releases at most once; a duplicate completion attempt aborts harmlessly (Requirement 6.6).
- **Outcome predetermination:** the outcome-control row stores `outcome` and, for `UNCERTAIN`, its `resolution`. Approval claims an unconsumed control with a compare-and-set inside its transaction, only on the successful (sufficient-funds) branch; a declined approval, a stale decision, or a cancelled dialog never reaches the claim, so the control stays intact. The claimed values are written onto the job and the control reverts to normal processing (Requirement 9.6). Default outcome with no control is confirmed success (Requirement 9.5).
- **Uncertain flow:** the due job transitions the payment to `UNCERTAIN`, records the outcome-unknown history event, and moves itself to `AWAITING_VERIFICATION` with its resolution intact. No timer resolves it; only the Approver's verification reads the stored resolution and applies settlement or release exactly once (Requirements 8.1-8.2, 7.7). Verification is perspective-checked to Approver (Requirement 8.4).
- **Reset during processing:** reset bumps the session generation and deletes the session's jobs in its transaction, so no timer from the prior scenario can fire against restored payments; a late-firing job whose generation no longer matches is ignored, and any in-flight command operating under the cash lock reset holds runs its guards against the re-seeded state where they fail (Requirement 9.8).

## Demo session isolation, reset, and expiration

- Session identity is an opaque UUID in an `HttpOnly` cookie scoped to the single origin. Every query is session-scoped by a mandatory repository filter; cross-session access is impossible by construction (Requirement 10.1), and reset of one session never touches another (Requirement 10.2).
- Creation happens only when no valid session resolves from the cookie (Requirements 10.1, 9.10): seeding inserts the cash-position row, `OPENING` entry ($85,000), the unposted expected-inflow record ($40,000), the 27 seeded payments (the three Pending Approval payments attributed to the Preparer with distinct invoice numbers, plus two Changes Requested, 15 Completed, three Rejected, two Failed, and two Withdrawn Historical Payments using the twelve Preapproved Vendors, due dates computed relative to the business date, reasons on Changes Requested and Rejected payments, and history events only, with no ledger entries, jobs, or reservations for them; see the historical-activity boundary), submitted history events, and the $92,550.50 / $7,550.50 shortfall figures fall out of the derived-balance query (Requirement 9.1-9.2).
- **Activity and expiry:** `last_activity_at` is refreshed only by user-initiated requests — mutations and explicit user-triggered workspace loads — never by background polling or perspective headers. A scheduled sweeper and an access-time guard expire sessions idle beyond 24 hours; an expired cookie yields a newly seeded session plus a `sessionExpired` flag the UI surfaces as a notice (Requirements 9.10-9.11).
- **Reset and stale commands:** each Demo Session carries a monotonically increasing workspace generation. Reset bumps the generation, deletes the session's payments, revisions, history, processing jobs, ledger entries, expected-inflow record, and outcome control, and re-seeds the exact 27-payment scenario — all under the cash lock in one transaction. Idempotency records are retained across reset: replaying a pre-reset key returns its stored outcome (whose target resource no longer exists) rather than executing afresh, and Reset itself stays idempotent across the boundary because its own key replays the stored reset outcome while a new deliberate reset uses a new key and bumps the generation again. Commands and scheduler callbacks capture the generation at start and validate it against the session's current generation under the transaction's locks; a mismatch rejects the command as stale (`409 INVALID_TRANSITION` over a missing-current-generation resource surfaces as `404 NOT_FOUND` for the client's tab state). Jobs from earlier generations are therefore inert even if a timer fires late.
- **Reset and append-only reconciliation:** within a session's lifetime, ledger rows are strictly insert-only — no business command updates or deletes them, including finalization: a reservation is finalized purely by the existence of its settlement or release row, never by mutating the reservation entry. Reset deletes the session's synthetic rows wholesale and re-seeds (see the generation mechanism above) rather than writing compensating entries. The ledger is one shared table whose every row is session-scoped by a mandatory `session_id` column and unique indexes scoped per session; per-session tables do not exist.
- Deposit, outcome, and reset controls write only through Demo-module endpoints, role-guarded to the Approver perspective and rendered in a visually separated panel (Requirements 9.12-9.13).

## Role perspectives, enforcement, and API filtering

- **Per-tab perspectives:** each tab holds its Role Perspective in its own client-side state and sends it as a request header (`X-Relay-Perspective`) on every call; no server endpoint mutates or stores a perspective. The session cookie is shared, so tabs share one workspace; the perspective is per-request, so Sarah and David can operate simultaneously in different windows without disturbing each other's view (Requirement 4.6). The server never trusts the header beyond validating that it names one of the two demo roles — both roles are simulable within the session by design.
- **Distinction from production authentication:** this is an explicitly simulated role experience. A production deployment would bind the Preparer and Approver authorities to authenticated principals with server-held credentials and session-bound identity; Relay substitutes a per-request simulated perspective for that binding while keeping authorization checks, command guards, and response filtering fully server-side. The design keeps that substitution at one seam — perspective resolution in the REST layer — so replacing it with real authentication touches nothing else.
- **Response assembly:** the REST layer's mapper serializes role-specific DTOs. The Preparer payload contains payment content, status, fees, per-payment history events, and due-date classification — and never ledger entries, reservation amounts, balances, inflows, shortfall aggregates, projections, insufficient-funds reasons, or demo controls. Those exist only in Approver-perspective DTOs and history serialization (Requirements 4.2-4.4, 9.13, 11.7). `APPROVAL_DECLINED_FUNDS` events serialize their financial detail only for the Approver; the Preparer's history omits the event kind entirely.
- **Preparer history allow-list (v3.1):** the Preparer's history exposes only the non-financial lifecycle kinds `SUBMITTED`, `REVISED`, `WITHDRAWN`, `CHANGES_REQUESTED`, `REJECTED`, `APPROVED`, `COMPLETED`, and `FAILED`, and never their `detail_json`. `RESERVED`, `SETTLED`, `RELEASED`, `APPROVAL_DECLINED_FUNDS`, `OUTCOME_UNKNOWN`, and `RESOLVED` stay Approver-only, so Requirements 4.2 and 4.4 are unchanged. In-session approval and processing outcomes emit `APPROVED` and `COMPLETED`/`FAILED` in addition to their financial events, so historical and in-session payments read the same to the Preparer. `APPROVED` carries no reservation amount.
- **Command guards:** the TransitionGuard enforces preparer-only submit/revise/withdraw, approver-only decisions and verification, and approver-only demo controls (Requirements 3.8, 8.4, 9.13).

## REST API Contracts

JSON over HTTPS, single origin, session-cookie scoped, camelCase field names throughout payloads and errors. This table reflects the delivered implementation; see "Implementation reconciliation" below for what changed from the original contract.

Every request except `GET /api/health` and `GET /api/session` carries the `X-Relay-Perspective` header (`PREPARER` or `APPROVER`). Every mutating request also carries an `Idempotency-Key` header and a positive integer `generation` in the body, taken from the workspace the action started in.

| Method and path | Purpose | Body or query | Perspective |
| --- | --- | --- | --- |
| `GET /api/health` | Liveness check for hosting; creates no session | none | none |
| `GET /api/session` | Initialize or reconnect the Demo Session once at app load; returns `{generation, sessionExpired}`. The session id travels only in the `HttpOnly` cookie | none | none |
| `GET /api/vendors` | The twelve preapproved vendors | none | both |
| `GET /api/workspace` | Role-scoped payments, summaries, due-date groups and demo state | query: `q`, `status`, `due`, `rail`, `sort` | both |
| `POST /api/payments/duplicate-check` | Pre-finalization duplicate screen (informational, not idempotent) | draft, optional `excludePaymentId` | preparer |
| `POST /api/payments` | Submit payment | draft, `generation` | preparer |
| `POST /api/payments/{id}/revisions` | Resubmit corrected payment | draft, `baseRevisionId`, `generation` | preparer |
| `POST /api/payments/{id}/withdraw` | Withdraw pending payment | `revisionId`, `generation` | preparer |
| `POST /api/payments/{id}/review` | Approve, request changes or reject | `action` (`APPROVE`, `REQUEST_CHANGES`, `REJECT`), `revisionId`, `reason` (required except for `APPROVE`), `generation` | approver |
| `POST /api/payments/{id}/verify` | Retrieve uncertain-outcome result | `generation` | approver |
| `POST /api/demo/deposit` | Post expected inflow once | `generation` | approver (demo surface) |
| `POST /api/demo/outcome-control` | Set next-outcome simulation | `mode` (`NORMAL`, `FAILURE`, `UNCERTAIN_SUCCESS`, `UNCERTAIN_FAILURE`), `generation` | approver (demo surface) |
| `POST /api/demo/reset` | Restore seeded scenario | `generation` | approver (demo surface) |

The draft is `{vendorCode, invoiceNumber, amount, rail, dueDate, note?}`.

Request ordering for mutations: authorization first (a refused role stores nothing), then idempotent replay if the key already has a stored outcome (regardless of generation, including across resets), then generation presence (a missing or invalid generation is a `400` that is not stored and does not consume the key), then the claim, the locks, and the generation comparison under those locks.

Response shapes:

- **Workspace payload (v3.1 additions):** each payment carries a display reference (`RLY-<paymentId>`), current revision identity and number, revision summaries and role-filtered history, and, for the Approver perspective only, `possibleDuplicates` identifying matching payments (Requirement 2.10), `projectedAvailableBalance` and `affordable`. The payload also carries `businessDate`, `businessZone` (America/Los_Angeles), `sessionGeneration` and `statusCounts`. The Approver summary carries `availableBalance`, `pendingObligationsTotal`, `pendingCount`, `expectedInflow`, `fundingGap`, `shortfall`, `surplus` and `nextOutcome`; predetermined uncertain results appear only in the Approver's `demo.pendingResolutions`. Workspace amounts are JSON numbers with two decimal places; the client formats USD itself and never computes authoritative figures.
- **Replays** return the stored body verbatim with `replayed: true` and `current`, the payment's present role-scoped representation (or `null`).
- **Duplicate preflight returns `200` with a `warnings` array** describing each matched payment (vendor, invoice number, status, link identifier); absence of matches yields an empty array. It is informational, never a conflict.
- **Payment mutations** (`submit`, `revisions`, `withdraw`, `review`, `verify`) return the affected payment's role-scoped representation plus the idempotent outcome envelope, so the client refreshes from one authoritative payload.
- **Non-payment mutations** return their natural resource: deposit returns the Approver's updated financial summary and inflow state; outcome control returns the stored control; reset returns the freshly seeded, role-scoped workspace. All idempotent endpoints echo `operationKey` and `outcomeCode` for client-side reconciliation.

## Error Handling

A single envelope everywhere: `{ "code": "STALE_REVISION", "message": "...", "details": { ... } }`, with field errors under `details.fieldErrors`.

- `400 VALIDATION_ERROR` — missing/invalid fields (Requirements 1.2, 1.3).
- `403 FORBIDDEN_ROLE` — perspective not permitted for the command, including replay.
- `409 STALE_REVISION` — superseded revision referenced (Requirement 3.10).
- `409 INVALID_TRANSITION` — action invalid for current state, terminal or raced (Requirements 3.7, 6.2, 6.3).
- `409 INSUFFICIENT_FUNDS` — declined approval attempt, Approver-perspective only; the payment remains pending (Requirement 5.2). This code is never serialized into any Preparer-perspective payload.
- `409 IDEMPOTENCY_CONFLICT` — reused operation key with a different request hash.
- `409 STALE_WORKSPACE` — the request's `generation` no longer matches the session (a reset happened in another tab); `details.currentGeneration`; nothing is mutated.
- `400 VALIDATION_ERROR` with `details.fieldErrors.generation` — a new mutation without a positive integer generation; not stored, key not consumed.
- `401 SESSION_EXPIRED` — workspace read or mutation on a session idle for more than 24 hours or already swept. `GET /api/session` never returns this; it starts a replacement session and reports `sessionExpired: true`.
- `404 NOT_FOUND` — no or malformed session cookie, or a resource outside the session's scope; indistinguishable from nonexistence, which doubles as an isolation guarantee.

`INSUFFICIENT_FUNDS` details carry `availableBalance`, `totalCommitment` and `shortfall` as decimal strings. This is the only place monetary values are strings.

## Frontend architecture, state management, and UX

- **Stack:** React 18 + TypeScript + Vite (dev server proxies `/api` to the backend), Tailwind CSS, shadcn/ui primitives, Lucide icons.
- **Server state:** TanStack Query owns workspace data. Query keys are `['workspace', perspective, filters]` — perspective is part of the key, so each tab's cache is isolated per Role Perspective and switching perspective or acting in the other tab never serves one role's payload to the other (Requirements 4.6, 4.2). Filters live in the URL (`?q=&status=&due=`), surviving refresh and tab duplication (Requirements 9.9, 11.3, 11.8).
- **Synchronization without WebSockets:** after every successful workspace mutation, the acting tab broadcasts a same-origin `BroadcastChannel` message carrying only an invalidation signal — `{ type: "workspace-invalidated", generation }` — never any workspace or financial data. Receiving tabs invalidate their own perspective-scoped workspace query and refetch their own authorized representation from the API (Requirements 4.6, 4.2). On top of that, the workspace query polls at a lightweight interval (≈1.5s) while any visible payment is in `PROCESSING` or `UNCERTAIN`, and `refetchOnWindowFocus` lets a backgrounded tab catch up on focus; together these cover cross-tab changes and asynchronous outcomes without manual refresh (Requirement 11.6). Polling requests carry the perspective header but never refresh session activity.
- **Confirmation binding:** the approval dialog captures `revisionId` at the moment it opens from the loaded detail and sends exactly that value; background refreshes may update list data behind the dialog, but the dialog never rebinds silently, so a stale confirmation surfaces as the designed `STALE_REVISION` banner (Requirement 3.10).
- **Local UI state:** selected payment id and expanded-revision flags only; no global client store. Switching Role Perspective clears the selection, closes open dialogs, and drops other role-specific UI state while keeping the tab's perspective (Requirement 4.8).
- **Session initialization:** the SPA issues a single `GET /api/session` before any other request so concurrent first-load queries cannot create competing sessions (Requirement 11.25). New tabs default to the Approver perspective; both role choices are always visible in the header (Requirement 4.7).
- **Visual design and layout (v3.1):** Evergreen theme (navy header, mint logo, emerald actions, light background, joined summary strip, avatars, selection state, badges); no theme or layout selectors (Requirement 11.13). Desktop list beside sticky detail with a sticky action bar for short screens; full-screen mobile detail with back navigation (Requirements 11.21-11.22).
- **Views and list controls:** Preparer default is All payments with Changes Requested first and clickable counts (Changes requested, Pending approval, Overdue outstanding only, Completed). Approver default is Needs approval. Tabs and Exceptions (Rejected, Failed, UNCERTAIN) follow Requirement 11.16. List controls: search (vendor, invoice, `RLY-<id>`), method filter, due filter, and sort (Priority, Newest, Due first, Highest amount, Lowest amount), with filters and list position preserved (Requirements 11.14-11.17).
- **Formatting and labels:** all money is parsed from API decimal strings and formatted as USD with thousands separators and two decimals; due text distinguishes "Overdue (n days)", "Due today", and "Due within 7 days" from API business dates (Requirements 11.19-11.20). The UNCERTAIN status is labeled "Confirmation pending" everywhere customer-facing via one display-label mapping; enum names and API contracts are unchanged (Requirement 11.23).
- **Intro and Demo guide:** a dismissible first-visit introduction and a reopenable "Demo guide"; content is role-safe (financial content, demo controls, and funding explanations only for David) and describes only functionality available in the current build (Requirement 11.24).
- **Forms and dialogs:** the new payment form requires explicit vendor selection from the twelve preapproved vendors, shows due-date shortcuts, fee, and total, has no drafts, and preserves input through duplicate inspection and Go back. The submission operation key is created when the form submission begins and is reused across Submit anyway and unresolved retries; a deliberately new form gets a new key (Requirements 1.10-1.13, 2.9). The correction form shows David's reason and "Version n → Version n+1" with prior versions in expandable history (Requirement 3.14). Request changes and Reject use a multiline reason capped at 500 characters; Reject states finality; Withdraw is confirmed and final (Requirements 3.11-3.13). Review and withdrawal dialogs bind to the displayed revision; a stale or invalid-state response refreshes to the current revision without mutation (Requirement 3.15).
- **Increment gating:** each increment shows only controls backed by working APIs (Requirement 11.26).
  - Increment 1 (Tasks 1.6/1.7): Sarah submit, resubmit, withdraw; David request changes and reject. No Approve button, available-balance card, shortfall or surplus banner, payment-impact projection, or Demo scenarios button. David's summary shows only API-backed figures: the awaiting-approval total including fees with its count, and the unposted expected deposit.
  - Increment 2 (Tasks 2.2/2.4): Approve & send with a confirmation listing vendor, invoice, revision, method, fee, total, and remaining funds (Requirement 5.5); three summary cards, dynamic shortfall or surplus banner, and the selected-payment projection (Requirement 11.27); the Demo scenarios button with the deposit control, acting immediately and once (Requirements 9.18-9.19).
  - Increment 3 (Tasks 3.2/3.3/3.4): the Demo scenarios panel adds the Next Payment Simulation (Normal processing default; Payment failure; Lost confirmation → succeeded; Lost confirmation → failed) consumed only on the next successful approval, and Reset with confirmation (Requirements 9.20-9.21); Exceptions surfaces Confirmation pending with David's "Check payment status" retrieving the existing result exactly once (Requirement 8.6); the predetermined result is shown only inside the simulation panel until verification (Requirement 9.22). The panel explains that only the simulator controls these responses and stays separate from payment decisions.

### Visual reference

The v3.1 visual prototype (`Relay-v3.1.html`, kept outside the repository) is the visual source of truth for layout, color, typography, spacing, avatars, badges, and dialogs. It is an offline, in-memory demonstration: its JavaScript, fixtures, timers, and money calculations must not be imported or reproduced in production code. All behavior, calculations, authorization, and data come from the backend APIs.
- **Preparer view:** attention groups (needs attention, awaiting approval, corrections, overdue / due today / due soon — server-classified) with search and status filters; no liquidity data, no demo panel (Requirements 11.7, 9.13).
- **Approver view:** financial summary with available funds, pending obligations, expected inflow, shortfall, and projected available balance for the selected pending payment; dynamic updates through the same query invalidation and polling (Requirement 11.5); demo controls in a visually distinct panel.
- **Layout:** desktop list beside sticky detail pane; narrow viewports use a full-screen detail route (Requirements 11.1-11.2). Detail panes show status badge, collapsed expandable revision history, and the role's next step (Requirement 11.4).
- **Feedback and states:** toasts for action outcomes, inline banners for stale and insufficient-funds responses (Approver only), skeletons for loading, filter-aware empty states, and a retrying error state (Requirements 11.9-11.10).
- **Idempotency plumbing:** the API client generates one operation key per user-initiated action. Double-clicks and transport retries of that same action reuse the identical key — the submit button disables on first press while the action is in flight — so accidental repeats collapse onto one operation identity, while a deliberate new submission generates a fresh key (Requirements 2.7, 2.8).

## Deployment and CI/CD

```mermaid
flowchart LR
  GH[GitHub] --> CI[GitHub Actions]
  CI -->|build SPA + jar| REG[Release artifact]
  REG --> RY[Railway app: Spring Boot serves API + SPA from one origin]
  RY --> PG[(Railway PostgreSQL)]
  USER[Reviewer browser] --> RY
```

- **Build:** CI installs frontend dependencies, runs lint/Vitest/build, copies the Vite `dist` into the Spring Boot static-resources location, then runs `./mvnw verify` to produce a single executable jar. Frontend development continues standalone through Vite with an `/api` proxy.
- **Deploy:** one Railway service plus its managed PostgreSQL; cookie session handling needs no cross-origin configuration. Flyway migrations run at startup. The hosted, isolated synthetic-data demo is a release deliverable (Requirement 10.3).
- **CI jobs:** backend unit + property + integration tests (Testcontainers-managed PostgreSQL provides the database inside the same job — no separately provisioned service container), frontend lint + Vitest + build, and the Playwright smoke journey against the built jar in the CI environment; main-branch deploys publish Railway.

## Testing strategy

Approach selection follows the prework classification: jqwik for behaviors where randomized inputs genuinely strengthen verification (ledger arithmetic and invariants, normalization equivalence classes, classification boundaries and projection arithmetic, lifecycle legality, stale-decision invariance), and deterministic parameterized, integration, controlled-clock, frontend, and end-to-end tests where fixed scenarios verify the same guarantee more reliably.

- **jqwik properties (≥100 iterations each):** ledger derivation equals reference replay and never goes negative; reservation created iff affordable over generated balance/commitment pairs; settlement keeps money deducted (the $85,000 → $34,975 → $34,975 regression also exists as a fixed integration assertion); normalization idempotence and equivalence classes; due-date classification totality and boundaries; projected-balance arithmetic; transition-table legality with absorbing terminals; stale decisions mutate nothing.
- **Parameterized JUnit tests:** amount/invoice validation matrix (positive, two-decimal, blank invoice, optional note); duplicate preflight scenarios including self-revision exclusion and deliberate identical resubmission; role/command authorization matrix; deposit single-post; outcome-control single-consumption across approval sequences; idempotent replay outcomes for every mutating endpoint, including the lost-decline-retry-after-deposit scenario (Requirement 6.9).
- **Testcontainers integration (PostgreSQL):** Flyway migrations; every endpoint's happy path and every error code; concurrent command harnesses — dual approvals affordable (both succeed, 6.7) and collectively unaffordable (exactly one reserves, 6.1), approve-versus-withdraw and decision-versus-decision races converging to one serial outcome (6.2-6.3), simultaneous same-key submissions returning one stored outcome; same-key different-payload conflicts; preparer-perspective payload scanning across scenario matrices asserting no financial field appears (4.2); cross-session isolation and reset non-interference (10.1-10.2); reset round-trip equality with a fresh seed, including jobs canceled mid-processing (9.7-9.8); seeding correctness including the 27-payment scenario, the historical-activity boundary (no ledger entries or jobs for historical payments), and the $92,550.50 shortfall figures; Preparer history allow-list scanning; restart recovery simulating a crash between approval commit and job execution.
- **Controlled-clock tests:** wire/ACH ready-time computation; 24-hour expiry boundaries (return within, return after) and non-extension by background polling (9.10-9.11); uncertain outcomes remaining unresolved absent verification.
- **Vitest:** role-scoped summary rendering, perspective-isolated query keys, filter URL round trip, due-date group rendering, stale-response banner behavior, dialog revision binding.
- **Playwright (smoke):** seeded workspace → duplicate preflight and deliberate continuation → Sarah-blind declined approval → deposit posting → approval completing processing → uncertain outcome and verification → reset, asserting visible statuses at each step.

## Implementation reconciliation

The sections above keep the original design reasoning. Where the delivered implementation differs, this table is authoritative. The REST API contract and error list above were updated in place.

| Original design | Delivered implementation | Why |
| --- | --- | --- |
| Separate Review module (component diagram, responsibilities) | Review decisions, including approval, live in `payment.PaymentLifecycleService` with the shared `TransitionGuard`; approval calls the banking core from there | Decisions share the payment lock, revision check and idempotency claim with withdrawal and resubmission; a separate module added no boundary worth keeping |
| shadcn/ui and Radix primitives | Native `<dialog>` elements and hand-written Evergreen styles; Tailwind utilities and Lucide remain | The approved Evergreen prototype defined every component; native dialogs covered accessibility without new dependencies |
| `GET /api/session` returns session metadata and business date | Returns `{generation, sessionExpired}` only; the business date and zone come from the workspace | The session id stays in the `HttpOnly` cookie, and the workspace already carries the business date |
| Amounts exposed as decimal strings | Workspace amounts are JSON numbers with two decimals; only `INSUFFICIENT_FUNDS` details use strings | The client formats all money itself and never derives authoritative figures, so numbers were sufficient |
| Outcome control accepts `{outcome, resolution}` | Accepts one simulation `mode` | One field maps directly to the four choices in the Demo scenarios panel |
| Polling while `PROCESSING` or `UNCERTAIN` | Polling only while a payment is `PROCESSING`; `UNCERTAIN` changes only through David's explicit verification, which invalidates the workspace | A pending confirmation never changes by itself, so polling it would only add load |
| Workspace loads refresh session activity | Only `GET /api/session` and mutations refresh activity; workspace reads never do | Keeps background polling and focus refetches from extending a session |
| Commands capture the generation at start; stale commands surface as `INVALID_TRANSITION` or `404` | A positive generation is required on every new mutation and compared after the command's locks are held. Reset takes the session's cash-position row `FOR UPDATE`; other commands take it `FOR SHARE`. Stale commands return `409 STALE_WORKSPACE` | Closes the window between the generation check and the mutation, and gives the client a specific code to explain |
| CI runs lint, Vitest, build and the Playwright smoke against the jar, then deploys | CI runs `./mvnw -B verify`, `npx tsc --noEmit`, Vitest, the frontend build and `docker build`. There is no lint step; TypeScript checking stands in for it. The Playwright smoke (`frontend/e2e/smoke.mjs`) runs separately | Kept CI fast and reliable; the smoke journey needs a running app |
| CI builds the release artifact that Railway deploys | Railway builds the root Dockerfile itself and waits for CI to pass before deploying. The Dockerfile builds the SPA into the jar's static resources and runs it under the `prod` profile | Railway's Dockerfile builder and Wait for CI give the same gate without an artifact registry |

Two further implementation details:

- **Disabled versus declined approval.** The workspace marks an unaffordable pending payment `affordable: false`, and the UI disables Approve & send. The server remains authoritative: if funds change before an approval commits, it declines with `409 INSUFFICIENT_FUNDS` and the payment stays pending (Requirement 5.2). The Playwright smoke verifies the disabled control; backend integration tests verify the decline.
- **Hosting configuration.** The port comes from `PORT` (default 8080). The datasource uses `DB_URL`, `DB_USERNAME` and `DB_PASSWORD` when set, otherwise Railway's `PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER` and `PGPASSWORD`. The `prod` profile has no local database defaults and makes the session cookie `Secure`. `GET /api/health` serves the Railway health check.

Final usability pass (Requirements 11.28-11.30), frontend only, with no API or financial-rule change:

- **Insufficient-funds demo tip.** `PaymentDetail` shows it inside the amber impact box only when the selected payment is unaffordable, demo controls exist, and the unposted `expectedInflow.amount` covers that payment's own shortfall (`showDepositTip`). It adds no deposit control.
- **Sarah's landing.** On entering the Preparer perspective the route waits for a workspace request that completed after the entry (refetching once if only older cached data exists), then opens Changes requested with `viewForTab('changes')`, so retained search and filters cannot hide corrections; desktop selects the first row by server order. Any view change by Sarah cancels a pending landing. A per-tab `sessionStorage` flag records that the landing ran or that Sarah navigated herself, so refreshes, polling and reloads never redirect her; switching from David re-arms it. The payment list is keyed by perspective, so an unfinished search debounce from one role is discarded on a switch.
- **Detail layout.** Decision actions sit after the payment impact and before the history, with slightly tighter detail spacing. At 1440×900 they are visible without page scrolling, including the insufficient-funds state; at 1366×768 a short page scroll remains, because the panel starts too low to fit without removing financial figures.

## Correctness Properties

Each property below is a retained correctness guarantee with its requirement traceability and the verification approach chosen for it during prework and your selective-property review.

### Property 1: Valid amounts are positive two-decimal USD values

For every input, the submission validator accepts exactly the positive decimals with at most two fractional digits and rejects zero, negative, higher-precision, and blank-invoice inputs. Verification: parameterized JUnit matrix.

**Validates: Requirements 1.3**

### Property 2: Duplicate normalization is idempotent and equivalence-correct

For every generated invoice string, normalize(normalize(s)) equals normalize(s); whitespace- and case-variant inputs share a normalized form; leading-zero or punctuation variants never do. Verification: jqwik.

**Validates: Requirements 2.4, 2.5**

### Property 3: Duplicate matching excludes own revisions and stays workspace-scoped

Matching flags a submission exactly when another payment of the same vendor in the same workspace shares the normalized invoice number, never the submitting payment's own revisions, never other workspaces. Verification: parameterized JUnit plus Testcontainers scenarios.

**Validates: Requirements 2.5**

### Property 4: Submission idempotence is keyed by operation identity, not content

A submission operation repeated any number of times creates exactly one Payment Request; distinct operation keys with identical drafts create distinct requests. Verification: parameterized integration tests including simultaneous same-key calls.

**Validates: Requirements 2.6, 2.7**

### Property 5: The lifecycle admits only permitted transitions and terminals are absorbing

Every (state, command, perspective) triple is accepted only when it belongs to the permitted table with an authorized perspective; terminal states accept nothing; completed payments never re-enter processing. Verification: jqwik over the guard table, plus integration assertions for representative rejections.

**Validates: Requirements 3.1, 3.6, 3.7, 3.8, 7.5, 8.3**

### Property 6: Revisions append monotonically and withdrawal touches no ledger entry

Resubmission sequences strictly increase revision numbers and preserve prior revisions, exactly one revision is current, and withdrawal leaves the ledger entry multiset unchanged. Verification: parameterized integration tests.

**Validates: Requirements 3.3, 3.5**

### Property 7: Stale review decisions mutate nothing

Any review decision referencing a non-current revision fails with a stale outcome and leaves the payment row, revision pointer, history, and ledger byte-identical. Verification: jqwik over generated revision/decision pairs, plus an integration assertion.

**Validates: Requirements 3.9, 3.10**

### Property 8: Preparer payloads never contain financial fields

Across generated workspace mutations, every Preparer-perspective response, embedded history event, and error payload is free of ledger, reservation, balance, inflow, shortfall, projection, insufficient-funds, and demo-control data while still containing amounts and fees. Verification: exhaustive Testcontainers matrix scanning serialized payloads.

**Validates: Requirements 4.2, 4.4**

### Property 9: Reservations are created exactly when affordable

Approval creates a Reservation and leaves Pending Approval if and only if the derived available balance covers the total commitment; otherwise no ledger entry and an Approver-visible decline. Verification: jqwik over generated balance/commitment combinations.

**Validates: Requirements 5.1, 5.2**

### Property 10: The derived balance equals independent replay, never goes negative, and settlement never restores funds

Available balance, computed as opening plus posted inflows minus settled debits minus active reservations, equals a reference fold over the entry list at every prefix, is never negative, and is unchanged across a reservation's settlement ($85,000 → $34,975 → $34,975 for the $50,025 wire commitment). Verification: jqwik, with the worked wire scenario as a fixed regression integration test.

**Validates: Requirements 5.3, 9.2, 9.3**

### Property 11: Races converge to exactly one serial outcome and affordable approvals both succeed

Concurrent approve/withdraw, decision/decision, and approve/approve pairs commit to exactly one serial outcome, never both effects; active reservations plus settled debits never exceed opening plus posted inflows; concurrent approvals of different payments both succeed whenever funds cover both commitments. Verification: multithreaded Testcontainers harnesses with deterministic outcome-set assertions.

**Validates: Requirements 6.1, 6.2, 6.3, 6.7**

### Property 12: Retried commands are idempotent and states never regress

Replaying any committed command with its original operation key creates no additional reservation, settlement, release, or execution, returns the stored outcome verbatim with current state attached informationally, and never decreases the payment's lifecycle position — including replays after completion or failure. Verification: parameterized integration tests across every mutating endpoint.

**Validates: Requirements 6.4, 6.5, 6.6, 6.8**

### Property 13: Declined approvals never authorize on replay

A lost-response insufficient-funds decline replayed after the deposit posts returns the original decline and leaves the payment unauthorized until a fresh Approver decision under a new operation key. Verification: parameterized integration test (also enumerated as the fixed lost-decline scenario).

**Validates: Requirements 6.9, 5.2**

### Property 14: Uncertain outcomes hold funds and resolve exactly once

Payments in Uncertain Outcome keep reservations counted against available balance; verification calls repeated any number of times resolve the payment once to its predetermined result with exactly one settlement or release, never both. Verification: parameterized integration tests plus controlled-clock tests.

**Validates: Requirements 8.1, 8.2, 7.7**

### Property 15: The deposit posts exactly once

Any number of deposit triggers, concurrent or sequential, yields exactly one posted-inflow entry per session and a single balance increase. Verification: parameterized and concurrent integration tests.

**Validates: Requirements 9.4**

### Property 16: Outcome controls are consumed by exactly the next approval

Exactly the first successful approval after an outcome control is set consumes it and applies its configured outcome and predetermined resolution; later approvals default to confirmed success; declined or stale approval attempts leave the control unconsumed. Verification: parameterized integration tests over approval sequences.

**Validates: Requirements 9.5, 9.6**

### Property 17: Reset round-trips to the fresh-session snapshot

After reset, the workspace snapshot equals a newly seeded session's, including an unposted inflow and the exact 27-payment scenario with its three pending payments attributed to the Preparer, and prior processing jobs produce no effect. Verification: integration tests including a reset issued mid-processing under a controlled clock.

**Validates: Requirements 9.1, 9.7, 9.8, 9.14, 9.15**

### Property 18: Sessions are fully isolated

For concurrently acting sessions, each session's observable payments, ledger, summaries, and controls never reference or change the other's, and resetting one leaves the other unchanged. Verification: Testcontainers isolation matrix.

**Validates: Requirements 10.1, 10.2**

### Property 19: Projections, classifications, and filtering are exact

The projected available balance equals derived balance minus the selected payment's total commitment; every due date maps to exactly one of Overdue, Due Today, Due Soon (seven-day window), or future against the current business date, and every outstanding payment lands in exactly one Preparer attention group; filtered workspace queries equal client-side filtering of the unfiltered result within the requesting perspective. Verification: jqwik for arithmetic and classification boundaries; Vitest for filter equivalence.

**Validates: Requirements 11.5, 11.7, 11.12, 11.8**

### Property 20: The seeded scenario is exact and historical payments never touch the ledger

For any business date, seeding a session yields 27 payments with the specified status counts (three Pending Approval, two Changes Requested, 15 Completed, three Rejected, two Failed, two Withdrawn), only Preapproved Vendors, due dates equal to deterministic offsets from that business date, no processing jobs, no reservations, and no ledger entries other than the single $85,000 `OPENING` entry, so the derived balance is $85,000, pending obligations are $92,550.50 including fees, and the shortfall against the unposted inflow-exclusive balance is $7,550.50. Verification: parameterized integration tests over several business dates, plus a seed-then-reset equality check.

**Validates: Requirements 9.1, 9.2, 9.14, 9.15, 9.16, 9.17**

### Property 21: Preparer history exposes only the lifecycle allow-list

For any payment history in any state, including seeded historical payments and in-session approvals, every event serialized to the Preparer has a kind in {SUBMITTED, REVISED, WITHDRAWN, CHANGES_REQUESTED, REJECTED, APPROVED, COMPLETED, FAILED} and no detail payload, while the Approver's history retains all kinds. Verification: parameterized Testcontainers matrix over scenarios, extending the Property 8 payload scan.

**Validates: Requirements 4.2, 4.4, 4.9**
