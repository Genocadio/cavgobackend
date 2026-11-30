import test from "node:test";
import assert from "node:assert/strict";

import {
  CANONICAL_LOCATION_EVENT_TYPE,
  CanonicalEventValidationError,
  collectCanonicalEventViolations,
  validateCanonicalEvent,
} from "../services/canonicalEventValidation";

const NOW = Date.parse("2026-11-30T12:00:00.000Z");

function validEvent() {
  return {
    event_id: "loc-1",
    event_type: CANONICAL_LOCATION_EVENT_TYPE,
    schema_version: "1.0",
    occurred_at: "2026-11-30T11:59:58.000Z",
    recorded_at: "2026-11-30T11:59:59.000Z",
    source_service: "cavgomqt",
    data: {
      car_id: "2",
      latitude: -1.9546684,
      longitude: 30.052621,
      speed_mps: 9.861,
      accuracy_m: 12.5,
      bearing_deg: 180,
    },
  };
}

test("accepts a well-formed canonical location event", () => {
  assert.deepEqual(collectCanonicalEventViolations(validEvent(), CANONICAL_LOCATION_EVENT_TYPE, NOW), []);
  assert.doesNotThrow(() => validateCanonicalEvent(validEvent(), CANONICAL_LOCATION_EVENT_TYPE, NOW));
});

test("rejects missing envelope fields and the wrong event type", () => {
  const event = validEvent() as Record<string, unknown>;
  delete event.event_id;
  event.event_type = "vehicle.status.updated.v1";

  const violations = collectCanonicalEventViolations(event, CANONICAL_LOCATION_EVENT_TYPE, NOW);
  assert.ok(violations.some((v) => v.includes("event_id is required")));
  assert.ok(violations.some((v) => v.includes("expected vehicle.location.observed.v1")));
});

test("rejects a schema version from another major", () => {
  const event = { ...validEvent(), schema_version: "2.0" };
  const violations = collectCanonicalEventViolations(event, CANONICAL_LOCATION_EVENT_TYPE, NOW);
  assert.ok(violations.some((v) => v.includes("schema_version=2.0")));
});

test("validates unit-bearing payload fields", () => {
  const event = validEvent();
  const violations = collectCanonicalEventViolations({
    ...event,
    data: {
      ...event.data,
      speed_mps: -1,
      accuracy_m: -5,
      bearing_deg: 400,
      latitude: 91,
    },
  }, CANONICAL_LOCATION_EVENT_TYPE, NOW);

  assert.ok(violations.some((v) => v.includes("data.speed_mps")));
  assert.ok(violations.some((v) => v.includes("data.accuracy_m")));
  assert.ok(violations.some((v) => v.includes("data.bearing_deg")));
  assert.ok(violations.some((v) => v.includes("data.latitude")));
});

test("rejects unconverted km/h payloads", () => {
  const event = validEvent();
  const violations = collectCanonicalEventViolations({
    ...event,
    data: { ...event.data, speed_kmh: 35 },
  }, CANONICAL_LOCATION_EVENT_TYPE, NOW);
  assert.ok(violations.some((v) => v.includes("speed_kmh is not allowed")));
});

test("rejects future-dated and implausibly old timestamps", () => {
  const future = { ...validEvent(), occurred_at: "2026-11-30T12:01:01.000Z" };
  assert.ok(collectCanonicalEventViolations(future, CANONICAL_LOCATION_EVENT_TYPE, NOW)
    .some((v) => v.includes("future-dated")));

  const old = { ...validEvent(), occurred_at: "2019-01-01T00:00:00.000Z" };
  assert.ok(collectCanonicalEventViolations(old, CANONICAL_LOCATION_EVENT_TYPE, NOW)
    .some((v) => v.includes("implausibly old")));
});

test("rejects recorded_at before occurred_at", () => {
  const event = { ...validEvent(), recorded_at: "2026-11-30T11:58:00.000Z" };
  assert.ok(collectCanonicalEventViolations(event, CANONICAL_LOCATION_EVENT_TYPE, NOW)
    .some((v) => v.includes("recorded_at precedes occurred_at")));
});

test("throws a validation error carrying all violations", () => {
  const broken = { ...validEvent(), event_id: "", data: { ...validEvent().data, longitude: null } };
  assert.throws(
    () => validateCanonicalEvent(broken, CANONICAL_LOCATION_EVENT_TYPE, NOW),
    (error: unknown) => {
      assert.ok(error instanceof CanonicalEventValidationError);
      assert.ok(error.violations.length >= 2);
      return true;
    }
  );
});
