# CavGo canonical contracts

This directory is the contract-first source of truth for **integration events** between CavGo services.

It does not centralize operational databases. Each domain keeps its own database; the event contract says what a fact means, who may publish it, and how other services may consume it.

## Core rules

1. **One owner per fact.** Only the owning service publishes that fact as a domain event.
2. **One event type per fact.** No service may republish another domain's fact under a new name.
3. **Events are facts, not commands.** `trip.created` means it happened; it does not ask another service to create a trip.
4. **Adapters translate protocols, not business facts.** MQTT/JSON/protobuf are translated into canonical events at the edge.
5. **Consumers build local projections.** A consumer may store a copy for its own use, but that copy is not authoritative elsewhere.
6. **All events share an envelope.** See `schemas/event-envelope.v1.schema.json`.
7. **Units are part of field names.** Use `speed_mps`, `speed_kmh`, `accuracy_m`, `occurred_at`, `recorded_at`.

## Validation

`node contracts/scripts/validate-contracts.js` is a dependency-light check (Node built-ins only) over every `contracts/**/*.json`. It verifies draft 2020-12 syntax basics, the required envelope fields, exactly one owner per `event_type` from `OWNERSHIP.md`, and valid/invalid sample events for each schema. `node --test contracts/test/*.test.js` exercises the same validator and samples.

Both commands are enforced in CI by the `validate-contracts` job in `.github/workflows/ci.yml`, including on contracts-only changes. The validator deliberately supports only the JSON Schema constructs used here (`scripts/mini-json-schema.js`); unsupported assertion keywords fail validation instead of being silently ignored. No Java service gains a JSON Schema dependency: publishers apply the same envelope rules locally before publishing.

All publishers and consumers use the common envelope contract in `schemas/event-envelope.v1.schema.json`. `occurred_at` is the time the fact happened in the source domain, `recorded_at` may be the publish time, and `event_id` is a stable deduplication key. Navigation's `navigation.trip.completed.v1` derives `event_id` deterministically from `trip_id`, completion time and status.

## Event catalog

| Event | Owner | Status |
|---|---|---|
| `vehicle.location.observed.v1` | MQTT ingest / `cavgomqt` | Implemented |
| `trip.created.v1` | `cavgotrips` | Implemented (dual-published with legacy fanout) |
| `trip.completed.v1` | `cavgotrips` | Implemented (dual-published with legacy fanout) |
| `trip.started.v1`, `trip.updated.v1`, `trip.cancelled.v1`, `trip.deleted.v1` | `cavgotrips` | Implemented on `cavgo.events`; legacy fanout retained |
| `booking.confirmed.v1` | `cavgobooking` | Contract defined, migration pending |
| `navigation.progress.v1` | `Navigation` | Contract defined, migration pending |
| `navigation.trip.completed.v1` | `Navigation` | Implemented (deterministic `event_id`) |
| `delivery.assigned.v1` | `ikuriye` | Contract defined, migration pending |

## Migration policy

Legacy fanout exchanges remain active during migration. A consumer may accept both canonical and legacy events, but it must deduplicate them. This prevents data loss during rollout while avoiding double writes.

See `OWNERSHIP.md`, `docs/adr/0001-canonical-domain-events.md` and `adr/0002-contract-validation.md` for details.
