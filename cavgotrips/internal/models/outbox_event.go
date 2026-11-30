package models

import "time"

const (
	OutboxStatusPending   = "pending"
	OutboxStatusPublished = "published"
	OutboxStatusDead      = "dead"
)

// OutboxEvent is the transactional record of a canonical fact. The envelope
// identity and timestamps are computed once, inside the domain transaction,
// and the relay only republishes the stored bytes.
type OutboxEvent struct {
	ID               int64      `gorm:"primaryKey" json:"id"`
	EventID          string     `gorm:"uniqueIndex:idx_outbox_events_event_id;size:128;not null" json:"event_id"`
	EventType        string     `gorm:"size:128;not null" json:"event_type"`
	SchemaVersion    string     `gorm:"size:32;not null" json:"schema_version"`
	AggregateType    string     `gorm:"size:64;not null;index:idx_outbox_events_aggregate,priority:1" json:"aggregate_type"`
	AggregateID      string     `gorm:"size:64;not null;index:idx_outbox_events_aggregate,priority:2" json:"aggregate_id"`
	AggregateVersion int64      `gorm:"not null;index:idx_outbox_events_aggregate,priority:3" json:"aggregate_version"`
	RoutingKey       string     `gorm:"size:255;not null" json:"routing_key"`
	Payload          string     `gorm:"type:jsonb;not null" json:"payload"`
	Status           string     `gorm:"size:32;not null;index:idx_outbox_events_status_available,priority:1" json:"status"`
	Attempts         int        `gorm:"not null;default:0" json:"attempts"`
	AvailableAt      time.Time  `gorm:"not null;index:idx_outbox_events_status_available,priority:2" json:"available_at"`
	LockedAt         *time.Time `json:"locked_at,omitempty"`
	LockedBy         *string    `gorm:"size:128" json:"locked_by,omitempty"`
	CreatedAt        time.Time  `gorm:"not null" json:"created_at"`
	PublishedAt      *time.Time `json:"published_at,omitempty"`
	LastError        string     `gorm:"type:text" json:"last_error,omitempty"`
	OccurredAt       string     `gorm:"size:64;not null" json:"occurred_at"`
	RecordedAt       string     `gorm:"size:64;not null" json:"recorded_at"`
}

func (OutboxEvent) TableName() string {
	return "outbox_events"
}
