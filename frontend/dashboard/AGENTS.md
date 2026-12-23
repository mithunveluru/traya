# frontend/dashboard

## Purpose

React and TypeScript dashboard for incidents, evidence, telemetry and topology.

## Ownership

- `src/pages`, `src/components`, `src/lib`, REST client `src/api.ts`, WebSocket client `src/ws.ts`

## Local Contracts

- Talks only to `api-bff`
- `src/contracts` generates the pact in `contracts/pacts`; commit both together

## Work Guidance

- Prettier formatting is enforced from the repo root

## Verification

- `pnpm --filter @traya/dashboard test`
- `pnpm --filter @traya/dashboard build`
- `pnpm lint`

## Child DOX Index

None
