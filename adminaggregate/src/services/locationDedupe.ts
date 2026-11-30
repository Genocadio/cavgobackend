/**
 * Short-lived idempotency guard for location projections.
 *
 * During the canonical-event migration the same GPS observation can arrive on
 * the legacy fanout exchanges and on `cavgo.events`. Consumers must treat those
 * as one fact. The key is derived from source time and coordinates, so it is
 * stable across representations.
 *
 * This is process-local and now only a secondary guard: the durable
 * (consumer_name, event_id) ledger in processed_events is the cross-replica
 * idempotency boundary. Derived legacy/Naviga events use a deterministic id.
 */
const DEDUPE_TTL_MS = 15 * 60 * 1000;
const seen = new Map<string, number>();

export function normalizeLocationTimestampMs(value: string | number | null | undefined): number | null {
  if (typeof value === "number") {
    if (!Number.isFinite(value)) return null;
    return value < 100_000_000_000 ? value * 1000 : value;
  }
  if (typeof value !== "string") return null;
  const parsed = Date.parse(value);
  return Number.isFinite(parsed) ? parsed : null;
}

export function locationDedupeKey(
  carId: string,
  timestampMs: number,
  latitude: number,
  longitude: number
): string {
  return [
    carId,
    Math.trunc(timestampMs),
    latitude.toFixed(7),
    longitude.toFixed(7),
  ].join("|");
}

export function shouldProcessLocation(key: string): boolean {
  const now = Date.now();
  for (const [cachedKey, expiresAt] of seen) {
    if (expiresAt <= now) seen.delete(cachedKey);
  }

  if (seen.has(key)) return false;
  seen.set(key, now + DEDUPE_TTL_MS);
  return true;
}

export function resetLocationDedupeForTests(): void {
  seen.clear();
}
