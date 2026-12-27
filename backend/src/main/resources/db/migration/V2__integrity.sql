-- Relay integrity migration (Increment 1 correction pass).
-- Composite session-scoped identities, ownership-enforcing foreign keys, and processing-job
-- coherence checks. V1 is already applied and immutable; this migration only adds constraints
-- and columns. Domain tables are empty at this point, so NOT NULL columns carry no backfill.
-- Requirements 5.3 (session-scoped ledger integrity) and 9.1 (demo session generation binding).

-- Composite payment identity: (session_id, id) is unique so dependent tables can reference a
-- payment as a (payment, session) pair and can never point at another session's payment.
ALTER TABLE payment_request
    ADD CONSTRAINT ux_payment_request_session_identity UNIQUE (session_id, id);

-- Ledger entries reference their payment through the composite identity: a row whose
-- (session_id, payment_id) pair does not match a payment in the same session is rejected.
ALTER TABLE ledger_entry
    ADD CONSTRAINT fk_ledger_entry_payment_session
    FOREIGN KEY (session_id, payment_id)
    REFERENCES payment_request (session_id, id)
    ON DELETE CASCADE;

-- Payment-bound entry types must carry a payment; session-bound entry types must not.
ALTER TABLE ledger_entry
    ADD CONSTRAINT ck_ledger_entry_payment_binding CHECK (
        (entry_type IN ('RESERVATION', 'SETTLEMENT', 'RELEASE') AND payment_id IS NOT NULL)
        OR (entry_type IN ('OPENING', 'INFLOW_POSTED') AND payment_id IS NULL)
    );

-- Revisions carry the owning payment's session and reference the payment through the
-- composite identity; the (id, session_id) pair backs the current-pointer foreign key below.
ALTER TABLE payment_revision
    ADD COLUMN session_id uuid NOT NULL;

ALTER TABLE payment_revision
    ADD CONSTRAINT ux_payment_revision_session_identity UNIQUE (id, session_id);

ALTER TABLE payment_revision
    ADD CONSTRAINT fk_payment_revision_payment_session
    FOREIGN KEY (payment_id, session_id)
    REFERENCES payment_request (id, session_id)
    ON DELETE CASCADE;

-- The current-revision pointer is now enforced by the database: it must reference an existing
-- revision of this same payment's session. DEFERRABLE INITIALLY DEFERRED keeps the historical
-- create-payment-then-revision-then-point ordering inside a single transaction legal.
ALTER TABLE payment_request
    ADD CONSTRAINT fk_payment_request_current_revision
    FOREIGN KEY (current_revision_id, session_id)
    REFERENCES payment_revision (id, session_id)
    DEFERRABLE INITIALLY DEFERRED;

-- History events carry the owning payment's session and reference the payment through the
-- composite identity, so history cannot be written against a foreign-session payment.
ALTER TABLE history_event
    ADD COLUMN session_id uuid NOT NULL;

ALTER TABLE history_event
    ADD CONSTRAINT fk_history_event_payment_session
    FOREIGN KEY (payment_id, session_id)
    REFERENCES payment_request (id, session_id)
    ON DELETE CASCADE;

-- Processing jobs reference their payment through the composite identity.
ALTER TABLE processing_job
    ADD CONSTRAINT fk_processing_job_payment_session
    FOREIGN KEY (payment_id, session_id)
    REFERENCES payment_request (id, session_id)
    ON DELETE CASCADE;

-- Idempotency records persist across workspace resets (no delete cascade) and now capture the
-- workspace generation of the original action so replayed commands can be stale-checked.
ALTER TABLE idempotent_operation
    ADD COLUMN generation int NOT NULL DEFAULT 1;

-- Processing-job domain and coherence checks: rail vocabulary, resolution vocabulary, uncertain
-- outcomes are exactly the AWAITING_VERIFICATION jobs, uncertain jobs carry a predetermined
-- resolution, and resolved jobs carry none.
ALTER TABLE processing_job
    ADD CONSTRAINT ck_processing_job_rail CHECK (rail IN ('ACH', 'WIRE')),
    ADD CONSTRAINT ck_processing_job_resolution_domain CHECK (
        resolution IS NULL OR resolution IN ('SUCCESS', 'FAILURE')
    ),
    ADD CONSTRAINT ck_processing_job_awaiting_is_uncertain CHECK (
        (status = 'AWAITING_VERIFICATION') = (outcome = 'UNCERTAIN')
    ),
    ADD CONSTRAINT ck_processing_job_uncertain_needs_resolution CHECK (
        outcome <> 'UNCERTAIN' OR (resolution IS NOT NULL AND resolution IN ('SUCCESS', 'FAILURE'))
    ),
    ADD CONSTRAINT ck_processing_job_resolved_has_no_resolution CHECK (
        outcome = 'UNCERTAIN' OR resolution IS NULL
    );
