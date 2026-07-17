CREATE TABLE IF NOT EXISTS metrics (
    tenant_id LowCardinality(String),
    service_name LowCardinality(String),
    service_version LowCardinality(String),
    name LowCardinality(String),
    ts DateTime64(9),
    value Float64,
    attributes Map(LowCardinality(String), String),
    trace_id String,
    idempotency_key String
) ENGINE = ReplacingMergeTree
ORDER BY (tenant_id, service_name, name, ts, idempotency_key)
TTL toDateTime(ts) + INTERVAL 14 DAY;

CREATE TABLE IF NOT EXISTS logs (
    tenant_id LowCardinality(String),
    service_name LowCardinality(String),
    service_version LowCardinality(String),
    name LowCardinality(String),
    severity LowCardinality(String),
    ts DateTime64(9),
    body String,
    attributes Map(LowCardinality(String), String),
    -- join key to traces for error logs
    trace_id String,
    idempotency_key String
) ENGINE = ReplacingMergeTree
ORDER BY (tenant_id, service_name, name, ts, idempotency_key)
TTL toDateTime(ts) + INTERVAL 14 DAY;

CREATE TABLE IF NOT EXISTS spans (
    tenant_id LowCardinality(String),
    service_name LowCardinality(String),
    service_version LowCardinality(String),
    name LowCardinality(String),
    ts DateTime64(9),
    duration_ns UInt64,
    trace_id String,
    span_id String,
    parent_span_id String,
    status_code LowCardinality(String),
    attributes Map(LowCardinality(String), String),
    idempotency_key String,
    INDEX idx_trace trace_id TYPE bloom_filter GRANULARITY 4
) ENGINE = ReplacingMergeTree
ORDER BY (tenant_id, service_name, name, ts, idempotency_key)
TTL toDateTime(ts) + INTERVAL 14 DAY;
