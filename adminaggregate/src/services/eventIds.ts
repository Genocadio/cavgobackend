import { createHash } from "node:crypto";

/**
 * Legacy/Naviga envelopes have no canonical `event_id`. Derive a deterministic
 * id from the raw payload so redeliveries of the same message share one durable
 * dedupe key (the contract allows deterministic ids for derived bridges).
 */
export function deriveEventId(prefix: string, rawMessage: string): string {
  const digest = createHash("sha256").update(rawMessage).digest("hex");
  return `${prefix}:${digest}`;
}
