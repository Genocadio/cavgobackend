import test from "node:test";
import assert from "node:assert/strict";

import {
  locationDedupeKey,
  normalizeLocationTimestampMs,
  resetLocationDedupeForTests,
  shouldProcessLocation,
} from "../services/locationDedupe";

test("normalizes epoch seconds and ISO timestamps to epoch milliseconds", () => {
  assert.equal(normalizeLocationTimestampMs(1_796_004_010), 1_796_004_010_000);
  assert.equal(normalizeLocationTimestampMs(1_796_004_010_194), 1_796_004_010_194);
  assert.equal(
    normalizeLocationTimestampMs("2026-11-30T02:00:10.194Z"),
    Date.parse("2026-11-30T02:00:10.194Z")
  );
  assert.equal(normalizeLocationTimestampMs("not-a-date"), null);
});

test("deduplicates canonical and legacy representations of one GPS sample", () => {
  resetLocationDedupeForTests();

  const canonicalKey = locationDedupeKey(
    "2",
    Date.parse("2026-11-30T02:00:10.194Z"),
    -1.9546684,
    30.052621
  );
  const legacyKey = locationDedupeKey("2", 1_796_004_010_194, -1.9546684, 30.0526210);

  assert.equal(canonicalKey, legacyKey);
  assert.equal(shouldProcessLocation(canonicalKey), true);
  assert.equal(shouldProcessLocation(legacyKey), false);
});

test("keeps distinct observations", () => {
  resetLocationDedupeForTests();

  const first = locationDedupeKey("2", 1_796_004_010_194, -1.9546684, 30.052621);
  const second = locationDedupeKey("2", 1_796_004_016_194, -1.9546684, 30.052621);

  assert.equal(shouldProcessLocation(first), true);
  assert.equal(shouldProcessLocation(second), true);
});
