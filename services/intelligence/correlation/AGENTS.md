# services/intelligence/correlation

## Purpose

Gathers possible causes around a symptom and scores each one.

## Ownership

- `DefaultCorrelationEngine`, `CandidateScorer`, `RobustStats`, source interfaces

## Local Contracts

- Score is temporal, topological, strength and directionality, weighted from config
- The attribute sets of a metric are one candidate, as strong as the furthest from normal; the symptom's metric is skipped in all its sets
- Failures flow from provider to consumer
- Causes are timed by `SeriesStatsSource.changes`, each at its own shift; detection uses `seriesStats`
- A source that is down is recorded in `degradedSources`; it never fails the analysis
- `RobustStats` never scales by less than 5% of the median, and bounds z at 100
- `RobustStats` is shared with detection through the series statistics

## Work Guidance

- Scoring is a pure function of its inputs with a stable tiebreak

## Verification

- `./gradlew :services:intelligence:correlation:test`

## Child DOX Index

None
