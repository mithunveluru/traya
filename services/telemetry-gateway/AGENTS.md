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
- Telemetry receivers go through `IngestService`. Change events publish directly and are never shed
- A Kafka failure fails the request so the sender retries
- Points that cannot be mapped are dropped. OTLP over HTTP counts them in the partial-success response; gRPC does not report them yet
- The OTLP span kind is stored as the `span.kind` attribute in lowercase; an unspecified kind adds nothing and leaves a `span.kind` the sender set
- Temporality, monotonicity, start time and buckets travel with the point. Nothing is converted to a rate here, because that needs the point before
- A histogram becomes `.count`, which carries the buckets, and `.sum`; the dashboard reads both names
- Exponential histograms are sent on with their bounds written out
- Shed order is logs, then metrics, then traces

## Work Guidance

- Reactive stack: anything that can block runs off the event loop

## Verification

- `./gradlew :services:telemetry-gateway:test` (needs Docker)
- Load shedding: `scripts/chaos/gateway-loadshed.sh`

## Child DOX Index

None
