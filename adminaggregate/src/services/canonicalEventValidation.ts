import type { CanonicalEventEnvelope } from "../types";

/** Mirrors contracts/events/vehicle.location.observed.v1.schema.json. */
export const CANONICAL_LOCATION_EVENT_TYPE = "vehicle.location.observed.v1";
export const MAX_FUTURE_SKEW_MS = 60_000;
const EARLIEST_PLAUSIBLE_MS = Date.parse("2020-01-01T00:00:00Z");
const MAX_SPEED_MPS = 45; // 162 km/h
const MAX_ACCURACY_M = 100_000;
const ISO_INSTANT = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/;

export class CanonicalEventValidationError extends Error {
  readonly violations: string[];

  constructor(violations: string[]) {
    super(`invalid canonical event: ${violations.join("; ")}`);
    this.name = "CanonicalEventValidationError";
    this.violations = violations;
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function requireText(violations: string[], field: string, value: unknown): void {
  if (typeof value !== "string" || value.trim() === "") {
    violations.push(`${field} is required`);
  }
}

function parseInstant(
  violations: string[],
  field: string,
  value: unknown
): number | null {
  if (typeof value !== "string" || !ISO_INSTANT.test(value)) {
    violations.push(`${field} must be an ISO-8601 instant`);
    return null;
  }
  const parsed = Date.parse(value);
  if (!Number.isFinite(parsed)) {
    violations.push(`${field} is not a valid instant: ${value}`);
    return null;
  }
  return parsed;
}

function validateNumber(
  violations: string[],
  field: string,
  value: unknown,
  min: number,
  max: number
): void {
  if (value === undefined || value === null) {
    return; // optional unit-bearing fields
  }
  if (typeof value !== "number" || !Number.isFinite(value) || value < min || value > max) {
    violations.push(`${field} is out of range: ${String(value)}`);
  }
}

function validateLocationData(violations: string[], data: Record<string, unknown>): void {
  requireText(violations, "data.car_id", data.car_id);
  if (typeof data.latitude !== "number") {
    violations.push("data.latitude is required");
  } else {
    validateNumber(violations, "data.latitude", data.latitude, -90, 90);
  }
  if (typeof data.longitude !== "number") {
    violations.push("data.longitude is required");
  } else {
    validateNumber(violations, "data.longitude", data.longitude, -180, 180);
  }
  // A producer that forgot the unit conversion must not be silently accepted.
  if (data.speed_kmh !== undefined) {
    violations.push("data.speed_kmh is not allowed (expected data.speed_mps)");
  }
  validateNumber(violations, "data.speed_mps", data.speed_mps, 0, MAX_SPEED_MPS);
  validateNumber(violations, "data.accuracy_m", data.accuracy_m, 0, MAX_ACCURACY_M);
  validateNumber(violations, "data.bearing_deg", data.bearing_deg, 0, 360);
}

/**
 * Dependency-free runtime check of the canonical envelope at consume time.
 * Returns all violations so a rejected delivery can be diagnosed from the DLQ.
 */
export function collectCanonicalEventViolations(
  event: unknown,
  expectedEventType: string,
  nowMs: number = Date.now()
): string[] {
  const violations: string[] = [];
  if (!isRecord(event)) {
    return ["envelope is not an object"];
  }

  requireText(violations, "event_id", event.event_id);
  requireText(violations, "schema_version", event.schema_version);
  requireText(violations, "source_service", event.source_service);
  if (event.event_type !== expectedEventType) {
    violations.push(`event_type=${String(event.event_type)} (expected ${expectedEventType})`);
  }

  const version = event.schema_version;
  const major = expectedEventType.match(/\.v(\d+)$/)?.[1];
  if (typeof version === "string" && /^\d+\.\d+$/.test(version)) {
    if (major && version.split(".")[0] !== major) {
      violations.push(`schema_version=${version} (expected major ${major})`);
    }
  }

  const occurredAt = parseInstant(violations, "occurred_at", event.occurred_at);
  const recordedAt = parseInstant(violations, "recorded_at", event.recorded_at);
  if (occurredAt != null) {
    if (occurredAt > nowMs + MAX_FUTURE_SKEW_MS) {
      violations.push(`occurred_at is future-dated: ${String(event.occurred_at)}`);
    }
    if (occurredAt < EARLIEST_PLAUSIBLE_MS) {
      violations.push(`occurred_at is implausibly old: ${String(event.occurred_at)}`);
    }
  }
  if (recordedAt != null && recordedAt > nowMs + MAX_FUTURE_SKEW_MS) {
    violations.push(`recorded_at is future-dated: ${String(event.recorded_at)}`);
  }
  if (occurredAt != null && recordedAt != null && recordedAt < occurredAt - MAX_FUTURE_SKEW_MS) {
    violations.push("recorded_at precedes occurred_at");
  }

  if (!isRecord(event.data)) {
    violations.push("data is required");
  } else {
    validateLocationData(violations, event.data);
  }

  return violations;
}

/** Throws {@link CanonicalEventValidationError} so the consumer can DLQ the delivery. */
export function validateCanonicalEvent(
  event: CanonicalEventEnvelope<unknown>,
  expectedEventType: string = CANONICAL_LOCATION_EVENT_TYPE,
  nowMs: number = Date.now()
): void {
  const violations = collectCanonicalEventViolations(event, expectedEventType, nowMs);
  if (violations.length > 0) {
    throw new CanonicalEventValidationError(violations);
  }
}
