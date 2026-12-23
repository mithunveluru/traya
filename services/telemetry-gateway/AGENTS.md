# services/telemetry-gateway

## Purpose

The only door for telemetry. Authenticates, normalizes to `Signal`, sheds under pressure and publishes to Kafka.

## Ownership

- OTLP over HTTP (:8085) and gRPC (:4317), JSON ingest, Prometheus remote write, change events
- `OtlpSignalMapper` owns OTLP to `Signal` semantics
- `LoadShedGate` owns the in-flight budget

## Local Contracts

- Tenant comes from the ingest token, never from the payload
- Every signal gets its idempotency key here, so sender retries are safe
- All receivers go through `IngestService`
- A Kafka failure fails the request so the sender retries
- Points that cannot be mapped are dropped and counted in the OTLP partial-success response
- Shed order is logs, then metrics, then traces

## Work Guidance

- Reactive stack: anything that can block runs off the event loop

## Verification

- `./gradlew :services:telemetry-gateway:test` (needs Docker)
- Load shedding: `scripts/chaos/gateway-loadshed.sh`

## Child DOX Index

None
