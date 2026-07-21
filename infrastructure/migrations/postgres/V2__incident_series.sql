-- Durable firing state per incident: which series hold it open and how hard
-- they peaked. Previously in-process, so a restart stranded open incidents.
CREATE TABLE incident_series (
    incident_id TEXT NOT NULL REFERENCES incidents (id),
    series_key TEXT NOT NULL,
    peak_z DOUBLE PRECISION NOT NULL,
    -- recovered rows stay for their peak, which severity must not forget
    firing BOOLEAN NOT NULL DEFAULT true,
    last_fired_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (incident_id, series_key)
);

-- the staleness sweep scans firing rows by age
CREATE INDEX idx_incident_series_stale ON incident_series (firing, last_fired_at);

-- recovery resolves by series key across a tenant's open incidents
CREATE INDEX idx_incident_series_key ON incident_series (series_key);
