-- Outcome Control (Task 3.2, Requirements 9.5-9.6): the one-shot setting that decides the
-- simulated outcome of the next successfully approved payment. One row per session at most; the
-- approval deletes it under the cash lock (compare-and-set consumption) and copies the values onto
-- the processing job. Reset deletes it with the rest of the session's scenario rows.
-- NORMAL processing is the absence of a row. Mapping to the API modes:
--   FAILURE (no resolution)      -> "Payment failure"
--   UNCERTAIN + SUCCESS          -> "Lost confirmation -> succeeded"
--   UNCERTAIN + FAILURE          -> "Lost confirmation -> failed"
CREATE TABLE outcome_control (
    session_id uuid PRIMARY KEY REFERENCES demo_session (id) ON DELETE CASCADE,
    outcome    varchar(20) NOT NULL CHECK (outcome IN ('FAILURE', 'UNCERTAIN')),
    resolution varchar(20) NULL CHECK (resolution IN ('SUCCESS', 'FAILURE')),
    created_at timestamptz NOT NULL DEFAULT now(),
    -- A predetermined resolution exists exactly for the uncertain outcome.
    CONSTRAINT ck_outcome_control_resolution CHECK ((outcome = 'UNCERTAIN') = (resolution IS NOT NULL))
);
