package repository

import (
	"cavgotrips/internal/models"
	"sync"
	"testing"

	"gorm.io/gorm/schema"
)

func TestOutboxEventSchema(t *testing.T) {
	parsed, err := schema.Parse(&models.OutboxEvent{}, &sync.Map{}, schema.NamingStrategy{})
	if err != nil {
		t.Fatalf("failed to parse OutboxEvent schema: %v", err)
	}
	if parsed.Table != "outbox_events" {
		t.Fatalf("expected table outbox_events, got %s", parsed.Table)
	}

	eventIDIndex := parsed.LookIndex("idx_outbox_events_event_id")
	if eventIDIndex == nil {
		t.Fatal("missing unique index idx_outbox_events_event_id")
	}
	if eventIDIndex.Class != "UNIQUE" {
		t.Fatalf("event_id index must be unique, got class %q", eventIDIndex.Class)
	}
	if !indexHasColumns(eventIDIndex, "event_id") {
		t.Fatalf("event_id unique index must cover event_id, got %v", indexColumnNames(eventIDIndex))
	}

	relayIndex := parsed.LookIndex("idx_outbox_events_status_available")
	if relayIndex == nil {
		t.Fatal("missing relay index idx_outbox_events_status_available")
	}
	if !indexHasColumns(relayIndex, "status", "available_at") {
		t.Fatalf("relay index must cover (status, available_at), got %v", indexColumnNames(relayIndex))
	}

	aggregateIndex := parsed.LookIndex("idx_outbox_events_aggregate")
	if aggregateIndex == nil {
		t.Fatal("missing aggregate index idx_outbox_events_aggregate")
	}
	if !indexHasColumns(
		aggregateIndex,
		"aggregate_type",
		"aggregate_id",
		"aggregate_version",
	) {
		t.Fatalf(
			"aggregate index must cover (aggregate_type, aggregate_id, aggregate_version), got %v",
			indexColumnNames(aggregateIndex),
		)
	}
}

func indexHasColumns(index *schema.Index, wanted ...string) bool {
	if index == nil {
		return false
	}
	columns := make(map[string]bool, len(index.Fields))
	for _, field := range index.Fields {
		if field.Field != nil {
			columns[field.Field.DBName] = true
		}
	}
	for _, name := range wanted {
		if !columns[name] {
			return false
		}
	}
	return true
}

func indexColumnNames(index *schema.Index) []string {
	names := make([]string, 0, len(index.Fields))
	for _, field := range index.Fields {
		if field.Field != nil {
			names = append(names, field.Field.DBName)
		}
	}
	return names
}
