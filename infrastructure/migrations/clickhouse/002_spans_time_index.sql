-- lets a read of recent spans skip tenants that stopped sending
ALTER TABLE spans ADD INDEX IF NOT EXISTS idx_ts ts TYPE minmax GRANULARITY 1;
ALTER TABLE spans MATERIALIZE INDEX idx_ts;
