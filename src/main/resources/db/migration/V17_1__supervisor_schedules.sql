CREATE TABLE supervisor_schedules (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_id UUID NOT NULL REFERENCES usuarios(id),
    owner_issuer TEXT NOT NULL CHECK (owner_issuer <> ''),
    owner_subject VARCHAR(100) NOT NULL CHECK (owner_subject <> ''),
    cadence_minutes INTEGER NOT NULL CHECK (cadence_minutes > 0),
    signal_mask SMALLINT NOT NULL CHECK (signal_mask BETWEEN 1 AND 7),
    status VARCHAR(9) NOT NULL CHECK (status IN ('ACTIVE', 'PAUSED', 'CANCELLED')),
    next_run_at TIMESTAMPTZ,
    CHECK ((status = 'ACTIVE') = (next_run_at IS NOT NULL))
);

CREATE UNIQUE INDEX supervisor_schedules_open_objective
    ON supervisor_schedules (owner_id, owner_issuer, owner_subject, cadence_minutes, signal_mask)
    WHERE status <> 'CANCELLED';
