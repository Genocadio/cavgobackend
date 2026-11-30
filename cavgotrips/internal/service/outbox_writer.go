package service

import (
	"cavgotrips/internal/models"
	"cavgotrips/internal/repository"
	"encoding/json"
	"fmt"
	"strconv"
	"time"
)

// OutboxEnqueuer is the narrow seam used by lifecycle writes. The concrete
// implementation inserts with the same *gorm.DB transaction as the domain row.
type OutboxEnqueuer interface {
	Enqueue(event *models.OutboxEvent) error
}

// TripWriteTx groups the repositories a trip lifecycle transition needs
// inside one database transaction.
type TripWriteTx interface {
	Trips() repository.TripRepository
	Logs() repository.TripLogRepository
	Outbox() OutboxEnqueuer
}

// LifecycleWriter gives service methods a transaction boundary without
// exposing *gorm.DB throughout the service layer.
type LifecycleWriter interface {
	Write(fn func(tx TripWriteTx) error) error
}

// OutboxEventPublisher is the relay-facing publisher. RabbitMQService provides
// the concrete implementation with mandatory routing and publisher confirms.
type OutboxEventPublisher interface {
	Publish(routingKey string, body []byte) error
}

type canonicalTripEventEnqueuer struct {
	now func() time.Time
}

func (e canonicalTripEventEnqueuer) Enqueue(outbox OutboxEnqueuer, event string, trip models.Trip) error {
	now := e.now
	if now == nil {
		now = time.Now
	}
	recordedAt := now().UTC()
	envelope, err := buildCanonicalTripEnvelope(event, trip, recordedAt)
	if err != nil {
		return err
	}

	payload, err := json.Marshal(envelope)
	if err != nil {
		return fmt.Errorf("marshal canonical trip.%s outbox payload: %w", event, err)
	}

	row := &models.OutboxEvent{
		EventID:          envelope.EventID,
		EventType:        envelope.EventType,
		SchemaVersion:    envelope.SchemaVersion,
		AggregateType:    "trip",
		AggregateID:      strconv.FormatInt(trip.ID, 10),
		AggregateVersion: canonicalTripAggregateVersion(envelope.OccurredAt),
		RoutingKey:       canonicalTripRoutingKey(event),
		Payload:          string(payload),
		Status:           models.OutboxStatusPending,
		AvailableAt:      recordedAt,
		CreatedAt:        recordedAt,
		OccurredAt:       envelope.OccurredAt,
		RecordedAt:       envelope.RecordedAt,
	}
	return outbox.Enqueue(row)
}

// buildCanonicalTripEnvelope is the single place that derives canonical trip
// identity. Both the outbox writer and the direct publisher use it, but the
// relay never calls it: it republishes the envelope stored in the outbox row.
func buildCanonicalTripEnvelope(event string, trip models.Trip, recordedAt time.Time) (models.CanonicalEvent, error) {
	eventType := canonicalTripEventType(event)
	occurredAt := canonicalTripOccurredAt(trip, event)
	envelope := models.CanonicalEvent{
		EventID:       canonicalTripEventID(trip.ID, eventType, occurredAt),
		EventType:     eventType,
		SchemaVersion: CanonicalSchemaVersion,
		OccurredAt:    occurredAt,
		RecordedAt:    recordedAt.UTC().Format(time.RFC3339Nano),
		SourceService: CanonicalSourceService,
		Data:          models.NewCanonicalTripData(trip, event),
	}
	if err := ValidateCanonicalEnvelope(envelope, eventType); err != nil {
		return models.CanonicalEvent{}, fmt.Errorf("invalid canonical trip.%s envelope: %w", event, err)
	}
	return envelope, nil
}

func canonicalTripRoutingKey(event string) string {
	return fmt.Sprintf("cavgo.trip.v1.%s", event)
}

// canonicalTripAggregateVersion is a deterministic ordering key derived from
// the domain fact's timestamp. It avoids inventing a new publish-time clock.
func canonicalTripAggregateVersion(occurredAt string) int64 {
	parsed, err := time.Parse(time.RFC3339Nano, occurredAt)
	if err != nil || parsed.UnixMilli() <= 0 {
		return 1
	}
	return parsed.UnixMilli()
}
