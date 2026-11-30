package repository

import (
	"cavgotrips/internal/models"
	"sync"
	"testing"

	"gorm.io/gorm/schema"
)

func TestProcessedEventHasUniqueConsumerEventIndex(t *testing.T) {
	parsed, err := schema.Parse(&models.ProcessedEvent{}, &sync.Map{}, schema.NamingStrategy{})
	if err != nil {
		t.Fatalf("failed to parse ProcessedEvent schema: %v", err)
	}
	if parsed.Table != "processed_events" {
		t.Fatalf("expected table processed_events, got %s", parsed.Table)
	}

	index := parsed.LookIndex("idx_processed_events_consumer_event")
	if index == nil {
		t.Fatal("missing unique index idx_processed_events_consumer_event")
	}
	if index.Class != "UNIQUE" {
		t.Fatalf("processed event dedupe index must be unique, got class %q", index.Class)
	}

	columns := make(map[string]bool, len(index.Fields))
	for _, field := range index.Fields {
		if field.Field != nil {
			columns[field.Field.DBName] = true
		}
	}
	if !columns["consumer_name"] || !columns["event_id"] {
		t.Fatalf("unique index must cover (consumer_name, event_id), got %v", columns)
	}
}
