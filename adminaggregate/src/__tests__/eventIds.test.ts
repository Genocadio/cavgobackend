import test from "node:test";
import assert from "node:assert/strict";

import { deriveEventId } from "../services/eventIds";

test("derives a stable synthetic id for payloads without event_id", () => {
  const raw = JSON.stringify({ trip: { id: 4, status: "ACTIVE" }, timestamp: "2026-11-30T12:00:00Z" });
  const first = deriveEventId("naviga-trip", raw);
  const second = deriveEventId("naviga-trip", raw);

  assert.equal(first, second);
  assert.ok(first.startsWith("naviga-trip:"));
  assert.notEqual(first, deriveEventId("naviga-trip", `${raw} `));
  assert.notEqual(first, deriveEventId("naviga-location", raw));
});
