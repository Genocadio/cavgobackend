export const MAX_FUTURE_SKEW_MS = 60_000;

/**
 * Shared freshness guard for every adminaggregate read-model location writer.
 * A sample outside the plausible clock window or not strictly newer than the
 * last known observation must never move a car backwards.
 */
export function isFreshLocationSample(
  timestampMs: number,
  latestKnownTimestampMs: number | null | undefined,
  nowMs: number = Date.now()
): boolean {
  if (!Number.isFinite(timestampMs) || timestampMs <= 0) {
    return false;
  }
  if (timestampMs > nowMs + MAX_FUTURE_SKEW_MS) {
    return false;
  }
  if (
    latestKnownTimestampMs != null &&
    Number.isFinite(latestKnownTimestampMs) &&
    timestampMs <= latestKnownTimestampMs
  ) {
    return false;
  }
  return true;
}
