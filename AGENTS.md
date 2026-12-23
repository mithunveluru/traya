# DOX framework

- DOX is highly performant AGENTS.md hierarchy installed here
- Agent must follow DOX instructions across any edits

## Core Contract

- AGENTS.md files are binding work contracts for their subtrees
- Work products, source materials, instructions, records, assets, and durable docs must stay understandable from the nearest applicable AGENTS.md plus every parent AGENTS.md above it

## Read Before Editing

1. Read the root AGENTS.md
2. Identify every file or folder you expect to touch
3. Walk from the repository root to each target path
4. Read every AGENTS.md found along each route
5. If a parent AGENTS.md lists a child AGENTS.md whose scope contains the path, read that child and continue from there
6. Use the nearest AGENTS.md as the local contract and parent docs for repo-wide rules
7. If docs conflict, the closer doc controls local work details, but no child doc may weaken DOX

Do not rely on memory. Re-read the applicable DOX chain in the current session before editing.

## Update After Editing

Every meaningful change requires a DOX pass before the task is done.

Update the closest owning AGENTS.md when a change affects:

- purpose, scope, ownership, or responsibilities
- durable structure, contracts, workflows, or operating rules
- required inputs, outputs, permissions, constraints, side effects, or artifacts
- user preferences about behavior, communication, process, organization, or quality
- AGENTS.md creation, deletion, move, rename, or index contents

Update parent docs when parent-level structure, ownership, workflow, or child index changes. Update child docs when parent changes alter local rules. Remove stale or contradictory text immediately. Small edits that do not change behavior or contracts may leave docs unchanged, but the DOX pass still must happen.

## Hierarchy

- Root AGENTS.md is the DOX rail: project-wide instructions, global preferences, durable workflow rules, and the top-level Child DOX Index
- Child AGENTS.md files own domain-specific instructions and their own Child DOX Index
- Each parent explains what its direct children cover and what stays owned by the parent
- The closer a doc is to the work, the more specific and practical it must be

## Child Doc Shape

- Create a child AGENTS.md when a folder becomes a durable boundary with its own purpose, rules, responsibilities, workflow, materials, or quality standards
- Work Guidance must reflect the current standards of the project or user instructions; if there are no specific standards or instructions yet, leave it empty
- Verification must reflect an existing check; if no verification framework exists yet, leave it empty and update it when one exists

Default section order:
- Purpose
- Ownership
- Local Contracts
- Work Guidance
- Verification
- Child DOX Index

## Style

- Keep docs concise, current, and operational
- Document stable contracts, not diary entries
- Put broad rules in parent docs and concrete details in child docs
- Prefer direct bullets with explicit names
- Do not duplicate rules across many files unless each scope needs a local version
- Delete stale notes instead of explaining history
- Trim obvious statements, repeated rules, misplaced detail, and warnings for risks that no longer exist

## Closeout

1. Re-check changed paths against the DOX chain
2. Update nearest owning docs and any affected parents or children
3. Refresh every affected Child DOX Index
4. Remove stale or contradictory text
5. Run existing verification when relevant
6. Report any docs intentionally left unchanged and why

## User Preferences

### Deciding

- Rank options by: correct on real data, reliable, simple, fast to build. Settle doubts with an experiment
- Log significant decisions in `docs/decisions.md`; a changed design decision also needs a short ADR in `ARCHITECTURE.md`
- Keep `docs/progress.md` current enough for a fresh session to resume from
- Stop for the owner only for money, credentials, data or history loss, or a change in what Traya is for

### Evidence

- Accuracy, false-alarm and performance claims come only from public recorded telemetry or live real services under real load and real faults
- Hand-written inputs are fine in unit tests and never count as evidence of accuracy
- Faults are injected; never describe them as production incidents
- Benchmark cases are split into development and held-out. Held-out runs only at phase gates and is reported as is. Nobody changing detection or scoring sees held-out cases
- Reproduce a bug with a failing test before fixing it
- Never weaken, skip or delete a test to get a green build
- Report bad results plainly. A failed gate is not passed
- No new infrastructure or ML until the evaluation shows the current design is the limit

### Working

- One phase, one branch, one pull request. Merge only when the gate passes, a second reviewer has checked it and CI is green
- The author of a change does not approve it
- Parallel work happens in separate git worktrees and never on the same files
- Comments only where the code cannot say it
- Do not add a `CLAUDE.md`; if one exists it imports `AGENTS.md`

### Commits

- Subject only, seven words at most, lowercase, no punctuation, phrased the way a person would say it
- No mention of tools, assistants or generation in commits, branches, tags or pull requests, and no trailers
- Use the configured git identity. Never force push or rewrite history
- `.githooks/commit-msg` checks the message only; run `make hooks` once per clone. The default merge and revert messages are rejected: merge with `-m`, and revert with `git revert -n` followed by `git commit -m`

## Child DOX Index

- `services/telemetry-gateway/AGENTS.md`: OTLP, JSON, remote-write and change-event ingest; auth, shedding, Kafka publish
- `services/stream-processor/AGENTS.md`: Kafka to ClickHouse, dead letters, detector windows
- `services/intelligence/AGENTS.md`: detection, dependency graph, correlation, RCA, incident lifecycle
- `services/api-bff/AGENTS.md`: dashboard REST API and incident WebSocket
- `libs/AGENTS.md`: shared signal model, Avro schemas, tenant tokens
- `frontend/dashboard/AGENTS.md`: React dashboard
- `infrastructure/AGENTS.md`: compose stack, migrations, k6, Prometheus, Grafana
- `scripts/AGENTS.md`: live scenarios and chaos checks
- `eval/AGENTS.md`: accuracy benchmark on recorded public telemetry

Owned here: root Gradle and pnpm config, `config/checkstyle`, `contracts/pacts`, `.github/workflows`, `.githooks`, `docs`, `README.md`, `ARCHITECTURE.md` (design source of truth).

Repo-wide verification: `make test lint build`, then `pnpm --filter @traya/dashboard test` and `pnpm --filter @traya/dashboard build`. Integration tests need Docker.
