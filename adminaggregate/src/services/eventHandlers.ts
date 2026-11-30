import type { VehicleEvent, DriverEvent, LocationUpdate, VehicleResponseDto, CompanyUserResponseDto, CurreLocation, TripEventMessage, RemoteTrip, NavigaTripUpdateEvent, NavigaLocationUpdateEvent, NavigaLocationDto, TripServiceEvent, TripSnapshot, Trip, CanonicalEventEnvelope, VehicleLocationObservedData } from "../types";
import { mapVehicleResponseDtoToCar } from "../mappers/vehicleMapper";
import { mapCompanyUserResponseDtoToDriver } from "../mappers/driverMapper";
import { mapRemoteTripToLocalTrip, mapTripServiceTripToLocalTrip } from "../mappers/tripMapper";
import * as carRepository from "../repositories/cars";
import * as driverRepository from "../repositories/drivers";
import * as assignmentRepository from "../repositories/assignments";
import * as carLocationRepository from "../repositories/carLocations";
import * as tripRepository from "../repositories/trips";
import * as metricsRepository from "../repositories/metrics";
import * as snapshotRepository from "../repositories/snapshots";
import { updateTripMetrics } from "./tripMetricsService";
import * as syncService from "./syncService";
import * as tripOccupancyService from "./tripOccupancyService";
import { pubsub, TRIGGERS } from "./pubsub";
import { locationDedupeKey, normalizeLocationTimestampMs, shouldProcessLocation } from "./locationDedupe";
import { isFreshLocationSample } from "./locationFreshness";
import { CANONICAL_LOCATION_EVENT_TYPE, validateCanonicalEvent } from "./canonicalEventValidation";
import { deriveEventId } from "./eventIds";
import {
  CANONICAL_EVENTS_CONSUMER,
  NAVIGA_LOCATION_CONSUMER,
  NAVIGA_TRIP_CONSUMER,
  claimEventId,
  releaseEventId,
} from "../repositories/processedEvents";

/** Missing/NaN/Infinity means "not reported" — never a measured zero. */
function finiteOrNull(value: number | null | undefined): number | null {
  return typeof value === "number" && Number.isFinite(value) ? value : null;
}

/** 162 km/h — anything above is a GPS/clock glitch, not a vehicle speed. */
const MAX_PLAUSIBLE_SPEED_KMH = 162;

function speedKmhOrNull(value: number | null | undefined): number | null {
  const kmh = finiteOrNull(value);
  if (kmh == null) return null;
  return Math.min(Math.max(kmh, 0), MAX_PLAUSIBLE_SPEED_KMH);
}

/** Naviga/canonical GPS samples are m/s; cars.current_location stores km/h. */
function kmhOrNull(value: number | null | undefined): number | null {
  const metresPerSecond = finiteOrNull(value);
  if (metresPerSecond == null) return null;
  return speedKmhOrNull(metresPerSecond * 3.6);
}

interface NormalizedVehicleLocation {
  carId: string;
  timestampMs: number;
  latitude: number;
  longitude: number;
  speedKmh: number | null;
  bearing: number | null;
  accuracy: number | null;
  source: string;
}

/**
 * Durable idempotency guard. A failed delivery releases its claim so the DLQ
 * replay can retry; a successful one stays claimed forever.
 */
async function withClaimedEvent(
  consumerName: string,
  eventId: string,
  apply: () => Promise<void>
): Promise<boolean> {
  if (!(await claimEventId(consumerName, eventId))) {
    console.log(JSON.stringify({
      level: "DEBUG",
      event: "EVENT_DUPLICATE_SKIPPED",
      consumerName,
      eventId,
    }));
    return false;
  }

  try {
    await apply();
    return true;
  } catch (error) {
    try {
      await releaseEventId(consumerName, eventId);
    } catch (releaseError) {
      console.error(JSON.stringify({
        level: "ERROR",
        event: "EVENT_CLAIM_RELEASE_FAILED",
        consumerName,
        eventId,
        error: releaseError instanceof Error ? releaseError.message : String(releaseError),
      }));
    }
    throw error;
  }
}

/** Common projection writer. Legacy and canonical representations share a dedupe key. */
async function persistVehicleLocation(sample: NormalizedVehicleLocation): Promise<boolean> {
  const key = locationDedupeKey(sample.carId, sample.timestampMs, sample.latitude, sample.longitude);
  if (!shouldProcessLocation(key)) {
    console.log(JSON.stringify({
      level: "DEBUG",
      event: "VEHICLE_LOCATION_DUPLICATE_SKIPPED",
      carId: sample.carId,
      timestamp: sample.timestampMs,
      source: sample.source,
    }));
    return false;
  }

  // Shared freshness guard: no future-dated or out-of-order sample may move a
  // car's read model backwards, regardless of which exchange delivered it.
  const latestTimestampMs = await carLocationRepository.getLatestLocationTimestampMs(sample.carId);
  if (!isFreshLocationSample(sample.timestampMs, latestTimestampMs)) {
    console.warn(JSON.stringify({
      level: "WARN",
      event: "VEHICLE_LOCATION_STALE_SKIPPED",
      carId: sample.carId,
      timestamp: sample.timestampMs,
      latestTimestamp: latestTimestampMs,
      source: sample.source,
    }));
    return false;
  }

  const assignment = await assignmentRepository.getDriverCarAssignmentByCarId(sample.carId);
  const currentLocation: CurreLocation = {
    location: { lat: sample.latitude, lng: sample.longitude },
    speed: sample.speedKmh,
    bearing: sample.bearing,
    timestamp: sample.timestampMs,
  };

  await carRepository.updateCarLocation(sample.carId, currentLocation);
  await carLocationRepository.createCarLocation({
    carId: sample.carId,
    driverId: assignment?.driver?.id || null,
    latitude: sample.latitude,
    longitude: sample.longitude,
    speed: sample.speedKmh,
    bearing: sample.bearing,
    accuracy: sample.accuracy,
    timestamp: sample.timestampMs,
  });
  return true;
}

export async function handleVehicleEvent(message: Buffer): Promise<void> {
  const event: VehicleEvent = JSON.parse(message.toString());

  if (event.event === "CREATE" || event.event === "UPDATE") {
    const vehicleData = event.data as VehicleResponseDto;
    const car = mapVehicleResponseDtoToCar(vehicleData);

    // Upsert vehicle
    const existing = await carRepository.getCarById(car.id);
    if (existing) {
      await carRepository.updateCar(car);
    } else {
      await carRepository.createCar(car);
    }

    // Handle driver assignment. Only a real change should close an active trip;
    // a routine vehicle UPDATE must not cancel a live trip.
    const existingAssignment = await assignmentRepository.getDriverCarAssignmentByCarId(car.id);
    if (vehicleData.driver) {
      const driverId = String(vehicleData.driver.id);
      if (!existingAssignment?.driver?.id || existingAssignment.driver.id !== driverId) {
        await tripOccupancyService.closeTripsForCar(car.id, "vehicle_driver_changed");
      }
      await assignmentRepository.ensureDriverCarAssignment(driverId, car.id);
    } else {
      // Vehicle has no driver - clear the trip projection before nulling the
      // assignment, otherwise getActiveTripByCarId still sees the old trip.
      await tripOccupancyService.closeTripsForCar(car.id, "vehicle_unassigned");
      await assignmentRepository.removeDriverFromAssignment(car.id);
    }
  } else if (event.event === "DELETE") {
    const deleteData = event.data as { vehicleId: number };
    const vehicleId = String(deleteData.vehicleId);

    // Clear assignment first
    await tripOccupancyService.closeTripsForCar(vehicleId, "vehicle_deleted");
    await assignmentRepository.removeDriverFromAssignment(vehicleId);
    // Then delete the vehicle
    await carRepository.deleteCar(vehicleId);
  } else if (event.event === "DRIVER_ASSIGNMENT") {
    const assignmentData = event.data as { vehicleId: number; driverId: number };
    const vehicleId = String(assignmentData.vehicleId);
    const driverId = String(assignmentData.driverId);

    const existingAssignment = await assignmentRepository.getDriverCarAssignmentByCarId(vehicleId);
    if (!existingAssignment?.driver?.id || existingAssignment.driver.id !== driverId) {
      await tripOccupancyService.closeTripsForCar(vehicleId, "vehicle_driver_reassigned");
    }

    // Ensure 1:1 assignment (this will remove old assignments)
    await assignmentRepository.ensureDriverCarAssignment(driverId, vehicleId);
  }
}

export async function handleDriverEvent(message: Buffer): Promise<void> {
  const event: DriverEvent = JSON.parse(message.toString());

  if (event.event === "CREATE" || event.event === "UPDATE") {
    const driverData = event.data as CompanyUserResponseDto;
    const driver = mapCompanyUserResponseDtoToDriver(driverData);

    // Upsert driver
    const existing = await driverRepository.getDriverById(driver.id);
    if (existing) {
      await driverRepository.updateDriver(driver);
    } else {
      await driverRepository.createDriver(driver);
    }

    // Handle vehicle assignment. Only a real change should close an active
    // trip; routine driver UPDATE events must leave live trips alone.
    const existingAssignment = await assignmentRepository.getDriverCarAssignmentByDriverId(driver.id);
    if (driverData.vehicle) {
      const vehicleId = String(driverData.vehicle.id);
      if (!existingAssignment?.car?.id || existingAssignment.car.id !== vehicleId) {
        await tripOccupancyService.closeTripsForDriver(driver.id, "driver_vehicle_changed");
      }
      await assignmentRepository.ensureDriverCarAssignment(driver.id, vehicleId);
    } else {
      // Driver has no vehicle - close any trips before nulling the assignment.
      await tripOccupancyService.closeTripsForDriver(driver.id, "driver_unassigned");
      await assignmentRepository.removeAssignmentByDriverId(driver.id);
    }
  } else if (event.event === "DELETE") {
    const deleteData = event.data as { driverId: number };
    const driverId = String(deleteData.driverId);

    // Clear assignment first
    await tripOccupancyService.closeTripsForDriver(driverId, "driver_deleted");
    await assignmentRepository.removeAssignmentByDriverId(driverId);
    // Then delete the driver
    await driverRepository.deleteDriver(driverId);
  }
}

export async function handleLocationUpdate(message: Buffer): Promise<void> {
  const update: LocationUpdate = JSON.parse(message.toString());
  const carId = String(update.car_id);

  if (update.current_latitude == null || update.current_longitude == null) {
    console.warn(`Skipping location update for car ${carId}: missing latitude or longitude`);
    return;
  }

  const timestampMs = normalizeLocationTimestampMs(update.timestamp);
  if (timestampMs == null) {
    console.warn(`Skipping location update for car ${carId}: invalid timestamp ${update.timestamp}`);
    return;
  }

  await persistVehicleLocation({
    carId,
    timestampMs,
    latitude: update.current_latitude,
    longitude: update.current_longitude,
    speedKmh: speedKmhOrNull(update.current_speed),
    bearing: finiteOrNull(update.bearing),
    accuracy: finiteOrNull(update.accuracy),
    source: "legacy.vehicle.location.updates.fanout",
  });
}

/** Canonical path. Same fact as the legacy handler, explicit units in the envelope. */
export async function handleCanonicalEvent(message: Buffer): Promise<void> {
  const event: CanonicalEventEnvelope = JSON.parse(message.toString());

  // Invalid deliveries throw so consumeQueue can publish them to cavgo.events.dlx.
  validateCanonicalEvent(event, CANONICAL_LOCATION_EVENT_TYPE);

  await withClaimedEvent(CANONICAL_EVENTS_CONSUMER, event.event_id, async () => {
    const data = event.data as unknown as VehicleLocationObservedData;
    const timestampMs = normalizeLocationTimestampMs(event.occurred_at);
    if (timestampMs == null) {
      throw new Error(`invalid occurred_at for canonical event ${event.event_id}`);
    }

    await persistVehicleLocation({
      carId: String(data.car_id),
      timestampMs,
      latitude: data.latitude,
      longitude: data.longitude,
      speedKmh: kmhOrNull(data.speed_mps),
      bearing: finiteOrNull(data.bearing_deg),
      accuracy: finiteOrNull(data.accuracy_m),
      source: "canonical.vehicle.location.observed.v1",
    });
  });
}

export async function handleTripEvent(message: Buffer): Promise<void> {
  const rawMessage = message.toString();
  const event: TripEventMessage = JSON.parse(rawMessage);
  const remoteTrip = event.data;

  // LOG: What's received from RabbitMQ
  console.log(JSON.stringify({
    level: "INFO",
    event: "TRIP_EVENT_RECEIVED",
    source: "rabbitmq",
    tripId: remoteTrip.id,
    eventType: event.event,
    received: {
      tripId: remoteTrip.id,
      vehicleId: remoteTrip.vehicle_id,
      vehicleFromNested: remoteTrip.vehicle?.id,
      status: remoteTrip.status,
      routeId: remoteTrip.route_id,
      route: remoteTrip.route ? {
        origin: remoteTrip.route.origin ? {
          id: remoteTrip.route.origin.id,
          latitude: remoteTrip.route.origin.latitude,
          longitude: remoteTrip.route.origin.longitude,
        } : null,
        destination: remoteTrip.route.destination ? {
          id: remoteTrip.route.destination.id,
          latitude: remoteTrip.route.destination.latitude,
          longitude: remoteTrip.route.destination.longitude,
        } : null,
        distanceMeters: remoteTrip.route.distance_meters,
      } : null,
      waypointsCount: remoteTrip.waypoints?.length ?? 0,
      waypoints: remoteTrip.waypoints?.map(wp => ({
        id: wp.id,
        locationId: wp.location_id,
        order: wp.order,
        hasLocation: !!wp.location,
        location: wp.location ? {
          id: wp.location.id,
          latitude: wp.location.latitude,
          longitude: wp.location.longitude,
        } : null,
      })) ?? [],
      driverPhone: remoteTrip.vehicle?.driver?.phone,
    },
  }));

  // Extract vehicle ID
  const vehicleId = remoteTrip.vehicle_id
    ? String(remoteTrip.vehicle_id)
    : remoteTrip.vehicle?.id
    ? String(remoteTrip.vehicle.id)
    : null;

  if (!vehicleId) {
    console.warn(JSON.stringify({
      level: "WARN",
      event: "TRIP_EVENT_SKIPPED",
      reason: "missing_vehicle_id",
      tripId: remoteTrip.id,
    }));
    return;
  }

  // Find driver by phone number if vehicle has driver info
  let driverId: string | null = null;
  if (remoteTrip.vehicle?.driver?.phone) {
    const driver = await driverRepository.getDriverByPhone(remoteTrip.vehicle.driver.phone);
    driverId = driver?.id || null;
  }

  // Map remote trip to local trip with validation
  let localTrip: Trip;
  try {
    localTrip = await mapRemoteTripToLocalTrip(remoteTrip, vehicleId, driverId);
  } catch (mappingError) {
    const mappingMessage = mappingError instanceof Error ? mappingError.message : String(mappingError);
    if (mappingMessage.includes("missing local locations") || mappingMessage.includes("missing from local storage")) {
      console.warn(JSON.stringify({
        level: "WARN",
        event: "TRIP_MAPPING_LOCATION_REFRESH",
        tripId: remoteTrip.id,
        message: "Refreshing locations before retrying trip mapping",
      }));
      await syncService.syncLocations();
      try {
        localTrip = await mapRemoteTripToLocalTrip(remoteTrip, vehicleId, driverId);
      } catch (retryError) {
        console.error(JSON.stringify({
          level: "ERROR",
          event: "TRIP_MAPPING_FAILED",
          tripId: remoteTrip.id,
          vehicleId,
          driverId,
          error: retryError instanceof Error ? retryError.message : String(retryError),
          reason: "Trip validation failed - missing or invalid locations",
          remoteSummary: {
            id: remoteTrip.id,
            status: remoteTrip.status,
            routePresent: !!remoteTrip.route,
            routeHasOrigin: !!(remoteTrip.route && remoteTrip.route.origin),
            routeHasDestination: !!(remoteTrip.route && remoteTrip.route.destination),
            waypointsCount: remoteTrip.waypoints?.length ?? 0,
            waypoints: (remoteTrip.waypoints || []).map(wp => ({
              id: wp.id,
              locationId: wp.location_id,
              hasLocation: !!wp.location,
              order: wp.order,
            })),
          },
        }));
        return;
      }
    }

    console.error(JSON.stringify({
      level: "ERROR",
      event: "TRIP_MAPPING_FAILED",
      tripId: remoteTrip.id,
      vehicleId,
      driverId,
      error: mappingError instanceof Error ? mappingError.message : String(mappingError),
      reason: "Trip validation failed - missing or invalid locations",
      remoteSummary: {
        id: remoteTrip.id,
        status: remoteTrip.status,
        routePresent: !!remoteTrip.route,
        routeHasOrigin: !!(remoteTrip.route && remoteTrip.route.origin),
        routeHasDestination: !!(remoteTrip.route && remoteTrip.route.destination),
        waypointsCount: remoteTrip.waypoints?.length ?? 0,
        waypoints: (remoteTrip.waypoints || []).map(wp => ({
          id: wp.id,
          locationId: wp.location_id,
          hasLocation: !!wp.location,
          order: wp.order,
        })),
      },
    }));
    // Skip trip creation/update when validation fails
    return;
  }

  // LOG: What's processed (after mapping)
  console.log(JSON.stringify({
    level: "INFO",
    event: "TRIP_EVENT_PROCESSED",
    source: "mapper",
    tripId: localTrip.id,
    processed: {
      tripId: localTrip.id,
      vehicleId,
      driverId,
      status: localTrip.status,
      origin: {
        id: localTrip.origin.id,
        lat: localTrip.origin.lat,
        lng: localTrip.origin.lng,
        address: localTrip.origin.addres,
      },
      destinationsCount: localTrip.destinations.length,
      destinations: localTrip.destinations.map(dest => ({
        id: dest.id,
        index: dest.index,
        lat: dest.lat,
        lng: dest.lng,
        address: dest.addres,
        fare: dest.fare,
      })),
      totalDistance: localTrip.totalDistance,
      assignmentId: localTrip.carDriver.car.id,
    },
  }));

  // Upsert trip (check if exists, update or create)
  const existing = await tripRepository.getTripById(localTrip.id);
  const wasCompleted = existing?.status === "completed";
  const wasInProgress = existing?.status === "in_progress";

  // Reconcile totalDistance: preserve existing if mapped is 0, but allow
  // updating when the reported remaining distance to the final destination
  // is greater than known totals.
  const existingTotal = existing?.totalDistance ?? 0;
  const mappedTotal = typeof localTrip.totalDistance === 'number' && isFinite(localTrip.totalDistance) ? localTrip.totalDistance : 0;
  let reconciledTotal = mappedTotal;
  const lastDest = localTrip.destinations && localTrip.destinations.length > 0 ? localTrip.destinations[localTrip.destinations.length - 1] : null;
  const lastRemaining = lastDest && typeof lastDest.remainingDistance === 'number' && isFinite(lastDest.remainingDistance) ? lastDest.remainingDistance : null;

  if (lastRemaining != null) {
    if (lastRemaining > Math.max(existingTotal, mappedTotal)) {
      reconciledTotal = lastRemaining;
    } else if (mappedTotal === 0 && existingTotal > 0) {
      reconciledTotal = existingTotal;
    } else {
      reconciledTotal = mappedTotal;
    }
  } else {
    if (mappedTotal === 0 && existingTotal > 0) reconciledTotal = existingTotal;
  }

  localTrip.totalDistance = reconciledTotal;

  if (existing) {
    await tripRepository.updateTrip(localTrip);
  } else {
    await tripRepository.createTrip(localTrip);
    // Create initial snapshot with all seats available
    await snapshotRepository.createInitialSnapshot(localTrip, localTrip.carDriver.car.capacity);
  }

  // LOG: What's saved (after database operations)
  const savedTrip = await tripRepository.getTripById(localTrip.id);
  console.log(JSON.stringify({
    level: "INFO",
    event: "TRIP_EVENT_SAVED",
    source: "repository",
    tripId: localTrip.id,
    action: existing ? "updated" : "created",
    saved: {
      tripId: savedTrip?.id,
      status: savedTrip?.status,
      origin: savedTrip?.origin ? {
        id: savedTrip.origin.id,
        lat: savedTrip.origin.lat,
        lng: savedTrip.origin.lng,
        address: savedTrip.origin.addres,
      } : null,
      destinationsCount: savedTrip?.destinations.length ?? 0,
      destinations: savedTrip?.destinations.map(dest => ({
        id: dest.id,
        index: dest.index,
        lat: dest.lat,
        lng: dest.lng,
        address: dest.addres,
        fare: dest.fare,
      })) ?? [],
      totalDistance: savedTrip?.totalDistance,
      vehicleId: savedTrip?.carDriver.car.id,
      driverId: savedTrip?.carDriver.driver?.id ?? null,
    },
  }));

  // Update metrics for all trip create/update/cancel events
  // Note: Revenue/fare is set to 0 as it will be sourced from bookings data (not yet integrated)
  await updateTripMetrics({
    trip: localTrip,
    vehicleId,
    driverId,
    existingTrip: existing,
    tripDistance: localTrip.totalDistance,
    tripFare: 0, // Revenue will come from bookings, not from trip route_price/price
    startedAt: remoteTrip.departure_time || undefined,
    completedAt: remoteTrip.completion_time || undefined,
  });

  // Publish subscription update for company trips
  // Get company ID from the saved trip's car
  if (savedTrip) {
    const companyId = savedTrip.carDriver.car.companyId;
    // Only publish if trip is active (scheduled or in_progress)
    if (savedTrip.status === "scheduled" || savedTrip.status === "in_progress") {
      const activeTrips = await tripRepository.getActiveTripsByCompanyId(companyId);
      pubsub.publish(TRIGGERS.COMPANY_TRIPS_UPDATED(companyId), {
        activeCompanyTrips: activeTrips,
      });
    } else {
      // Trip completed or cancelled - still publish to remove it from active list
      const activeTrips = await tripRepository.getActiveTripsByCompanyId(companyId);
      pubsub.publish(TRIGGERS.COMPANY_TRIPS_UPDATED(companyId), {
        activeCompanyTrips: activeTrips,
      });
    }

    // Publish individual trip update
    pubsub.publish(TRIGGERS.TRIP_UPDATED(savedTrip.id), {
      trip: savedTrip,
    });
  }
}

export async function handleNavigaTripUpdate(message: Buffer): Promise<void> {
  const rawMessage = message.toString();
  const event: NavigaTripUpdateEvent = JSON.parse(rawMessage);

  // Naviga has no canonical event_id; derive one from the raw payload so a
  // redelivery of this trip update is skipped durably across replicas.
  await withClaimedEvent(NAVIGA_TRIP_CONSUMER, deriveEventId("naviga-trip", rawMessage), async () => {
    console.log(JSON.stringify({
      level: "INFO",
      event: "NAVIGA_TRIP_UPDATE_RECEIVED",
      tripId: event.trip.id,
      carId: event.trip.carId,
      status: event.trip.status,
      source: event.source,
      timestamp: event.timestamp,
      waypointProgressesCount: event.trip.waypointProgresses?.length ?? 0,
    }));

    // Get the trip by Naviga trip ID (converted to string)
    const tripId = String(event.trip.id);

    // A Naviga delete is terminal even when the local trip row is already gone.
    // Handle it before the "trip not found" short circuit so stale snapshots and
    // subscriptions are still cleared.
    if (event.trip.status === "DELETED") {
      await tripOccupancyService.finalizeTerminalTrip("deleted", {
        id: tripId,
        vehicle_id: event.trip.carId,
      });
      return;
    }

    let trip = await tripRepository.getTripById(tripId);

    if (!trip) {
      console.warn(JSON.stringify({
        level: "WARN",
        event: "NAVIGA_TRIP_UPDATE_SKIPPED",
        reason: "trip_not_found",
        tripId: tripId,
      }));
      return;
    }

    // Update trip status if needed
    let statusChanged = false;
    if (event.trip.status === "COMPLETED" && trip.status !== "completed") {
      trip.status = "completed";
      statusChanged = true;
    } else if (event.trip.status === "ACTIVE" && trip.status === "scheduled") {
      trip.status = "in_progress";
      statusChanged = true;
    }

    // Update waypoint progresses: match by waypointIndex to destination index
    if (event.trip.waypointProgresses && event.trip.waypointProgresses.length > 0) {
      console.log(JSON.stringify({
        level: "DEBUG",
        event: "PROCESSING_WAYPOINT_PROGRESSES",
        tripId: tripId,
        waypointProgressesCount: event.trip.waypointProgresses.length,
        destinationsCount: trip.destinations.length,
        waypointProgresses: event.trip.waypointProgresses.map(wp => ({
          waypointIndex: wp.waypointIndex,
          waypointId: wp.waypointId,
          waypointName: wp.waypointName,
          state: wp.state,
          remainingDistance: wp.remainingDistance,
        })),
        destinations: trip.destinations.map(d => ({
          id: d.id,
          index: d.index,
          addres: d.addres,
        })),
      }));

      for (const wp of event.trip.waypointProgresses) {
        // waypointIndex 0 is the origin (published when includeOrigin=true), not a
        // destination. Destinations are 1-based; destination.index is 0-based.
        if (wp.waypointIndex <= 0) {
          console.log(JSON.stringify({
            level: "DEBUG",
            event: "NAVIGA_ORIGIN_PROGRESS_SKIPPED",
            tripId: tripId,
            waypointIndex: wp.waypointIndex,
            waypointId: wp.waypointId,
            reason: "origin_is_not_a_destination",
          }));
          continue;
        }
        const destination = trip.destinations.find(d => d.index === wp.waypointIndex - 1);

        if (destination) {
          // Update remaining distance and time
          destination.remainingDistance = wp.remainingDistance;
          destination.passedTime = wp.remainingTime;

          // Update isPassede based on waypoint state
          if (wp.state === "DONE" || wp.state === "ARRIVED") {
            destination.isPassede = true;
          }

          console.log(JSON.stringify({
            level: "DEBUG",
            event: "WAYPOINT_PROGRESS_UPDATED",
            tripId: tripId,
            waypointIndex: wp.waypointIndex,
            waypointId: wp.waypointId,
            destinationId: destination.id,
            destinationIndex: destination.index,
            destinationAddress: destination.addres,
            remainingDistance: wp.remainingDistance,
            remainingTime: wp.remainingTime,
            state: wp.state,
            isPassede: destination.isPassede,
          }));
        } else {
          // Check if this is the final route destination that might be missing
          const isFinalDestination = wp.waypointIndex === trip.destinations.length + 1;

          console.warn(JSON.stringify({
            level: "WARN",
            event: "WAYPOINT_DESTINATION_NOT_FOUND",
            tripId: tripId,
            waypointId: wp.waypointId,
            waypointIndex: wp.waypointIndex,
            waypointName: wp.waypointName,
            isFinalDestination,
            expectedDestinationIndex: wp.waypointIndex - 1,
            availableDestinations: trip.destinations.map(d => ({
              id: d.id,
              index: d.index,
              addres: d.addres,
            })),
            maxDestinationIndex: Math.max(...trip.destinations.map(d => d.index)),
          }));

          // If this appears to be the final destination and it's missing,
          // we should consider this a data integrity issue
          if (isFinalDestination) {
            console.error(JSON.stringify({
              level: "ERROR",
              event: "MISSING_FINAL_ROUTE_DESTINATION",
              tripId: tripId,
              waypointIndex: wp.waypointIndex,
              waypointId: wp.waypointId,
              waypointName: wp.waypointName,
              message: "Route destination appears to be missing from trip destinations. Trip may need to be recreated.",
            }));
          }
        }
      }
    }

    // Re-check the local trip after any location refresh requirement may have occurred.
    try {
      trip = (await tripRepository.getTripById(tripId)) ?? trip;
    } catch {
      // keep the mapped trip we already have
    }

    // Update current location if available, through the shared freshness guard
    // instead of a direct projection write.
    if (event.trip.currentLocation) {
      const timestampMs = normalizeLocationTimestampMs(event.trip.currentLocation.timestamp);
      if (timestampMs == null) {
        console.warn(JSON.stringify({
          level: "WARN",
          event: "NAVIGA_TRIP_LOCATION_INVALID_TIMESTAMP",
          carId: event.trip.carId,
          timestamp: event.trip.currentLocation.timestamp,
        }));
      } else {
        await persistVehicleLocation({
          carId: event.trip.carId,
          timestampMs,
          latitude: event.trip.currentLocation.latitude,
          longitude: event.trip.currentLocation.longitude,
          // Naviga publishes m/s; cars.current_location stores km/h.
          speedKmh: kmhOrNull(event.trip.currentLocation.speed),
          bearing: finiteOrNull(event.trip.currentLocation.heading),
          accuracy: null,
          source: "naviga.trip.update",
        });
      }
    }

    // Reconcile totalDistance using final destination remainingDistance
    const lastNavDest = trip.destinations && trip.destinations.length > 0 ? trip.destinations[trip.destinations.length - 1] : null;
    const lastNavRemaining = lastNavDest && typeof lastNavDest.remainingDistance === 'number' && isFinite(lastNavDest.remainingDistance) ? lastNavDest.remainingDistance : null;
    if (lastNavRemaining != null && lastNavRemaining > (trip.totalDistance ?? 0)) {
      trip.totalDistance = lastNavRemaining;
    }

    // Save the updated trip
    trip.updatedAt = Date.now();
    await tripRepository.updateTrip(trip);

    console.log(JSON.stringify({
      level: "INFO",
      event: "NAVIGA_TRIP_UPDATE_PROCESSED",
      tripId: tripId,
      statusChanged,
      newStatus: trip.status,
      destinationsUpdated: trip.destinations.filter(d => d.remainingDistance !== null).length,
    }));

    // Publish subscription update if status changed or trip is active
    if (statusChanged || trip.status === "scheduled" || trip.status === "in_progress") {
      const companyId = trip.carDriver.car.companyId;
      const activeTrips = await tripRepository.getActiveTripsByCompanyId(companyId);
      pubsub.publish(TRIGGERS.COMPANY_TRIPS_UPDATED(companyId), {
        activeCompanyTrips: activeTrips,
      });
    }

    // Publish individual trip update
    pubsub.publish(TRIGGERS.TRIP_UPDATED(tripId), {
      trip: trip,
    });
  });
}

export async function handleNavigaLocationUpdate(message: Buffer): Promise<void> {
  const rawMessage = message.toString();
  const event: NavigaLocationUpdateEvent = JSON.parse(rawMessage);

  await withClaimedEvent(NAVIGA_LOCATION_CONSUMER, deriveEventId("naviga-location", rawMessage), async () => {
    console.log(JSON.stringify({
      level: "INFO",
      event: "NAVIGA_LOCATION_UPDATE_RECEIVED",
      carId: event.carId,
      locationsCount: event.locations.length,
      timestamp: event.timestamp,
    }));

    let processed = 0;
    let duplicates = 0;
    let latestLocation: NavigaLocationDto | null = null;
    let latestTimestampMs = Number.NEGATIVE_INFINITY;

    for (const location of event.locations) {
      const timestampMs = normalizeLocationTimestampMs(location.timestamp);
      if (timestampMs == null) {
        console.warn(JSON.stringify({
          level: "WARN",
          event: "NAVIGA_LOCATION_INVALID_TIMESTAMP",
          carId: event.carId,
          timestamp: location.timestamp,
        }));
        continue;
      }

      try {
        const saved = await persistVehicleLocation({
          carId: event.carId,
          timestampMs,
          latitude: location.latitude,
          longitude: location.longitude,
          // This fanout carries raw GPS samples in m/s; stored speed is km/h.
          speedKmh: kmhOrNull(location.speed),
          bearing: finiteOrNull(location.heading),
          accuracy: finiteOrNull(location.accuracy),
          source: "legacy.cavgomqt.location.updates",
        });

        if (saved) {
          processed += 1;
          if (timestampMs > latestTimestampMs) {
            latestTimestampMs = timestampMs;
            latestLocation = location;
          }
        } else {
          duplicates += 1;
        }
      } catch (error) {
        console.error(JSON.stringify({
          level: "ERROR",
          event: "NAVIGA_LOCATION_SAVE_FAILED",
          carId: event.carId,
          timestamp: location.timestamp,
          error: error instanceof Error ? error.message : String(error),
        }));
      }
    }

    console.log(JSON.stringify({
      level: "INFO",
      event: "NAVIGA_LOCATION_UPDATE_PROCESSED",
      carId: event.carId,
      locationsSaved: processed,
      duplicatesSkipped: duplicates,
      latestTimestamp: latestLocation?.timestamp ?? null,
    }));
  });
}

export async function handleTripServiceEvent(message: Buffer): Promise<void> {
  const event: TripServiceEvent = JSON.parse(message.toString());

  console.log(JSON.stringify({
    level: "INFO",
    event: "TRIP_SERVICE_EVENT_RECEIVED",
    eventType: event.event,
    tripId: event.data.id,
    vehicleId: event.data.vehicle_id,
    status: event.data.status,
    waypointsCount: event.data.waypoints?.length ?? 0,
  }));

  try {
    // Terminal events must be applied before strict mapping. cavgotrips publishes
    // `deleted` with a thin payload that cannot satisfy the full trip mapper.
    const terminalEvents = new Set(["cancelled", "completed", "deleted", "cleared", "unassigned"]);
    if (terminalEvents.has(event.event)) {
      await tripOccupancyService.finalizeTerminalTrip(event.event, event.data as any);
    }
    if (event.event === "deleted" || event.event === "cleared" || event.event === "unassigned") {
      return;
    }

    // Map trip service data to local trip with validation
    let localTrip: Trip;
    try {
      localTrip = await mapTripServiceTripToLocalTrip(event.data);
    } catch (mappingError) {
      const mappingMessage = mappingError instanceof Error ? mappingError.message : String(mappingError);
      if (mappingMessage.includes("missing local locations") || mappingMessage.includes("missing from local storage")) {
        console.warn(JSON.stringify({
          level: "WARN",
          event: "TRIP_SERVICE_MAPPING_LOCATION_REFRESH",
          tripId: event.data.id,
          message: "Refreshing locations before retrying trip service mapping",
        }));
        await syncService.syncLocations();
        try {
          localTrip = await mapTripServiceTripToLocalTrip(event.data);
        } catch (retryError) {
          console.error(JSON.stringify({
            level: "ERROR",
            event: "TRIP_SERVICE_MAPPING_FAILED",
            eventType: event.event,
            tripId: event.data.id,
            error: retryError instanceof Error ? retryError.message : String(retryError),
            reason: "Trip validation failed - missing or invalid locations",
            serviceSummary: {
              eventType: event.event,
              id: event.data.id,
              status: event.data.status,
              routeHasOrigin: !!(event.data.route && (event.data.route as any).origin),
              routeHasDestination: !!(event.data.route && event.data.route.destination),
              waypointsCount: event.data.waypoints?.length ?? 0,
              waypoints: (event.data.waypoints || []).map((wp: any) => ({
                id: wp.id,
                locationId: wp.location_id,
                hasLocation: !!wp.location,
                order: wp.order,
              })),
            },
          }));
          return;
        }
      }

      console.error(JSON.stringify({
        level: "ERROR",
        event: "TRIP_SERVICE_MAPPING_FAILED",
        eventType: event.event,
        tripId: event.data.id,
        error: mappingError instanceof Error ? mappingError.message : String(mappingError),
        reason: "Trip validation failed - missing or invalid locations",
        serviceSummary: {
          eventType: event.event,
          id: event.data.id,
          status: event.data.status,
          routeHasOrigin: !!(event.data.route && (event.data.route as any).origin),
          routeHasDestination: !!(event.data.route && event.data.route.destination),
          waypointsCount: event.data.waypoints?.length ?? 0,
          waypoints: (event.data.waypoints || []).map((wp: any) => ({
            id: wp.id,
            locationId: wp.location_id,
            hasLocation: !!wp.location,
            order: wp.order,
          })),
        },
      }));
      // Skip trip creation/update when validation fails
      return;
    }

    // Check if trip exists
    const existingTrip = await tripRepository.getTripById(localTrip.id);
    // Reconcile totalDistance: preserve existing if mapped is 0, but allow
    // updating when the reported remaining distance to the final destination
    // is greater than known totals.
    const existingTotalSvc = existingTrip?.totalDistance ?? 0;
    const mappedTotalSvc = typeof localTrip.totalDistance === 'number' && isFinite(localTrip.totalDistance) ? localTrip.totalDistance : 0;
    let reconciledSvcTotal = mappedTotalSvc;
    const lastSvcDest = localTrip.destinations && localTrip.destinations.length > 0 ? localTrip.destinations[localTrip.destinations.length - 1] : null;
    const lastSvcRemaining = lastSvcDest && typeof lastSvcDest.remainingDistance === 'number' && isFinite(lastSvcDest.remainingDistance) ? lastSvcDest.remainingDistance : null;

    if (lastSvcRemaining != null) {
      if (lastSvcRemaining > Math.max(existingTotalSvc, mappedTotalSvc)) {
        reconciledSvcTotal = lastSvcRemaining;
      } else if (mappedTotalSvc === 0 && existingTotalSvc > 0) {
        reconciledSvcTotal = existingTotalSvc;
      } else {
        reconciledSvcTotal = mappedTotalSvc;
      }
    } else {
      if (mappedTotalSvc === 0 && existingTotalSvc > 0) reconciledSvcTotal = existingTotalSvc;
    }

    localTrip.totalDistance = reconciledSvcTotal;

    // Handle different event types
    if (event.event === "created") {
      if (existingTrip) {
        // Trip already exists, update it
        await tripRepository.updateTrip(localTrip);
        console.log(JSON.stringify({
          level: "INFO",
          event: "TRIP_SERVICE_UPDATED_EXISTING",
          tripId: localTrip.id,
          reason: "created_event_for_existing_trip",
        }));
      } else {
        // Create new trip
        await tripRepository.createTrip(localTrip);
        // Create initial snapshot with all seats available
        await snapshotRepository.createInitialSnapshot(localTrip, localTrip.carDriver.car.capacity);
        console.log(JSON.stringify({
          level: "INFO",
          event: "TRIP_SERVICE_CREATED",
          tripId: localTrip.id,
        }));
      }
    } else if (event.event === "cancelled" || event.event === "completed") {
      // Update trip status
      if (existingTrip) {
        localTrip.status = event.event === "cancelled" ? "cancelled" : "completed";
        await tripRepository.updateTrip(localTrip);
        console.log(JSON.stringify({
          level: "INFO",
          event: "TRIP_SERVICE_STATUS_UPDATED",
          tripId: localTrip.id,
          newStatus: localTrip.status,
        }));
      } else {
        // Trip doesn't exist yet, create it with the final status
        localTrip.status = event.event === "cancelled" ? "cancelled" : "completed";
        await tripRepository.createTrip(localTrip);
        // Create initial snapshot with all seats available (even if trip is already in final state)
        await snapshotRepository.createInitialSnapshot(localTrip, localTrip.carDriver.car.capacity);
        console.log(JSON.stringify({
          level: "WARN",
          event: "TRIP_SERVICE_CREATED_WITH_FINAL_STATUS",
          tripId: localTrip.id,
          status: localTrip.status,
          reason: "received_status_event_before_created",
        }));
      }
    } else if (event.event === "started") {
      localTrip.status = "in_progress";
      if (existingTrip) {
        await tripRepository.updateTrip(localTrip);
      } else {
        await tripRepository.createTrip(localTrip);
        await snapshotRepository.createInitialSnapshot(localTrip, localTrip.carDriver.car.capacity);
      }
    } else if (event.event === "updated") {
      if (existingTrip) {
        await tripRepository.updateTrip(localTrip);
      } else {
        await tripRepository.createTrip(localTrip);
        await snapshotRepository.createInitialSnapshot(localTrip, localTrip.carDriver.car.capacity);
      }
    }

    // Update metrics
    const vehicleId = String(event.data.vehicle_id ?? "");
    const driverId = event.data.vehicle?.driver ? String(event.data.vehicle.driver.id) : null;

    await updateTripMetrics({
      trip: localTrip,
      vehicleId,
      driverId,
      existingTrip,
      tripDistance: localTrip.totalDistance,
      tripFare: event.data.price,
      startedAt: event.data.departure_time,
      completedAt: event.event === "completed" ? event.data.updated_at : undefined,
    });

    // Publish GraphQL subscription update. Always refresh the active list so a
    // terminal update cannot be mistaken for "no change" by the UI.
    const savedTrip = await tripRepository.getTripById(localTrip.id);
    if (savedTrip) {
      await tripOccupancyService.refreshCompanyActiveTrips(savedTrip.carDriver.car.companyId);
      pubsub.publish(TRIGGERS.TRIP_UPDATED(savedTrip.id), {
        trip: savedTrip,
      });
    }

    console.log(JSON.stringify({
      level: "INFO",
      event: "TRIP_SERVICE_EVENT_PROCESSED",
      eventType: event.event,
      tripId: localTrip.id,
      status: localTrip.status,
    }));
  } catch (error) {
    console.error(JSON.stringify({
      level: "ERROR",
      event: "TRIP_SERVICE_EVENT_FAILED",
      eventType: event.event,
      tripId: event.data.id,
      error: error instanceof Error ? error.message : String(error),
      stack: error instanceof Error ? error.stack : undefined,
    }));
  }
}

export async function handleTripSnapshotUpdate(message: Buffer): Promise<void> {
  try {
    const snapshot: TripSnapshot = JSON.parse(message.toString());
    const tripId = snapshot.tripId;

    // Check if this is the first snapshot for this trip (INITIALIZED event)
    const exists = await snapshotRepository.snapshotExists(tripId);
    const isFirstSnapshot = !exists;

    // Store or update the snapshot
    await snapshotRepository.upsertSnapshot(snapshot);

    // Retrieve normalized (saved) snapshot to ensure addresses and totals are populated
    const savedSnapshot = await snapshotRepository.getSnapshot(tripId);

    // Publish update to subscribers with the saved/normalized snapshot
    const trigger = TRIGGERS.TRIP_SNAPSHOT_UPDATED(tripId);
    pubsub.publish(trigger, { tripSnapshot: savedSnapshot ?? snapshot });

    console.log(JSON.stringify({
      level: "INFO",
      event: "TRIP_SNAPSHOT_UPDATED",
      tripId,
      isFirstSnapshot,
      tripStatus: (savedSnapshot ?? snapshot).tripStatus,
      availableSeats: (savedSnapshot ?? snapshot).capacity.availableSeats,
      totalTickets: (savedSnapshot ?? snapshot).summary.totalTickets,
      lastUpdated: (savedSnapshot ?? snapshot).lastUpdated,
    }));
  } catch (error) {
    console.error(JSON.stringify({
      level: "ERROR",
      event: "TRIP_SNAPSHOT_UPDATE_FAILED",
      error: error instanceof Error ? error.message : String(error),
      stack: error instanceof Error ? error.stack : undefined,
    }));
  }
}
