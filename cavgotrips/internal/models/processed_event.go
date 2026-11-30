package models

import "time"

// ProcessedEvent records that a named consumer has claimed a canonical event.
// The unique (consumer_name, event_id) pair is the authoritative dedupe key:
// it is shared by every replica and survives process restarts.
//
// ProcessedAt is nil while the claim is in flight. It is set only after the
// handler succeeds; stale in-flight claims are released on startup.
type ProcessedEvent struct {
	ID           uint64     `gorm:"primaryKey"`
	ConsumerName string     `gorm:"size:255;not null;uniqueIndex:idx_processed_events_consumer_event"`
	EventID      string     `gorm:"size:512;not null;uniqueIndex:idx_processed_events_consumer_event"`
	ProcessedAt  *time.Time `gorm:"index:idx_processed_events_processed_at"`
	CreatedAt    time.Time  `gorm:"not null"`
}

func (ProcessedEvent) TableName() string {
	return "processed_events"
}
