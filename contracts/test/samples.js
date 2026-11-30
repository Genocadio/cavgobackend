'use strict';

// Valid/invalid examples exercised against every schema by
// scripts/validate-contracts.js and test/validate-contracts.test.js.

function envelope(eventType, data, overrides = {}) {
  return {
    event_id: 'sample-event-id',
    event_type: eventType,
    schema_version: '1.0',
    occurred_at: '2026-11-30T10:15:30Z',
    recorded_at: '2026-11-30T10:15:31Z',
    source_service: 'contract-test',
    data,
    ...overrides,
  };
}

function without(object, field) {
  const copy = { ...object };
  delete copy[field];
  return copy;
}

const SAMPLES = [
  // Shared envelope contract
  {
    schema: 'event-envelope.v1.schema.json',
    name: 'valid envelope',
    valid: true,
    event: envelope('trip.created.v1', { trip_id: '42' }),
  },
  {
    schema: 'event-envelope.v1.schema.json',
    name: 'missing event_id',
    valid: false,
    event: without(envelope('trip.created.v1', { trip_id: '42' }), 'event_id'),
  },
  {
    schema: 'event-envelope.v1.schema.json',
    name: 'invalid occurred_at and schema_version',
    valid: false,
    event: envelope('trip.created.v1', {}, {
      occurred_at: 'yesterday',
      schema_version: '1',
    }),
  },

  // booking.confirmed.v1
  {
    schema: 'booking.confirmed.v1.schema.json',
    name: 'valid confirmation',
    valid: true,
    event: envelope('booking.confirmed.v1', {
      booking_id: '7', trip_id: '42', status: 'CONFIRMED', passenger_id: null,
    }),
  },
  {
    schema: 'booking.confirmed.v1.schema.json',
    name: 'missing booking_id',
    valid: false,
    event: envelope('booking.confirmed.v1', { trip_id: '42', status: 'CONFIRMED' }),
  },
  {
    schema: 'booking.confirmed.v1.schema.json',
    name: 'unknown data field',
    valid: false,
    event: envelope('booking.confirmed.v1', {
      booking_id: '7', trip_id: '42', status: 'CONFIRMED', unexpected: true,
    }),
  },

  // navigation.progress.v1
  {
    schema: 'navigation.progress.v1.schema.json',
    name: 'valid progress',
    valid: true,
    event: envelope('navigation.progress.v1', {
      trip_id: '42', car_id: '2', status: 'ACTIVE',
      current_location_speed_mps: 12.5,
      waypoint_progresses: [{ waypoint_index: 0 }],
    }),
  },
  {
    schema: 'navigation.progress.v1.schema.json',
    name: 'negative speed',
    valid: false,
    event: envelope('navigation.progress.v1', {
      trip_id: '42', car_id: '2', current_location_speed_mps: -1,
    }),
  },
  {
    schema: 'navigation.progress.v1.schema.json',
    name: 'missing car_id',
    valid: false,
    event: envelope('navigation.progress.v1', { trip_id: '42', status: 'ACTIVE' }),
  },

  // navigation.trip.completed.v1
  {
    schema: 'navigation.trip.completed.v1.schema.json',
    name: 'valid navigation completion',
    valid: true,
    event: envelope('navigation.trip.completed.v1', {
      trip_id: '42', car_id: '2', status: 'COMPLETED',
      completed_at: '2026-11-30T10:15:30Z',
    }),
  },
  {
    schema: 'navigation.trip.completed.v1.schema.json',
    name: 'wrong event_type const',
    valid: false,
    event: envelope('trip.completed.v1', { trip_id: '42', car_id: '2' }),
  },
  {
    schema: 'navigation.trip.completed.v1.schema.json',
    name: 'impossible completed_at',
    valid: false,
    event: envelope('navigation.trip.completed.v1', {
      trip_id: '42', car_id: '2', completed_at: '2026-13-30T10:15:30Z',
    }),
  },

  // trip.completed.v1
  {
    schema: 'trip.completed.v1.schema.json',
    name: 'valid trip completion',
    valid: true,
    event: envelope('trip.completed.v1', {
      trip_id: '42', car_id: '2', driver_id: '9', status: 'COMPLETED',
      completed_at: '2026-11-30T10:15:30Z', origin: {}, destination: {},
    }),
  },
  {
    schema: 'trip.completed.v1.schema.json',
    name: 'missing driver_id',
    valid: false,
    event: envelope('trip.completed.v1', {
      trip_id: '42', car_id: '2', status: 'COMPLETED',
    }),
  },
  {
    schema: 'trip.completed.v1.schema.json',
    name: 'numeric trip_id',
    valid: false,
    event: envelope('trip.completed.v1', {
      trip_id: 42, car_id: '2', driver_id: '9', status: 'COMPLETED',
    }),
  },

  // trip.created.v1
  {
    schema: 'trip.created.v1.schema.json',
    name: 'valid trip creation',
    valid: true,
    event: envelope('trip.created.v1', {
      trip_id: '42', car_id: '2', driver_id: null, status: 'CREATED',
      origin: {}, destination: {},
    }),
  },
  {
    schema: 'trip.created.v1.schema.json',
    name: 'numeric status',
    valid: false,
    event: envelope('trip.created.v1', {
      trip_id: '42', car_id: '2', driver_id: null, status: 35.5,
    }),
  },
  {
    schema: 'trip.created.v1.schema.json',
    name: 'unknown data field',
    valid: false,
    event: envelope('trip.created.v1', {
      trip_id: '42', car_id: '2', driver_id: null, status: 'CREATED', legacy_status: 35.5,
    }),
  },

  // trip.lifecycle.v1 (generic)
  {
    schema: 'trip.lifecycle.v1.schema.json',
    name: 'valid trip.started.v1',
    valid: true,
    event: envelope('trip.started.v1', {
      trip_id: '42', car_id: '2', driver_id: '9', status: 'ACTIVE',
    }),
  },
  {
    schema: 'trip.lifecycle.v1.schema.json',
    name: 'event_type outside enum',
    valid: false,
    event: envelope('trip.unknown.v1', {
      trip_id: '42', car_id: '2', driver_id: '9', status: 'ACTIVE',
    }),
  },
  {
    schema: 'trip.lifecycle.v1.schema.json',
    name: 'missing car_id',
    valid: false,
    event: envelope('trip.cancelled.v1', {
      trip_id: '42', driver_id: '9', status: 'CANCELLED',
    }),
  },

  // vehicle.location.observed.v1
  {
    schema: 'vehicle.location.observed.v1.schema.json',
    name: 'valid location',
    valid: true,
    event: envelope('vehicle.location.observed.v1', {
      car_id: '2', latitude: 6.5244, longitude: 3.3792,
      speed_mps: 10.5, accuracy_m: 5, bearing_deg: 90,
    }),
  },
  {
    schema: 'vehicle.location.observed.v1.schema.json',
    name: 'latitude out of range',
    valid: false,
    event: envelope('vehicle.location.observed.v1', {
      car_id: '2', latitude: 91, longitude: 3.3792,
    }),
  },
  {
    schema: 'vehicle.location.observed.v1.schema.json',
    name: 'string longitude',
    valid: false,
    event: envelope('vehicle.location.observed.v1', {
      car_id: '2', latitude: 6.5244, longitude: '3.3792',
    }),
  },
];

module.exports = { SAMPLES, envelope };
