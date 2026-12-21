ALTER TABLE supervisor_schedules ADD COLUMN lifecycle_revision BIGINT NOT NULL DEFAULT 0;

-- Tick advances next_run_at without changing this fence. A pause/resume pair does change it.
CREATE FUNCTION supervisor_schedule_fence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status <> NEW.status THEN
        NEW.lifecycle_revision := OLD.lifecycle_revision + 1;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER supervisor_schedule_fence BEFORE UPDATE OF status ON supervisor_schedules
    FOR EACH ROW EXECUTE FUNCTION supervisor_schedule_fence();

CREATE INDEX supervisor_schedules_due ON supervisor_schedules (next_run_at, id) WHERE status = 'ACTIVE';

CREATE TABLE supervisor_runs (
    event_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    schedule_id UUID NOT NULL REFERENCES supervisor_schedules(id),
    due_at TIMESTAMPTZ NOT NULL,
    evaluated_at TIMESTAMPTZ,
    evaluation_expires_at TIMESTAMPTZ NOT NULL,
    state TEXT NOT NULL CHECK (state IN ('EVALUATING', 'COMPLETED', 'SUPERSEDED', 'ABANDONED', 'FAILED')),
    results JSONB NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(results) = 'array'),
    notification TEXT NOT NULL DEFAULT 'NOT_ATTEMPTED' CHECK (notification IN (
        'NOT_ATTEMPTED', 'SUPPRESSED_UNCHANGED', 'NO_DETECTION', 'DISABLED', 'NOT_CONFIGURED',
        'INVALID_DECISION', 'WEBHOOK_ACCEPTED', 'WEBHOOK_REJECTED', 'UNCONFIRMED')),
    UNIQUE (schedule_id, due_at),
    CHECK ((state = 'COMPLETED') = (evaluated_at IS NOT NULL)),
    CHECK (state = 'COMPLETED' OR (results = '[]'::jsonb AND notification = 'NOT_ATTEMPTED'))
);

CREATE UNIQUE INDEX supervisor_runs_live ON supervisor_runs (schedule_id) WHERE state = 'EVALUATING';
CREATE INDEX supervisor_runs_expiration ON supervisor_runs (evaluation_expires_at) WHERE state = 'EVALUATING';

-- One last known aggregate per signal; a verified non-detection removes it, unavailable does not.
CREATE TABLE supervisor_detection_baselines (
    schedule_id UUID NOT NULL REFERENCES supervisor_schedules(id),
    signal TEXT NOT NULL CHECK (signal IN ('OVERDUE_DEBT', 'FALLING_INCOME', 'STOCK_SHORTAGE')),
    detected_values JSONB NOT NULL CHECK (jsonb_typeof(detected_values) = 'array'),
    PRIMARY KEY (schedule_id, signal)
);
