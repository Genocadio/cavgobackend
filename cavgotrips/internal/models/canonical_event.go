package models

import (
	"strconv"
	"time"
)

// CanonicalEvent is the shared envelope for CavGo integration events.
// Every canonical event must carry an explicit event id, schema version and
// both source-observed and server-recorded timestamps.
type CanonicalEvent struct {
	EventID       string      `json:"event_id"`
	EventType     string      `json:"event_type"`
	SchemaVersion string      `json:"schema_version"`
	OccurredAt    string      `json:"occurred_at"`
	RecordedAt    string      `json:"recorded_at"`
	SourceService string      `json:"source_service"`
	CorrelationID *string     `json:"correlation_id,omitempty"`
	Data          interface{} `json:"data"`
}

// CanonicalTripData is the stable v1 payload for trip lifecycle facts. It
// intentionally avoids publishing the whole internal GORM aggregate.
type CanonicalTripData struct {
	TripID      string      `json:"trip_id"`
	CarID       string      `json:"car_id"`
	DriverID    *string     `json:"driver_id"`
	Status      string      `json:"status"`
	CompletedAt *string     `json:"completed_at,omitempty"`
	Origin      interface{} `json:"origin,omitempty"`
	Destination interface{} `json:"destination,omitempty"`
}

func NewCanonicalTripData(trip Trip, event string) CanonicalTripData {
	carID := ""
	if trip.VehicleID != 0 {
		carID = strconv.FormatInt(trip.VehicleID, 10)
	}
	data := CanonicalTripData{
		TripID:   strconv.FormatInt(trip.ID, 10),
		CarID:    carID,
		DriverID: nil,
		Status:   trip.Status,
	}
	if event == "completed" && trip.CompletionTime != nil {
		completedAt := time.Unix(*trip.CompletionTime, 0).UTC().Format(time.RFC3339)
		data.CompletedAt = &completedAt
	}
	return data
}
