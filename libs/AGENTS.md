# libs

## Purpose

Types and wire formats shared by the services.

## Ownership

- `telemetry-model`: `Signal`, what a metric value means, idempotency keys, partition keys, the Redis layout of the detector windows
- `schema`: Avro schemas, topics, registry registration
- `common-security`: ingest token resolution, plus test fixtures for tokens and migrations

## Local Contracts

- Avro changes must stay compatible with the baselines in `schema/src/test/resources/baseline`
- Changing idempotency keys breaks deduplication of replayed data; changing partition keys reshuffles topics

- A metric without `MetricMeaning` is a level; that is also how records from before the field are read
- `DetectorWindows` and `WindowSample` are the only place that knows the window keys and entries. Changing them makes running windows unreadable for 45 minutes

## Work Guidance

- `telemetry-model` has no framework dependencies

## Verification

- `./gradlew :libs:telemetry-model:test :libs:schema:test :libs:common-security:test`

## Child DOX Index

None
