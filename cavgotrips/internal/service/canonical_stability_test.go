package service

import (
	"cavgotrips/internal/models"
	"crypto/sha1"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"testing"
	"time"

	amqp "github.com/rabbitmq/amqp091-go"
)

func TestCanonicalTripEventIDIsStableForSameDomainFact(t *testing.T) {
	createdAt := time.Date(2026, 11, 30, 10, 0, 0, 0, time.UTC)
	trip := models.Trip{
		ID:            42,
		Status:        "SCHEDULED",
		DepartureTime: createdAt.Add(time.Hour).Unix(),
		CreatedAt:     createdAt,
		UpdatedAt:     createdAt,
	}

	firstOccurred := canonicalTripOccurredAt(trip, "created")
	firstID := canonicalTripEventID(trip.ID, canonicalTripEventType("created"), firstOccurred)

	// A different publish time / later aggregate update must not change the id.
	trip.UpdatedAt = createdAt.Add(6 * time.Hour)
	secondOccurred := canonicalTripOccurredAt(trip, "created")
	secondID := canonicalTripEventID(trip.ID, canonicalTripEventType("created"), secondOccurred)
	if firstID != secondID {
		t.Fatalf("republish changed event id: %s != %s", firstID, secondID)
	}

	sum := sha1.Sum([]byte(fmt.Sprintf("%d|%s|%s", trip.ID, canonicalTripEventType("created"), firstOccurred)))
	if want := hex.EncodeToString(sum[:]); firstID != want {
		t.Fatalf("expected event id %s, got %s", want, firstID)
	}

	updatedID := canonicalTripEventID(trip.ID, canonicalTripEventType("updated"), firstOccurred)
	if updatedID == firstID {
		t.Fatal("different event types must produce different ids")
	}
}

func TestCanonicalTripOccurredAtUsesDomainTimestamps(t *testing.T) {
	createdAt := time.Date(2026, 11, 30, 10, 0, 0, 0, time.UTC)
	updatedAt := createdAt.Add(time.Hour)
	completedAt := updatedAt.Add(time.Minute)
	completedUnix := completedAt.Unix()
	trip := models.Trip{
		ID:             1,
		DepartureTime:  createdAt.Add(2 * time.Hour).Unix(),
		CompletionTime: &completedUnix,
		CreatedAt:      createdAt,
		UpdatedAt:      updatedAt,
	}

	cases := map[string]string{
		"created":   createdAt.UTC().Format(time.RFC3339Nano),
		"started":   time.Unix(trip.DepartureTime, 0).UTC().Format(time.RFC3339Nano),
		"completed": time.Unix(*trip.CompletionTime, 0).UTC().Format(time.RFC3339Nano),
		"updated":   updatedAt.UTC().Format(time.RFC3339Nano),
		"cancelled": updatedAt.UTC().Format(time.RFC3339Nano),
		"deleted":   updatedAt.UTC().Format(time.RFC3339Nano),
	}
	for event, want := range cases {
		if got := canonicalTripOccurredAt(trip, event); got != want {
			t.Errorf("event %s: expected occurred_at %s, got %s", event, want, got)
		}
	}

	bare := models.Trip{ID: 2}
	for _, event := range []string{"created", "started", "completed", "deleted"} {
		if got := canonicalTripOccurredAt(bare, event); got != canonicalNoTimestamp {
			t.Errorf("event %s: expected deterministic fallback, got %s", event, got)
		}
	}
}

// fakeProcessedEventRepository exercises the service-level dedupe path
// without requiring a live Postgres instance.
type fakeProcessedEventRepository struct {
	events       map[string]*models.ProcessedEvent
	releaseCalls int
}

func processedEventKey(consumerName, eventID string) string {
	return consumerName + "\x00" + eventID
}

func (f *fakeProcessedEventRepository) ClaimEvent(consumerName, eventID string) (bool, error) {
	if f.events == nil {
		f.events = make(map[string]*models.ProcessedEvent)
	}
	key := processedEventKey(consumerName, eventID)
	if _, exists := f.events[key]; exists {
		return false, nil
	}
	f.events[key] = &models.ProcessedEvent{
		ConsumerName: consumerName,
		EventID:      eventID,
		CreatedAt:    time.Now().UTC(),
	}
	return true, nil
}

func (f *fakeProcessedEventRepository) MarkEventProcessed(consumerName, eventID string) error {
	claim, exists := f.events[processedEventKey(consumerName, eventID)]
	if !exists || claim.ProcessedAt != nil {
		return fmt.Errorf("no pending claim")
	}
	now := time.Now().UTC()
	claim.ProcessedAt = &now
	return nil
}

func (f *fakeProcessedEventRepository) ReleaseEvent(consumerName, eventID string) error {
	f.releaseCalls++
	delete(f.events, processedEventKey(consumerName, eventID))
	return nil
}

func (f *fakeProcessedEventRepository) ReleaseStaleClaims(consumerName string, olderThan time.Time) error {
	for key, claim := range f.events {
		if claim.ProcessedAt == nil && claim.CreatedAt.Before(olderThan) {
			if consumerName == "" || claim.ConsumerName == consumerName {
				delete(f.events, key)
			}
		}
	}
	return nil
}

func TestProcessCanonicalOnceClaimsAndFinalizesInPostgres(t *testing.T) {
	repo := &fakeProcessedEventRepository{}
	svc := &RabbitMQService{}
	svc.SetProcessedEventRepository(repo)

	calls := 0
	processed, err := svc.ProcessCanonicalOnce("navigation-completions", "evt-1", func() error {
		calls++
		return nil
	})
	if err != nil || !processed {
		t.Fatalf("first claim should process: processed=%v err=%v", processed, err)
	}
	if calls != 1 {
		t.Fatalf("expected one handler call, got %d", calls)
	}
	claim := repo.events[processedEventKey("navigation-completions", "evt-1")]
	if claim == nil || claim.ProcessedAt == nil {
		t.Fatal("successful processing must finalize processed_at")
	}

	processed, err = svc.ProcessCanonicalOnce("navigation-completions", "evt-1", func() error {
		calls++
		return nil
	})
	if err != nil || processed {
		t.Fatalf("duplicate should be skipped: processed=%v err=%v", processed, err)
	}
	if calls != 1 {
		t.Fatalf("duplicate must not call handler; got %d calls", calls)
	}

	if err := svc.ReleaseCanonicalEvent("navigation-completions", "evt-1"); err != nil {
		t.Fatalf("release failed: %v", err)
	}
	processed, err = svc.ProcessCanonicalOnce("navigation-completions", "evt-1", func() error {
		calls++
		return nil
	})
	if err != nil || !processed || calls != 2 {
		t.Fatalf("released claim should be reprocessable: processed=%v err=%v calls=%d", processed, err, calls)
	}
}

func TestProcessCanonicalOnceReleasesClaimOnHandlerFailure(t *testing.T) {
	repo := &fakeProcessedEventRepository{}
	svc := &RabbitMQService{}
	svc.SetProcessedEventRepository(repo)

	_, err := svc.ProcessCanonicalOnce("navigation-completions", "evt-2", func() error {
		return errors.New("boom")
	})
	if err == nil {
		t.Fatal("handler failure should be returned")
	}
	if _, exists := repo.events[processedEventKey("navigation-completions", "evt-2")]; exists {
		t.Fatal("failed handler must release its claim so redelivery can retry")
	}
	if repo.releaseCalls == 0 {
		t.Fatal("expected a release call after handler failure")
	}
}

func canonicalValidationBody(t *testing.T, mutate func(map[string]interface{})) []byte {
	t.Helper()
	now := time.Now().UTC().Format(time.RFC3339Nano)
	envelope := map[string]interface{}{
		"event_id":       "evt-1",
		"event_type":     CanonicalNavigationCompletionEventType,
		"schema_version": CanonicalSchemaVersion,
		"occurred_at":    now,
		"recorded_at":    now,
		"source_service": "navigation",
		"data": map[string]interface{}{
			"trip_id":   "42",
			"speed_mps": 1.5,
		},
	}
	if mutate != nil {
		mutate(envelope)
	}
	body, err := json.Marshal(envelope)
	if err != nil {
		t.Fatalf("failed to marshal test envelope: %v", err)
	}
	return body
}

func TestValidateCanonicalEnvelopeJSON(t *testing.T) {
	cases := []struct {
		name    string
		mutate  func(map[string]interface{})
		wantErr string
	}{
		{name: "valid"},
		{
			name:    "missing event_id",
			mutate:  func(e map[string]interface{}) { delete(e, "event_id") },
			wantErr: "event_id",
		},
		{
			name:    "missing data",
			mutate:  func(e map[string]interface{}) { delete(e, "data") },
			wantErr: "data",
		},
		{
			name:    "wrong event type",
			mutate:  func(e map[string]interface{}) { e["event_type"] = "trip.created.v1" },
			wantErr: "event_type",
		},
		{
			name:    "bad schema version",
			mutate:  func(e map[string]interface{}) { e["schema_version"] = "2.0" },
			wantErr: "schema_version",
		},
		{
			name:    "unit field is not numeric",
			mutate:  func(e map[string]interface{}) { e["data"].(map[string]interface{})["speed_mps"] = "fast" },
			wantErr: "speed_mps",
		},
		{
			name: "far future occurred_at",
			mutate: func(e map[string]interface{}) {
				e["occurred_at"] = time.Now().UTC().Add(48 * time.Hour).Format(time.RFC3339Nano)
			},
			wantErr: "future",
		},
		{
			name: "very old occurred_at",
			mutate: func(e map[string]interface{}) {
				e["occurred_at"] = time.Now().UTC().Add(-400 * 24 * time.Hour).Format(time.RFC3339Nano)
			},
			wantErr: "old",
		},
		{
			name: "deterministic no-timestamp fallback is allowed",
			mutate: func(e map[string]interface{}) {
				e["occurred_at"] = canonicalNoTimestamp
			},
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			err := ValidateCanonicalEnvelopeJSON(canonicalValidationBody(t, tc.mutate), CanonicalNavigationCompletionEventType)
			if tc.wantErr == "" {
				if err != nil {
					t.Fatalf("unexpected validation error: %v", err)
				}
				return
			}
			if err == nil || !strings.Contains(err.Error(), tc.wantErr) {
				t.Fatalf("expected error containing %q, got %v", tc.wantErr, err)
			}
		})
	}

	// The expected type is enforced against the caller's binding too.
	if err := ValidateCanonicalEnvelopeJSON(canonicalValidationBody(t, nil), "trip.created.v1"); err == nil {
		t.Fatal("unexpected event type must be rejected even without a built-in expectation")
	}
}

func TestValidateCanonicalEnvelopeStruct(t *testing.T) {
	now := time.Now().UTC().Format(time.RFC3339Nano)
	envelope := models.CanonicalEvent{
		EventID:       "evt-struct",
		EventType:     canonicalTripEventType("created"),
		SchemaVersion: CanonicalSchemaVersion,
		OccurredAt:    canonicalNoTimestamp,
		RecordedAt:    now,
		SourceService: CanonicalSourceService,
		Data:          models.CanonicalTripData{TripID: "42", CarID: "2"},
	}
	if err := ValidateCanonicalEnvelope(envelope, envelope.EventType); err != nil {
		t.Fatalf("valid canonical struct should pass: %v", err)
	}
	envelope.EventID = ""
	if err := ValidateCanonicalEnvelope(envelope, envelope.EventType); err == nil {
		t.Fatal("missing event_id must be rejected before publish")
	}
}

func TestCanonicalRetryDecisionAndHeaderParsing(t *testing.T) {
	action, next := canonicalRetryDecision(0, CanonicalMaxRetries)
	if action != canonicalRetryRequeue || next != 1 {
		t.Fatalf("first failure: got %s/%d", action, next)
	}
	action, next = canonicalRetryDecision(CanonicalMaxRetries, CanonicalMaxRetries)
	if action != canonicalRetryDLQ || next != CanonicalMaxRetries+1 {
		t.Fatalf("failure after max retries: got %s/%d", action, next)
	}

	headers := amqp.Table{CanonicalRetryHeader: int32(2)}
	if got := canonicalRetryCountFromHeaders(headers); got != 2 {
		t.Fatalf("expected retry count 2, got %d", got)
	}
	headers[CanonicalRetryHeader] = "3"
	if got := canonicalRetryCountFromHeaders(headers); got != 3 {
		t.Fatalf("expected string retry count 3, got %d", got)
	}
	if got := canonicalRetryCountFromHeaders(nil); got != 0 {
		t.Fatalf("expected zero retry count for nil headers, got %d", got)
	}
}

func TestCanonicalDLQMessagePreservesOriginalPayloadAndFailure(t *testing.T) {
	original := []byte(`{"event_id":"evt-9","event_type":"navigation.trip.completed.v1"}`)
	delivery := amqp.Delivery{
		Body:      original,
		Headers:   amqp.Table{"source": "navigation"},
		MessageId: "msg-9",
	}
	failedAt := time.Date(2026, 11, 30, 12, 0, 0, 0, time.UTC)
	message := newCanonicalDLQMessage(delivery, "cavgotrips.navigation-completions", 4, errors.New("handler failed"), "stack-trace", failedAt)

	if message.OriginalPayload != string(original) {
		t.Fatalf("original payload not preserved: %s", message.OriginalPayload)
	}
	if message.Error != "handler failed" || message.Stack != "stack-trace" {
		t.Fatalf("failure details missing: %+v", message)
	}
	if message.RetryCount != 4 || message.Queue != "cavgotrips.navigation-completions" {
		t.Fatalf("unexpected DLQ metadata: %+v", message)
	}

	body, err := json.Marshal(message)
	if err != nil {
		t.Fatalf("DLQ message must be JSON serializable: %v", err)
	}
	var decoded map[string]interface{}
	if err := json.Unmarshal(body, &decoded); err != nil {
		t.Fatalf("DLQ message JSON invalid: %v", err)
	}
	if decoded["original_payload"] != string(original) {
		t.Fatalf("decoded original payload mismatch: %v", decoded["original_payload"])
	}
}

func TestRunCanonicalHandlerCapturesPanic(t *testing.T) {
	err, stack := runCanonicalHandler(func([]byte) error {
		panic("boom")
	}, nil)
	if err == nil || !strings.Contains(err.Error(), "boom") {
		t.Fatalf("expected panic to become an error, got %v", err)
	}
	if stack == "" {
		t.Fatal("expected stack trace for DLQ diagnostics")
	}
}
