# services/api-bff

## Purpose

The only API the dashboard talks to.

## Ownership

- REST reads over Postgres and ClickHouse, proxying to intelligence, the incident WebSocket

## Local Contracts

- Tenant and role come from JWT claims, never the request
- A missing or short `TRAYA_AUTH_SECRET` stops the boot
- Writes need the responder or admin role
- Errors use the envelope in `ApiExceptionHandler`
- `contracts/pacts` pins the incident list, detail and timeline responses

## Work Guidance

- Change the dashboard pact test first when a response shape changes

## Verification

- `./gradlew :services:api-bff:test` (needs Docker), including pact verification

## Child DOX Index

None
