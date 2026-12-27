-- Relay corrective migration (Task 1.1 small corrective pass).
-- Fixes two findings from the integrity review of V2. Additive plus constraint-drop only;
-- V1 and V2 are immutable and untouched.

-- Finding 1: V2's ck_processing_job_awaiting_is_uncertain made UNCERTAIN an
-- AWAITING_VERIFICATION-only outcome, so the job row the design creates inside the approval
-- transaction (status PENDING with the claimed outcome and, for UNCERTAIN, its predetermined
-- resolution stored from creation onward) and the post-verification state (status RESOLVED
-- with outcome still UNCERTAIN and resolution retained) were both unrepresentable. Outcome and
-- resolution are written once at claim time and never mutated across the lifecycle; only
-- status walks PENDING -> AWAITING_VERIFICATION -> RESOLVED. The check becomes one-way.
ALTER TABLE processing_job
    DROP CONSTRAINT ck_processing_job_awaiting_is_uncertain;

ALTER TABLE processing_job
    ADD CONSTRAINT ck_processing_job_awaiting_requires_uncertain CHECK (
        status <> 'AWAITING_VERIFICATION' OR outcome = 'UNCERTAIN'
    );

-- The resolution-presence rules from V2 stay exactly as they are: outcome 'UNCERTAIN' always
-- carries a NOT NULL resolution in ('SUCCESS', 'FAILURE') from claim time onward
-- (ck_processing_job_uncertain_needs_resolution, ck_processing_job_resolution_domain), and
-- SUCCESS/FAILURE outcomes carry no resolution (ck_processing_job_resolved_has_no_resolution).

-- Finding 2: V2's fk_payment_request_current_revision enforced session ownership but not
-- payment ownership — a payment could point its current-revision pointer at a revision of a
-- different payment in the same session. payment_request's own id is the payment identity a
-- revision's payment_id carries, so a composite (id, payment_id) unique on payment_revision
-- plus a second deferred foreign key referencing (current_revision_id, id) closes the gap:
-- the referenced revision must exist and belong to this very payment. The session-scoped
-- foreign key from V2 is kept as defense in depth.
ALTER TABLE payment_revision
    ADD CONSTRAINT ux_payment_revision_payment_identity UNIQUE (id, payment_id);

ALTER TABLE payment_request
    ADD CONSTRAINT fk_payment_request_current_revision_payment
    FOREIGN KEY (current_revision_id, id)
    REFERENCES payment_revision (id, payment_id)
    DEFERRABLE INITIALLY DEFERRED;
