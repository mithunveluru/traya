# services/stream-processor

## Purpose

Moves telemetry from Kafka into ClickHouse and keeps the rolling detector windows in Redis.

## Ownership

- One consumer loop per telemetry topic
- ClickHouse writes, the dead-letter producer and the `win:` keys in Redis

## Local Contracts

- Offsets commit only after the ClickHouse write succeeds; a failure seeks back and replays the batch
- ClickHouse removes replayed rows only when it merges parts; a read that must not count them twice needs `FINAL`
- Unreadable records go to `traya.dlq.<topic>` and never stall the loop
- Window key is `win:{tenant}:{service}:{metric}` holding `tsNanos:value`; `RedisSeriesStatsSource` and `WindowCatalog` in intelligence read it, so change all three together

## Work Guidance

- `KafkaConsumer` is single threaded: one thread per loop

## Verification

- `./gradlew :services:stream-processor:test` (needs Docker)
- Store outage: `scripts/chaos/store-outage.sh`

## Child DOX Index

None
