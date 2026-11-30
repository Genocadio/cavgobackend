# Domain ownership map

This table is authoritative. If two services emit an event for the same fact, the event should be treated as a bug.

| Domain fact | Owner | Writes authoritative state | Publishes | Consumers |
|---|---|---|---|---|
| Vehicle location observed | MQTT ingest (`cavgomqt` today) | raw device sample | `vehicle.location.observed.v1` | `adminaggregate`, `Navigation`, `naviga-adapter`, optional `cavgomain` projection |
| Trip lifecycle | `cavgotrips` | trips DB | `trip.created.v1`, `trip.assigned.v1`, `trip.completed.v1`, `trip.started.v1`, `trip.updated.v1`, `trip.cancelled.v1`, `trip.deleted.v1` | `adminaggregate`, `Navigation`, `cavgomqt`, `ikuriye` |
| Booking lifecycle | `cavgobooking` | bookings DB | `booking.created.v1`, `booking.confirmed.v1`, `booking.cancelled.v1` | `cavgotrips`, `adminaggregate`, `ikuriye` |
| Navigation progress | `Navigation` | navigation state/snapshots | `navigation.progress.v1`, `navigation.trip.completed.v1` | `cavgotrips`, `adminaggregate`, `cavgomqt` |
| Naviga trip registry | Naviga adapter | local registry of active Naviga trips | no domain event; consumes canonical trip/location events | internal only |
| Delivery lifecycle | `ikuriye` | delivery DB | `delivery.created.v1`, `delivery.assigned.v1`, `delivery.completed.v1` | `adminaggregate`, frontends |
| Admin views | `adminaggregate` | admin read-model DB | normally none; at most `admin.projection.refreshed.v1` for UI invalidation | admin frontends only |

## Non-owning services

- `adminaggregate` is a projection. It must not become the source of truth for trips, bookings, or locations.
- `cavgomqt` is an edge adapter. It translates device protocols into canonical events and delivers commands to devices. It must not translate canonical trip/booking facts into new canonical facts.
- `Navigation` does not own trip lifecycle. It owns navigation progress. A completed nav trip is an input to `cavgotrips`, which decides the canonical trip status.
- `ikuriye` may consume trip/booking/location facts to enrich delivery state, but it must not republish those facts as delivery-owned events.

## Implementation status

- `cavgotrips` dual-publishes its trip lifecycle facts to `cavgo.events` and the legacy `tripservice.trips.updates` fanout. The canonical payload is the stable `trip_id`/`car_id`/`driver_id`/`status` shape, not the internal GORM row.
- `Navigation` publishes `navigation.trip.completed.v1` to `cavgo.events`. `cavgotrips` consumes that queue directly and no longer consumes `cavgomqt.trip.updates`, breaking the completion -> auto-return feedback loop.
- Legacy `cavgomqt.trip.updates` remains only for read models (`adminaggregate`, `ikuriye`) during migration; it is not an input back into trip state.

## Validation and envelope contract

`contracts/scripts/validate-contracts.js` parses every JSON contract, checks draft 2020-12 syntax basics and the required envelope fields, and requires each `event_type` above to have exactly one owner. It also runs positive and negative sample events against every schema. CI enforces these checks (`validate-contracts` in `.github/workflows/ci.yml`), including for contracts-only changes.

Every publisher and consumer uses `schemas/event-envelope.v1.schema.json` as the common envelope contract: no service may invent its own envelope shape. `occurred_at` records when the domain fact happened (Navigation uses trip completion time when available), `recorded_at` may be the publish time, and `event_id` is stable for deduplication. Navigation's completion `event_id` is SHA-256 of event type, `trip_id`, completion time and status; it does not depend on when the event was published.
