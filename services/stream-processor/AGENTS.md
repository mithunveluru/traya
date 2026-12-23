# services/stream-processor

## Purpose

Moves telemetry from Kafka into ClickHouse and keeps the rolling detector windows in Redis.

## Ownership

- One consumer loop per telemetry topic
- ClickHouse writes, the dead-letter producer and the `win:` and `wins` keys in Redis

## Local Contracts

- Offsets commit only after the ClickHouse write succeeds; a failure seeks back and replays the batch
- ClickHouse removes replayed rows only when it merges parts; a read that must not count them twice needs `FINAL`
- Unreadable records go to `traya.dlq.<topic>` and never stall the loop
- Window layout is `DetectorWindows` in `libs/telemetry-model`, which intelligence reads through as well
- Windows hold raw points, one series per metric and attribute set, for 45 minutes. Writing a batch twice changes nothing
- A service has at most 500 series. Later ones are dropped and counted in `traya_processor_window_samples_dropped_total`, never merged

## Work Guidance

- `KafkaConsumer` is single threaded: one thread per loop

## Verification

- `./gradlew :services:stream-processor:test` (needs Docker)
- Store outage: `scripts/chaos/store-outage.sh`

## Child DOX Index

None
