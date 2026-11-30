# ADR 0002: Enforce contract validation in CI with a shared envelope

Status: Accepted  
Date: 2026-11-30  
Relates to: `docs/adr/0001-canonical-domain-events.md`

## Context

ADR 0001 established canonical, domain-owned events and a common envelope. The schemas under `contracts/` were not validated automatically: CI did not react to contracts-only changes, ownership was documented in prose, and sample payloads were not exercised. Adding a full JSON Schema validator to every Java service would add heavy dependencies for a small, stable set of constructs.

## Decision

- `contracts/scripts/validate-contracts.js` (Node built-ins only) validates every JSON contract: draft 2020-12 syntax basics, the required shared-envelope fields, a single owner per `event_type` from `OWNERSHIP.md`, and positive/negative sample events for each schema.
- `contracts/scripts/mini-json-schema.js` implements only the constructs actually used by these contracts (`type`, `required`, `properties`, boolean `additionalProperties`, `items`, `const`, `enum`, `pattern`, `minimum`, `maximum`, `format: date-time`). Unsupported assertion keywords are rejected rather than ignored.
- `node --test contracts/test/*.test.js` covers the validator, date-time handling and samples.
- CI runs both commands in the `validate-contracts` job, including on contracts-only changes (`.github/workflows/ci.yml`).
- All publishers and consumers use `schemas/event-envelope.v1.schema.json` as the common envelope contract. `occurred_at` is the source-domain fact time, `recorded_at` may be publish time, and `event_id` is a stable deduplication key.
- Publishers validate the canonical envelope locally with the same focused rules, without adding a JSON Schema dependency to any service. Navigation derives `navigation.trip.completed.v1` `event_id` deterministically from `trip_id`, completion time and status so redelivery of the same fact produces the same id.

## Consequences

### Positive

- Contract drift, ambiguous ownership and invalid sample payloads fail CI.
- Contracts-only changes are validated without rebuilding every service.
- Java services stay dependency-light while still rejecting malformed canonical envelopes at publish time.

### Scope / negative

- This is not a general JSON Schema implementation. Adding a new schema keyword requires extending the focused validator and its tests first.
- Event schemas deliberately leave envelope field definitions to the shared envelope schema; samples are validated against both schemas together.
