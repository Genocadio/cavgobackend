package service

import (
	"testing"
	"time"

	"cavgotrips/internal/models"
)

func TestCanonicalNavigationCompletionConversion(t *testing.T) {
	occurred := time.Date(2026, 11, 30, 10, 15, 30, 0, time.UTC)
	completed := models.EpochTime(occurred)
	event := models.CanonicalNavigationCompletionEvent{
		EventID:       "evt-1",
		EventType:     "navigation.trip.completed.v1",
		SourceService: "navigation",
		OccurredAt:    occurred.Format(time.RFC3339Nano),
		Data: models.NavigationCompletionEventData{
			TripID:      "42",
			CarID:       "2",
			Status:      "COMPLETED",
			CompletedAt: &completed,
		},
	}

	converted, err := event.ToNavigaTripUpdateEvent()
	if err != nil {
		t.Fatalf("unexpected conversion error: %v", err)
	}
	if converted.Trip.ID != 42 {
		t.Fatalf("expected trip id 42, got %d", converted.Trip.ID)
	}
	if converted.Trip.Status != "COMPLETED" {
		t.Fatalf("expected COMPLETED status, got %s", converted.Trip.Status)
	}
	if converted.Source != "navigation" {
		t.Fatalf("expected source navigation, got %s", converted.Source)
	}
	if converted.Timestamp.Unix() != occurred.Unix() {
		t.Fatalf("expected occurred_at to be used as timestamp")
	}
}

func TestCanonicalEventDedupe(t *testing.T) {
	service := &RabbitMQService{}

	if !service.ShouldProcessCanonicalEvent("evt-dedupe") {
		t.Fatal("first delivery should be processed")
	}
	if service.ShouldProcessCanonicalEvent("evt-dedupe") {
		t.Fatal("duplicate delivery should be skipped")
	}

	service.ForgetCanonicalEvent("evt-dedupe")
	if !service.ShouldProcessCanonicalEvent("evt-dedupe") {
		t.Fatal("forgotten event should be retried")
	}
}
