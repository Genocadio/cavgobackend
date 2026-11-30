package models

import (
	"fmt"
	"strconv"
	"time"
)

// CanonicalNavigationCompletionEvent is the v1 envelope published by the
// Navigation service on `cavgo.events` when a navigation trip completes.
// cavgotrips consumes this directly; it must not consume the derived
// `cavgomqt.trip.updates` event because that reintroduced its own trip facts.
type CanonicalNavigationCompletionEvent struct {
	EventID       string                        `json:"event_id"`
	EventType     string                        `json:"event_type"`
	SchemaVersion string                        `json:"schema_version"`
	OccurredAt    string                        `json:"occurred_at"`
	RecordedAt    string                        `json:"recorded_at"`
	SourceService string                        `json:"source_service"`
	Data          NavigationCompletionEventData `json:"data"`
}

type NavigationCompletionEventData struct {
	TripID      string     `json:"trip_id"`
	CarID       string     `json:"car_id"`
	Status      string     `json:"status"`
	CompletedAt *EpochTime `json:"completed_at,omitempty"`
}

// ToNavigaTripUpdateEvent adapts the canonical fact to the existing internal
// updater so completion handling (including auto-return) stays in one place.
func (e CanonicalNavigationCompletionEvent) ToNavigaTripUpdateEvent() (*NavigaTripUpdateEvent, error) {
	tripID, err := strconv.ParseInt(e.Data.TripID, 10, 64)
	if err != nil {
		return nil, fmt.Errorf("invalid trip_id %q: %w", e.Data.TripID, err)
	}

	occurred := EpochTime(time.Now().UTC())
	if parsed, parseErr := time.Parse(time.RFC3339Nano, e.OccurredAt); parseErr == nil {
		occurred = EpochTime(parsed)
	}

	event := &NavigaTripUpdateEvent{
		EventType: "COMPLETED",
		Trip: NavigaTripDTO{
			ID:          tripID,
			CarID:       e.Data.CarID,
			Status:      "COMPLETED",
			CompletedAt: e.Data.CompletedAt,
		},
		Timestamp: occurred,
		Source:    e.SourceService,
	}
	if event.Source == "" {
		event.Source = "navigation"
	}
	return event, nil
}
