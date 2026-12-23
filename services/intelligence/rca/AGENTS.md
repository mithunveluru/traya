# services/intelligence/rca

## Purpose

Turns scored candidates into a ranked conclusion with a confidence label.

## Ownership

- `HeuristicRanker`, `RcaResult`

## Local Contracts

- Confidence is a heuristic shown as a label, never described as a probability
- Bump `ENGINE_VERSION` whenever ranking or confidence changes; it is stored with every analysis

## Work Guidance

- Label changes need benchmark numbers from development cases

## Verification

- `./gradlew :services:intelligence:rca:test`, including the golden incident regression

## Child DOX Index

None
