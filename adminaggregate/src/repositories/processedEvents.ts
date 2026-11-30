import { and, eq } from "drizzle-orm";
import { db } from "../db/client";
import { processedEvents } from "../db/schema";

export const CANONICAL_EVENTS_CONSUMER = "adminaggregate.canonical.events";
export const NAVIGA_TRIP_CONSUMER = "adminaggregate.naviga.trip.updates";
export const NAVIGA_LOCATION_CONSUMER = "adminaggregate.naviga.location.updates";

/**
 * Atomically claims (consumer_name, event_id) in the durable ledger.
 * `ON CONFLICT DO NOTHING ... RETURNING` means exactly one concurrent replica
 * observes a claim; the others get an empty result and must skip the event.
 */
export async function claimEventId(consumerName: string, eventId: string): Promise<boolean> {
  const claimed = await db
    .insert(processedEvents)
    .values({ consumerName, eventId })
    .onConflictDoNothing()
    .returning({ eventId: processedEvents.eventId });

  return claimed.length > 0;
}

/**
 * Drops a claim when processing failed. The consumer already rejected/DLQ'd the
 * delivery, so a later replay of the same event must be allowed to retry.
 */
export async function releaseEventId(consumerName: string, eventId: string): Promise<void> {
  await db
    .delete(processedEvents)
    .where(
      and(
        eq(processedEvents.consumerName, consumerName),
        eq(processedEvents.eventId, eventId)
      )
    );
}
