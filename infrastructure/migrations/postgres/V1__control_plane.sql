CREATE TABLE tenants (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE services (
    id TEXT PRIMARY KEY,
    tenant_id TEXT NOT NULL REFERENCES tenants (id),
    name TEXT NOT NULL,
    environment TEXT NOT NULL DEFAULT 'default',
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, name, environment)
);

-- deploys are events with event_type deploy
CREATE TABLE events (
    id TEXT PRIMARY KEY,
    tenant_id TEXT NOT NULL REFERENCES tenants (id),
    service_id TEXT NOT NULL REFERENCES services (id),
    event_type TEXT NOT NULL CHECK (event_type IN ('deploy', 'config', 'infra', 'flag', 'app')),
    version TEXT,
    payload JSONB NOT NULL DEFAULT '{}',
    occurred_at TIMESTAMPTZ NOT NULL,
    idempotency_key TEXT NOT NULL UNIQUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_events_correlation ON events (tenant_id, service_id, occurred_at);

CREATE TABLE incidents (
    id TEXT PRIMARY KEY,
    tenant_id TEXT NOT NULL REFERENCES tenants (id),
    title TEXT NOT NULL,
    status TEXT NOT NULL
        CHECK (status IN ('watching', 'suspected', 'open', 'correlating', 'analyzed', 'resolved')),
    severity TEXT NOT NULL CHECK (severity IN ('low', 'medium', 'high', 'critical')),
    -- onset is the detected change point, not the alert time
    onset_at TIMESTAMPTZ,
    detected_at TIMESTAMPTZ NOT NULL,
    resolved_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_incidents_list ON incidents (tenant_id, status, onset_at);

CREATE TABLE incident_services (
    incident_id TEXT NOT NULL REFERENCES incidents (id),
    service_id TEXT NOT NULL REFERENCES services (id),
    role TEXT NOT NULL CHECK (role IN ('source', 'victim')),
    PRIMARY KEY (incident_id, service_id)
);

CREATE TABLE incident_events (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    incident_id TEXT NOT NULL REFERENCES incidents (id),
    seq INT NOT NULL,
    ts TIMESTAMPTZ NOT NULL,
    event_type TEXT NOT NULL,
    service_name TEXT,
    detail TEXT NOT NULL,
    UNIQUE (incident_id, seq)
);

CREATE INDEX idx_incident_events_timeline ON incident_events (incident_id, ts);

CREATE TABLE analysis_results (
    id TEXT PRIMARY KEY,
    incident_id TEXT NOT NULL REFERENCES incidents (id),
    engine_version TEXT NOT NULL,
    candidates JSONB NOT NULL,
    confidence DOUBLE PRECISION NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_analysis_by_incident ON analysis_results (incident_id, created_at);

CREATE TABLE evidence (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    analysis_id TEXT NOT NULL REFERENCES analysis_results (id),
    evidence_type TEXT NOT NULL
        CHECK (evidence_type IN ('change', 'metric', 'trace', 'infra', 'negative')),
    weight DOUBLE PRECISION NOT NULL,
    ref TEXT,
    detail TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_evidence_by_analysis ON evidence (analysis_id);

CREATE TABLE rca_feedback (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    incident_id TEXT NOT NULL REFERENCES incidents (id),
    analysis_id TEXT REFERENCES analysis_results (id),
    verdict TEXT NOT NULL CHECK (verdict IN ('correct', 'partially_correct', 'incorrect')),
    comment TEXT,
    created_by TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- node names not fks, edges include inferred resources like dbs
CREATE TABLE service_edges (
    tenant_id TEXT NOT NULL REFERENCES tenants (id),
    caller TEXT NOT NULL,
    callee TEXT NOT NULL,
    weight DOUBLE PRECISION NOT NULL,
    last_seen TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, caller, callee)
);
