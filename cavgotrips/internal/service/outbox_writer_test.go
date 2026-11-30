package service

import (
	"cavgotrips/internal/models"
	"cavgotrips/internal/repository"
	"context"
	"encoding/json"
	"fmt"
	"testing"
	"time"
)

type fakeEnqueueOutbox struct {
	events map[string]models.OutboxEvent
	order  []string
	err    error
}

func newFakeEnqueueOutbox() *fakeEnqueueOutbox {
	return &fakeEnqueueOutbox{events: make(map[string]models.OutboxEvent)}
}

func (f *fakeEnqueueOutbox) Enqueue(event *models.OutboxEvent) error {
	if f.err != nil {
		return f.err
	}
	if event == nil {
		return fmt.Errorf("nil outbox event")
	}
	if _, exists := f.events[event.EventID]; exists {
		return nil
	}
	f.events[event.EventID] = *event
	f.order = append(f.order, event.EventID)
	return nil
}

type fakeWriteTx struct {
	outbox OutboxEnqueuer
}

func (f fakeWriteTx) Trips() repository.TripRepository {
	return nil
}

func (f fakeWriteTx) Logs() repository.TripLogRepository {
	return nil
}

func (f fakeWriteTx) Outbox() OutboxEnqueuer {
	return f.outbox
}

type fakeLifecycleWriter struct {
	tx        TripWriteTx
	inWrite   bool
	callCount int
}

func (f *fakeLifecycleWriter) Write(fn func(tx TripWriteTx) error) error {
	f.callCount++
	f.inWrite = true
	defer func() { f.inWrite = false }()
	return fn(f.tx)
}

type recordingPublisher struct {
	calls             int
	calledDuringWrite bool
	writer            *fakeLifecycleWriter
}

func (p *recordingPublisher) Publish(string, []byte) error {
	p.calls++
	if p.writer != nil && p.writer.inWrite {
		p.calledDuringWrite = true
	}
	return nil
}

func writerTestTrip() models.Trip {
	createdAt := time.Date(2026, 11, 30, 10, 0, 0, 0, time.UTC)
	updatedAt := createdAt.Add(2 * time.Hour)
	completedUnix := updatedAt.Unix()
	return models.Trip{
		ID:             42,
		Status:         "COMPLETED",
		DepartureTime:  createdAt.Add(time.Hour).Unix(),
		CompletionTime: &completedUnix,
		CreatedAt:      createdAt,
		UpdatedAt:      updatedAt,
	}
}

func TestLifecycleTransitionsEnqueueExactlyOneCanonicalEventEach(t *testing.T) {
	trip := writerTestTrip()
	events := []string{"created", "updated", "started", "completed", "cancelled", "deleted"}

	for _, eventName := range events {
		t.Run(eventName, func(t *testing.T) {
			outbox := newFakeEnqueueOutbox()
			publisher := &recordingPublisher{}
			writer := &fakeLifecycleWriter{tx: fakeWriteTx{outbox: outbox}}
			publisher.writer = writer

			enqueuer := canonicalTripEventEnqueuer{}
			err := writer.Write(func(tx TripWriteTx) error {
				return enqueuer.Enqueue(tx.Outbox(), eventName, trip)
			})
			if err != nil {
				t.Fatalf("enqueue %s: %v", eventName, err)
			}
			if writer.callCount != 1 {
				t.Fatalf("expected one transaction, got %d", writer.callCount)
			}
			if len(outbox.events) != 1 {
				t.Fatalf("expected one outbox event for %s, got %d", eventName, len(outbox.events))
			}
			if publisher.calls != 0 || publisher.calledDuringWrite {
				t.Fatalf("publisher must not be called inside the write transaction: calls=%d during=%v", publisher.calls, publisher.calledDuringWrite)
			}

			var event models.OutboxEvent
			for _, stored := range outbox.events {
				event = stored
			}
			wantType := fmt.Sprintf("trip.%s.v1", eventName)
			wantKey := fmt.Sprintf("cavgo.trip.v1.%s", eventName)
			if event.EventType != wantType {
				t.Fatalf("event_type = %q, want %q", event.EventType, wantType)
			}
			if event.RoutingKey != wantKey {
				t.Fatalf("routing_key = %q, want %q", event.RoutingKey, wantKey)
			}
			if event.AggregateType != "trip" || event.AggregateID != "42" {
				t.Fatalf("unexpected aggregate identity: %q/%q", event.AggregateType, event.AggregateID)
			}
			if event.AggregateVersion <= 0 {
				t.Fatalf("aggregate_version must be positive, got %d", event.AggregateVersion)
			}
			if event.Status != models.OutboxStatusPending {
				t.Fatalf("status = %q, want pending", event.Status)
			}
			if event.EventID == "" || event.OccurredAt == "" || event.RecordedAt == "" {
				t.Fatalf("event identity/timestamps must be stored once: %+v", event)
			}

			var body map[string]interface{}
			if err := json.Unmarshal([]byte(event.Payload), &body); err != nil {
				t.Fatalf("payload is not JSON: %v", err)
			}
			if body["event_id"] != event.EventID {
				t.Fatalf("payload event_id %v does not match column %q", body["event_id"], event.EventID)
			}
			if body["occurred_at"] != event.OccurredAt {
				t.Fatalf("payload occurred_at %v does not match column %q", body["occurred_at"], event.OccurredAt)
			}
			if body["recorded_at"] != event.RecordedAt {
				t.Fatalf("payload recorded_at %v does not match column %q", body["recorded_at"], event.RecordedAt)
			}
		})
	}
}

func TestLifecycleEnqueueInvalidEnvelopeAddsNothing(t *testing.T) {
	outbox := newFakeEnqueueOutbox()
	writer := &fakeLifecycleWriter{tx: fakeWriteTx{outbox: outbox}}
	trip := writerTestTrip()
	trip.CreatedAt = time.Now().UTC().Add(72 * time.Hour)

	err := writer.Write(func(tx TripWriteTx) error {
		return (canonicalTripEventEnqueuer{}).Enqueue(tx.Outbox(), "created", trip)
	})
	if err == nil {
		t.Fatal("invalid envelope must be rejected before enqueue")
	}
	if len(outbox.events) != 0 {
		t.Fatalf("invalid envelope must not enqueue anything, got %d events", len(outbox.events))
	}
}

func TestLifecycleEnqueueSameEventIDIsIdempotent(t *testing.T) {
	outbox := newFakeEnqueueOutbox()
	writer := &fakeLifecycleWriter{tx: fakeWriteTx{outbox: outbox}}
	trip := writerTestTrip()

	var firstID string
	for i := 0; i < 2; i++ {
		err := writer.Write(func(tx TripWriteTx) error {
			return (canonicalTripEventEnqueuer{}).Enqueue(tx.Outbox(), "completed", trip)
		})
		if err != nil {
			t.Fatalf("enqueue attempt %d: %v", i+1, err)
		}
		for id := range outbox.events {
			if firstID == "" {
				firstID = id
			}
		}
	}

	if firstID == "" {
		t.Fatal("expected an event id")
	}
	if len(outbox.events) != 1 {
		t.Fatalf("same event id must produce one outbox row, got %d", len(outbox.events))
	}
	if len(outbox.order) != 1 {
		t.Fatalf("same event id must produce one insert attempt, got %d", len(outbox.order))
	}
}

func TestOutboxEnqueuerIsUsableAsRelayPublisherInput(t *testing.T) {
	// Compile-time guard: the enqueuer must not require a RabbitMQ publisher.
	var _ OutboxEnqueuer = newFakeEnqueueOutbox()
	var _ OutboxEventPublisher = &recordingPublisher{}
	_ = context.Background()
}
