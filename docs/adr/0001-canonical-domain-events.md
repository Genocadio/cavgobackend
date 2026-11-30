# ADR 0001: Canonical domain events with domain-owned truth

Status: Accepted for phased migration  
Date: 2026-11-30

## Context

CavGo has several services that store overlapping data: trips, bookings, vehicle locations, navigation progress, and delivery state. Multiple RabbitMQ fanout exchanges carry variants of the same fact, often with different field names and units. `cavgomqt` sometimes translates one service's event into another event, which makes ownership unclear.

This caused real bugs:

- the same location sample was written multiple times into `adminaggregate.car_locations`;
- `current_speed` was documented as km/h in one contract and m/s in another;
- a status value `35.5` could be converted into `127.8 km/h` downstream;
- an online/idle vehicle without a Naviga trip generated a 404 and a misleading stale-trip cleanup log on every GPS batch.

## Decision

We will use canonical, versioned domain events with one authoritative publisher per event type.

- Each domain owns its facts and DB.
- Each fact has one canonical event name and one publisher.
- Other services consume the event and maintain local read models.
- Adapters (`cavgomqt`, future Naviga adapter) translate external protocols into canonical events; they do not republish canonical facts under new names.
- All events share a common envelope with `event_id`, `event_type`, `schema_version`, `occurred_at`, `recorded_at`, `source_service`, and optional `correlation_id`.
- Unit-bearing field names are mandatory: `speed_mps`, `speed_kmh`, `accuracy_m`, etc.

## Migration

The migration is incremental and compatibility-safe:

1. `cavgomqt` publishes `vehicle.location.observed.v1` in addition to existing legacy fanout events.
2. `adminaggregate` consumes the canonical event and deduplicates it against legacy events using a deterministic location key.
3. After verification, legacy location fanout consumers can be removed.
4. The same pattern will be applied to trip, booking, navigation, and delivery events.

Keeping legacy paths during migration is intentional: no consumer is switched off before the canonical path is proven.

## Consequences

### Positive

- One event definition per fact.
- Units and timestamps are explicit.
- Duplicate writes are detectable and suppressible.
- Services can evolve internal models without changing integration contracts.
- New consumers can subscribe without asking existing producers to add custom republishing.

### Negative

- Consumers maintain local projections, so slight eventual consistency remains.
- During dual-publish migration there are temporarily more messages, but deduplication keeps projections correct.
- Requires discipline: adding a second publisher for an existing event type is a contract violation.

## Alternatives considered

### Central operational database

Rejected. It would couple all services to one schema and remove domain autonomy.

### Centralize contracts only

Insufficient. It fixes field names and units but leaves duplicate publishers and ambiguous ownership in place.

### Full event sourcing rewrite

Deferred. Useful eventually for replay and audit, but too disruptive as a first step.
