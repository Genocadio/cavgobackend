import test from "node:test";
import assert from "node:assert/strict";

import { MAX_FUTURE_SKEW_MS, isFreshLocationSample } from "../services/locationFreshness";

const NOW = Date.parse("2026-11-30T12:00:00.000Z");

test("accepts strictly newer samples and an empty history", () => {
  assert.equal(isFreshLocationSample(NOW - 1000, null, NOW), true);
  assert.equal(isFreshLocationSample(NOW - 1000, NOW - 5000, NOW), true);
});

test("rejects stale and out-of-order samples", () => {
  assert.equal(isFreshLocationSample(NOW - 5000, NOW - 1000, NOW), false);
  assert.equal(isFreshLocationSample(NOW - 1000, NOW - 1000, NOW), false);
});

test("rejects future-dated samples beyond the skew tolerance", () => {
  assert.equal(isFreshLocationSample(NOW + MAX_FUTURE_SKEW_MS - 1, null, NOW), true);
  assert.equal(isFreshLocationSample(NOW + MAX_FUTURE_SKEW_MS + 1, null, NOW), false);
});

test("rejects invalid timestamps", () => {
  assert.equal(isFreshLocationSample(Number.NaN, null, NOW), false);
  assert.equal(isFreshLocationSample(0, null, NOW), false);
  assert.equal(isFreshLocationSample(-1000, null, NOW), false);
});
