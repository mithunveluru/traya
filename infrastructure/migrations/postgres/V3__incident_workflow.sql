-- Acknowledgement is not a status: an incident can be analyzed and acknowledged
-- at once, and collapsing both into one column loses one of them.
ALTER TABLE incidents ADD COLUMN acknowledged_at TIMESTAMPTZ;
ALTER TABLE incidents ADD COLUMN acknowledged_by TEXT;
ALTER TABLE incidents ADD COLUMN assignee TEXT;

CREATE TABLE incident_annotations (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    incident_id TEXT NOT NULL REFERENCES incidents (id),
    body TEXT NOT NULL,
    created_by TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_annotations_by_incident ON incident_annotations (incident_id, created_at);

CREATE TABLE service_owners (
    service_id TEXT PRIMARY KEY REFERENCES services (id),
    tenant_id TEXT NOT NULL REFERENCES tenants (id),
    owner TEXT NOT NULL,
    contact TEXT,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_service_owners_tenant ON service_owners (tenant_id);

-- Transactional outbox: incident state and its notification commit together,
-- so no event can describe a transaction that rolled back.
CREATE TABLE incident_outbox (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id TEXT NOT NULL REFERENCES tenants (id),
    incident_id TEXT NOT NULL REFERENCES incidents (id),
    kind TEXT NOT NULL
        CHECK (kind IN ('OPENED', 'UPDATED', 'ANALYZED', 'RESOLVED', 'ACKNOWLEDGED', 'REOPENED')),
    detail JSONB NOT NULL DEFAULT '{}',
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ,
    planned_at TIMESTAMPTZ
);

-- the relay only ever scans what it has not finished
CREATE INDEX idx_outbox_pending ON incident_outbox (id)
    WHERE published_at IS NULL OR planned_at IS NULL;

CREATE TABLE webhooks (
    id TEXT PRIMARY KEY,
    tenant_id TEXT NOT NULL REFERENCES tenants (id),
    url TEXT NOT NULL,
    secret TEXT,
    enabled BOOLEAN NOT NULL DEFAULT true,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, url)
);

CREATE INDEX idx_webhooks_enabled ON webhooks (tenant_id) WHERE enabled;

CREATE TABLE webhook_deliveries (
    id TEXT PRIMARY KEY,
    tenant_id TEXT NOT NULL REFERENCES tenants (id),
    webhook_id TEXT NOT NULL REFERENCES webhooks (id),
    outbox_id BIGINT NOT NULL REFERENCES incident_outbox (id),
    incident_id TEXT NOT NULL REFERENCES incidents (id),
    kind TEXT NOT NULL,
    payload JSONB NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('pending', 'delivered', 'dead')),
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_error TEXT,
    delivered_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- planning is at-least-once, so one row per endpoint per outbox event
    UNIQUE (webhook_id, outbox_id)
);

CREATE INDEX idx_deliveries_due ON webhook_deliveries (next_attempt_at) WHERE status = 'pending';
CREATE INDEX idx_deliveries_by_incident ON webhook_deliveries (incident_id, created_at);

-- Suppression silences notification, never detection: the incident still opens
-- and is still analysed, nobody is paged for it.
CREATE TABLE suppressions (
    id TEXT PRIMARY KEY,
    tenant_id TEXT NOT NULL REFERENCES tenants (id),
    service_name TEXT,
    reason TEXT NOT NULL,
    starts_at TIMESTAMPTZ NOT NULL,
    ends_at TIMESTAMPTZ NOT NULL,
    created_by TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (ends_at > starts_at)
);

CREATE INDEX idx_suppressions_window ON suppressions (tenant_id, starts_at, ends_at);
