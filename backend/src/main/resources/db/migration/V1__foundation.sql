-- Relay foundation schema (Increment 1).
-- Schema only: business code, entities, and repositories arrive with later increments.
-- Requirements 5.3 (ledger-derived balance model) and 9.1 (demo session seeding targets).

-- Demo session: one seeded workspace per visitor, carrying a workspace generation bumped on reset.
CREATE TABLE demo_session (
    id               uuid PRIMARY KEY,
    generation       int         NOT NULL DEFAULT 1,
    last_activity_at timestamptz NOT NULL,
    created_at       timestamptz NOT NULL DEFAULT now()
);

-- Lock-only cash position row per session: holds no balance value (single source of truth is the ledger).
CREATE TABLE cash_position (
    session_id uuid PRIMARY KEY REFERENCES demo_session (id) ON DELETE CASCADE
);

-- Shared session-scoped append-only ledger. Amounts are positive magnitudes only;
-- the entry type determines the sign in the derived-balance computation.
CREATE TABLE ledger_entry (
    id          bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    session_id  uuid        NOT NULL REFERENCES demo_session (id) ON DELETE CASCADE,
    payment_id  bigint      NULL,
    entry_type  varchar(20) NOT NULL CHECK (entry_type IN ('OPENING', 'INFLOW_POSTED', 'RESERVATION', 'SETTLEMENT', 'RELEASE')),
    amount      numeric(14, 2) NOT NULL CHECK (amount > 0),
    recorded_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX ix_ledger_entry_session ON ledger_entry (session_id);
-- At most one reservation per payment.
CREATE UNIQUE INDEX ux_ledger_entry_reservation ON ledger_entry (payment_id) WHERE entry_type = 'RESERVATION';
-- Settlement and release share one finalization discriminator: mutually exclusive, at most once per payment.
CREATE UNIQUE INDEX ux_ledger_entry_finalization ON ledger_entry (payment_id) WHERE entry_type IN ('SETTLEMENT', 'RELEASE');
-- The deposit posts exactly once per session.
CREATE UNIQUE INDEX ux_ledger_entry_inflow_posted ON ledger_entry (session_id) WHERE entry_type = 'INFLOW_POSTED';
-- Exactly one opening entry per session.
CREATE UNIQUE INDEX ux_ledger_entry_opening ON ledger_entry (session_id) WHERE entry_type = 'OPENING';

-- Unposted expected inflow seeded with the session ($40,000 in the demo scenario).
CREATE TABLE expected_inflow (
    session_id uuid PRIMARY KEY REFERENCES demo_session (id) ON DELETE CASCADE,
    amount     numeric(14, 2) NOT NULL CHECK (amount > 0)
);

-- Payment request aggregate root: one identity across revisions; status follows the lifecycle machine.
-- current_revision_id deliberately carries no foreign key to payment_revision (avoids a circular
-- dependency with payment_revision.payment_id); the pointer is maintained by application code.
CREATE TABLE payment_request (
    id                   bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    session_id           uuid  NOT NULL REFERENCES demo_session (id) ON DELETE CASCADE,
    status               varchar(30) NOT NULL,
    current_revision_id  bigint NULL,
    version              int   NOT NULL DEFAULT 0,
    created_at           timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX ix_payment_request_current_revision ON payment_request (current_revision_id);

-- Immutable revisions capturing full submitted content; numbers strictly increase, never rewind.
CREATE TABLE payment_revision (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_id      bigint NOT NULL REFERENCES payment_request (id) ON DELETE CASCADE,
    revision_number int    NOT NULL,
    vendor_code     varchar(50)  NOT NULL,
    vendor_name     varchar(120) NOT NULL,
    amount          numeric(14, 2) NOT NULL CHECK (amount > 0),
    rail            varchar(10)  NOT NULL CHECK (rail IN ('ACH', 'WIRE')),
    invoice_number  varchar(100) NOT NULL,
    due_date        date        NOT NULL,
    note            varchar(500) NULL,
    created_at       timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ux_payment_revision_number UNIQUE (payment_id, revision_number)
);

-- Append-only audit trail per payment; role filtering happens at serialization time.
CREATE TABLE history_event (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_id  bigint NOT NULL REFERENCES payment_request (id) ON DELETE CASCADE,
    actor_role  varchar(20) NOT NULL,
    kind        varchar(50) NOT NULL,
    reason      varchar(500) NULL,
    detail_json jsonb NULL,
    created_at  timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX ix_history_event_payment ON history_event (payment_id);

-- Idempotency store keyed per session. Rows survive workspace reset deliberately, so no
-- ON DELETE CASCADE: replaying a pre-reset key must return its stored outcome, not re-execute.
CREATE TABLE idempotent_operation (
    session_id      uuid NOT NULL REFERENCES demo_session (id),
    operation_key   varchar(64) NOT NULL,
    operation_kind  varchar(30) NOT NULL,
    request_hash    varchar(64) NOT NULL,
    outcome_code    varchar(40) NULL,
    stored_response jsonb NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (session_id, operation_key)
);

-- Persisted processing jobs (row created atomically with the reservation at approval in
-- Increment 2; scheduler arrives in Increment 3). payment_id is the natural unique identity.
CREATE TABLE processing_job (
    payment_id bigint PRIMARY KEY REFERENCES payment_request (id) ON DELETE CASCADE,
    session_id uuid  NOT NULL REFERENCES demo_session (id) ON DELETE CASCADE,
    generation int   NOT NULL,
    rail       varchar(10) NOT NULL,
    status     varchar(30) NOT NULL CHECK (status IN ('PENDING', 'AWAITING_VERIFICATION', 'RESOLVED')),
    outcome    varchar(20) NOT NULL CHECK (outcome IN ('SUCCESS', 'FAILURE', 'UNCERTAIN')),
    resolution varchar(20) NULL,
    ready_at   timestamptz NOT NULL
);
