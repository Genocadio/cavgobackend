import { desc, eq } from "drizzle-orm";
import { db } from "../db/client";
import { carLocations, cars } from "../db/schema";

export interface CarLocationData {
  carId: string;
  driverId: string | null;
  latitude: number;
  longitude: number;
  speed: number | null;
  bearing: number | null;
  accuracy: number | null;
  timestamp: number;
}

export async function createCarLocation(location: CarLocationData): Promise<void> {
  await db.insert(carLocations).values({
    carId: location.carId,
    driverId: location.driverId,
    latitude: location.latitude,
    longitude: location.longitude,
    speed: location.speed,
    bearing: location.bearing,
    accuracy: location.accuracy,
    timestamp: new Date(location.timestamp),
  });
}

/**
 * DB-backed latest observation for a car. Both the history table and the
 * `cars.current_location` projection participate: the Naviga trip handler used
 * to write only the projection, so either can be ahead of the other.
 */
export async function getLatestLocationTimestampMs(carId: string): Promise<number | null> {
  const [latestHistory] = await db
    .select({ timestamp: carLocations.timestamp })
    .from(carLocations)
    .where(eq(carLocations.carId, carId))
    .orderBy(desc(carLocations.timestamp))
    .limit(1);
  const [car] = await db
    .select({ timestamp: cars.currentLocationTimestamp })
    .from(cars)
    .where(eq(cars.id, carId))
    .limit(1);

  const candidates = [
    latestHistory?.timestamp?.getTime(),
    car?.timestamp?.getTime(),
  ].filter((value): value is number => typeof value === "number" && Number.isFinite(value));

  return candidates.length > 0 ? Math.max(...candidates) : null;
}
