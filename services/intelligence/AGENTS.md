# services/intelligence

## Purpose

Decides that something is an incident, groups it, and ranks causes with evidence and a confidence label.

## Ownership

- One deployable (`app`, :8083) over plain Java modules with no Spring in them

## Local Contracts

- Modules talk through interfaces; storage adapters live in `app`
- `correlation` uses `dependency`; `rca` uses `correlation`; `detection` stands alone

## Work Guidance

- Keep scoring and detection logic pure and deterministic so it can be tested without infrastructure

## Verification

- `./gradlew :services:intelligence:detection:test` and the same for each module; `app` needs Docker

## Child DOX Index

- `detection/AGENTS.md`: rules, per-series state machine, severity
- `dependency/AGENTS.md`: service graph built from spans
- `correlation/AGENTS.md`: candidate gathering, robust statistics, scoring
- `rca/AGENTS.md`: ranking, confidence and labels
- `app/AGENTS.md`: Spring wiring, stores, incident lifecycle, Kafka consumers
- `timeline` is an empty placeholder module and has no contract yet
