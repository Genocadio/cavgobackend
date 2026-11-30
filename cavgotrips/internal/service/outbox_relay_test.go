package service

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"testing"
	"time"

	"cavgotrips/internal/models"
)

type relayPublishCall struct {
	routingKey string
	body       []byte
}

type fakeRelayPublisher struct {
	calls   []relayPublishCall
	err     error
	errByID map[string]error
}

func (p *fakeRelayPublisher) Publish(routingKey string, body []byte) error {
	p.calls = append(p.calls, relayPublishCall{routingKey: routingKey, body: body})
	if p.err != nil {
		return p.err
	}
	var envelope struct {
		EventID string `json:"event_id"`
	}
	if err := json.Unmarshal(body, &envelope); err == nil {
		if errByID, ok := p.errByID[envelope.EventID]; ok {
			return errByID
		}
	}
	return nil
}

type relayFailure struct {
	availableAt time.Time
	lastError   string
	dead        bool
}

type fakeOutboxRelayRepo struct {
	events    []models.OutboxEvent
	published map[string]time.Time
	failed    map[string]relayFailure
	released  []string
	claimErr  error
}

func newFakeOutboxRelayRepo(events ...models.OutboxEvent) *fakeOutboxRelayRepo {
	return &fakeOutboxRelayRepo{
		events:    events,
		published: make(map[string]time.Time),
		failed:    make(map[string]relayFailure),
	}
}

func (f *fakeOutboxRelayRepo) ClaimBatch(_ context.Context, limit int, now time.Time, workerID string, maxAttempts int) ([]models.OutboxEvent, error) {
	if f.claimErr != nil {
		return nil, f.claimErr
	}
	claimed := make([]models.OutboxEvent, 0, limit)
	for i := range f.events {
		if len(claimed) >= limit {
			break
		}
		event := f.events[i]
		if event.Status != models.OutboxStatusPending {
			continue
		}
		if event.AvailableAt.After(now) || event.Attempts >= maxAttempts {
			continue
		}
		if event.LockedAt != nil && event.LockedAt.After(now.Add(-10*time.Minute)) {
			continue
		}
		lockedAt := now
		lockedBy := workerID
		event.LockedAt = &lockedAt
		event.LockedBy = &lockedBy
		f.events[i] = event
		claimed = append(claimed, event)
	}
	return claimed, nil
}

func (f *fakeOutboxRelayRepo) MarkPublished(_ context.Context, eventID, _ string, publishedAt time.Time) error {
	f.published[eventID] = publishedAt
	for i := range f.events {
		if f.events[i].EventID == eventID {
			f.events[i].Status = models.OutboxStatusPublished
			f.events[i].PublishedAt = &publishedAt
			break
		}
	}
	return nil
}

func (f *fakeOutboxRelayRepo) MarkFailed(_ context.Context, eventID, _ string, availableAt time.Time, lastError string, dead bool) error {
	f.failed[eventID] = relayFailure{availableAt: availableAt, lastError: lastError, dead: dead}
	for i := range f.events {
		if f.events[i].EventID == eventID {
			f.events[i].Attempts++
			f.events[i].LastError = lastError
			if dead {
				f.events[i].Status = models.OutboxStatusDead
			}
			break
		}
	}
	return nil
}

func (f *fakeOutboxRelayRepo) ReleaseStaleClaims(_ context.Context, workerID string, _ time.Time) error {
	f.released = append(f.released, workerID)
	return nil
}

func relayTestEvent(id, aggregateID string, version int64, occurredAt time.Time) models.OutboxEvent {
	envelope := models.CanonicalEvent{
		EventID:       id,
		EventType:     "trip.created.v1",
		SchemaVersion: CanonicalSchemaVersion,
		OccurredAt:    occurredAt.UTC().Format(time.RFC3339Nano),
		RecordedAt:    occurredAt.UTC().Format(time.RFC3339Nano),
		SourceService: CanonicalSourceService,
		Data: models.CanonicalTripData{
			TripID: aggregateID,
			Status: "SCHEDULED",
		},
	}
	payload, err := json.Marshal(envelope)
	if err != nil {
		panic(err)
	}
	return models.OutboxEvent{
		EventID:          id,
		EventType:        envelope.EventType,
		SchemaVersion:    envelope.SchemaVersion,
		AggregateType:    "trip",
		AggregateID:      aggregateID,
		AggregateVersion: version,
		RoutingKey:       "cavgo.trip.v1.created",
		Payload:          string(payload),
		Status:           models.OutboxStatusPending,
		AvailableAt:      occurredAt.UTC(),
		CreatedAt:        occurredAt.UTC(),
		OccurredAt:       envelope.OccurredAt,
		RecordedAt:       envelope.RecordedAt,
	}
}

func TestOutboxRelayMarksPublishedOnlyAfterSuccessfulPublish(t *testing.T) {
	occurred := time.Now().UTC().Add(-time.Hour)
	event := relayTestEvent("evt-publish", "42", 1, occurred)
	repo := newFakeOutboxRelayRepo(event)
	publisher := &fakeRelayPublisher{}
	relay := NewOutboxRelay(repo, publisher, OutboxRelayConfig{
		Enabled:     true,
		BatchSize:   10,
		MaxAttempts: 3,
		WorkerID:    "worker-1",
	})

	if err := relay.ProcessBatch(context.Background()); err != nil {
		t.Fatalf("ProcessBatch: %v", err)
	}
	if len(publisher.calls) != 1 {
		t.Fatalf("expected one publish, got %d", len(publisher.calls))
	}
	if publisher.calls[0].routingKey != event.RoutingKey {
		t.Fatalf("routing key = %q, want %q", publisher.calls[0].routingKey, event.RoutingKey)
	}
	publishedAt, ok := repo.published[event.EventID]
	if !ok {
		t.Fatal("successful publish must mark the outbox row published")
	}
	if publishedAt.Before(occurred) {
		t.Fatalf("published_at = %s, expected relay time", publishedAt)
	}
}

func TestOutboxRelayFailureRetriesWithBackoff(t *testing.T) {
	occurred := time.Now().UTC().Add(-time.Hour)
	event := relayTestEvent("evt-retry", "42", 1, occurred)
	repo := newFakeOutboxRelayRepo(event)
	publisher := &fakeRelayPublisher{err: errors.New("broker unavailable")}
	relay := NewOutboxRelay(repo, publisher, OutboxRelayConfig{
		Enabled:     true,
		BatchSize:   10,
		MaxAttempts: 3,
		WorkerID:    "worker-1",
	})
	fixedNow := occurred.Add(2 * time.Hour)
	relay.now = func() time.Time { return fixedNow }

	if err := relay.ProcessBatch(context.Background()); err != nil {
		t.Fatalf("ProcessBatch: %v", err)
	}
	if _, ok := repo.published[event.EventID]; ok {
		t.Fatal("failed publish must not mark the row published")
	}
	failure, ok := repo.failed[event.EventID]
	if !ok {
		t.Fatal("failed publish must record a retry")
	}
	if failure.dead {
		t.Fatal("first failure must not dead-letter the row")
	}
	wantAvailable := fixedNow.Add(outboxRetryDelay(1))
	if !failure.availableAt.Equal(wantAvailable) {
		t.Fatalf("retry available_at = %s, want %s", failure.availableAt, wantAvailable)
	}
	if failure.lastError == "" {
		t.Fatal("retry must persist the publish error")
	}
}

func TestOutboxRelayMaxAttemptsMarksDead(t *testing.T) {
	occurred := time.Now().UTC().Add(-time.Hour)
	event := relayTestEvent("evt-dead", "42", 1, occurred)
	event.Attempts = 2
	repo := newFakeOutboxRelayRepo(event)
	publisher := &fakeRelayPublisher{err: errors.New("still down")}
	relay := NewOutboxRelay(repo, publisher, OutboxRelayConfig{
		Enabled:     true,
		BatchSize:   10,
		MaxAttempts: 3,
		WorkerID:    "worker-1",
	})

	if err := relay.ProcessBatch(context.Background()); err != nil {
		t.Fatalf("ProcessBatch: %v", err)
	}
	failure, ok := repo.failed[event.EventID]
	if !ok || !failure.dead {
		t.Fatalf("max attempts must mark the row dead: %+v", failure)
	}
	for i := range repo.events {
		if repo.events[i].EventID == event.EventID && repo.events[i].Status != models.OutboxStatusDead {
			t.Fatalf("stored status = %q, want dead", repo.events[i].Status)
		}
	}
}

func TestOutboxRelaySkipsDuplicatePublishedRows(t *testing.T) {
	occurred := time.Now().UTC().Add(-time.Hour)
	duplicate := relayTestEvent("evt-duplicate", "42", 1, occurred)
	duplicate.Status = models.OutboxStatusPublished
	pending := relayTestEvent("evt-fresh", "43", 1, occurred)
	repo := newFakeOutboxRelayRepo(duplicate, pending)
	publisher := &fakeRelayPublisher{}
	relay := NewOutboxRelay(repo, publisher, OutboxRelayConfig{
		Enabled:     true,
		BatchSize:   10,
		MaxAttempts: 3,
		WorkerID:    "worker-1",
	})

	if err := relay.ProcessBatch(context.Background()); err != nil {
		t.Fatalf("ProcessBatch: %v", err)
	}
	if len(publisher.calls) != 1 {
		t.Fatalf("duplicate must be skipped; expected one publish, got %d", len(publisher.calls))
	}
	if publisher.calls[0].routingKey != pending.RoutingKey {
		t.Fatalf("published wrong event: %q", publisher.calls[0].routingKey)
	}
}

func TestOutboxRelayPublishesEachAggregateInOrder(t *testing.T) {
	occurred := time.Now().UTC().Add(-time.Hour)
	later := relayTestEvent("evt-order-2", "42", 2, occurred.Add(time.Minute))
	other := relayTestEvent("evt-order-other", "10", 1, occurred)
	earlier := relayTestEvent("evt-order-1", "42", 1, occurred)

	// Deliberately return a batch out of order.
	repo := newFakeOutboxRelayRepo(later, other, earlier)
	publisher := &fakeRelayPublisher{}
	relay := NewOutboxRelay(repo, publisher, OutboxRelayConfig{
		Enabled:     true,
		BatchSize:   10,
		MaxAttempts: 3,
		WorkerID:    "worker-1",
	})

	if err := relay.ProcessBatch(context.Background()); err != nil {
		t.Fatalf("ProcessBatch: %v", err)
	}
	want := []string{"evt-order-other", "evt-order-1", "evt-order-2"}
	if len(publisher.calls) != len(want) {
		t.Fatalf("expected %d publishes, got %d", len(want), len(publisher.calls))
	}
	for i, eventID := range want {
		var got struct {
			EventID string `json:"event_id"`
		}
		if err := json.Unmarshal(publisher.calls[i].body, &got); err != nil {
			t.Fatalf("publish %d body is not JSON: %v", i, err)
		}
		if got.EventID != eventID {
			t.Fatalf("publish %d = %s, want %s", i, got.EventID, eventID)
		}
	}
}

func TestOutboxRelayHonorsBatchSize(t *testing.T) {
	occurred := time.Now().UTC().Add(-time.Hour)
	repo := newFakeOutboxRelayRepo(
		relayTestEvent("evt-batch-1", "1", 1, occurred),
		relayTestEvent("evt-batch-2", "2", 1, occurred),
	)
	publisher := &fakeRelayPublisher{}
	relay := NewOutboxRelay(repo, publisher, OutboxRelayConfig{
		Enabled:     true,
		BatchSize:   1,
		MaxAttempts: 3,
		WorkerID:    "worker-1",
	})

	if err := relay.ProcessBatch(context.Background()); err != nil {
		t.Fatalf("ProcessBatch: %v", err)
	}
	if len(publisher.calls) != 1 {
		t.Fatalf("batch size must bound publishes: got %d", len(publisher.calls))
	}
}

func TestOutboxRelayReleaseStaleClaimsUsesWorkerID(t *testing.T) {
	repo := newFakeOutboxRelayRepo()
	relay := NewOutboxRelay(repo, &fakeRelayPublisher{}, OutboxRelayConfig{
		Enabled:  true,
		WorkerID: fmt.Sprintf("worker-%d", time.Now().UnixNano()),
	})
	if err := relay.ReleaseStaleClaims(context.Background()); err != nil {
		t.Fatalf("ReleaseStaleClaims: %v", err)
	}
	if len(repo.released) != 1 || repo.released[0] == "" {
		t.Fatalf("expected stable worker id to be used, got %v", repo.released)
	}
}
