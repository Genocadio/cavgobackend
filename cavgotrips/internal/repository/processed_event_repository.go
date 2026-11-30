package repository

import (
	"cavgotrips/internal/models"
	"fmt"
	"time"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

// ProcessedEventRepository provides atomic, cross-replica canonical event
// dedupe backed by the processed_events unique constraint.
type ProcessedEventRepository interface {
	// ClaimEvent inserts a pending claim. It returns true only for the caller
	// that won the unique (consumer_name, event_id) key.
	ClaimEvent(consumerName, eventID string) (bool, error)
	// MarkEventProcessed finalizes a successful claim.
	MarkEventProcessed(consumerName, eventID string) error
	// ReleaseEvent removes a claim so a retry/redelivery can process it again.
	ReleaseEvent(consumerName, eventID string) error
	// ReleaseStaleClaims clears pending claims left behind by a crashed worker.
	ReleaseStaleClaims(consumerName string, olderThan time.Time) error
}

type processedEventRepository struct {
	db *gorm.DB
}

func NewProcessedEventRepository(db *gorm.DB) ProcessedEventRepository {
	return &processedEventRepository{db: db}
}

func (r *processedEventRepository) ClaimEvent(consumerName, eventID string) (bool, error) {
	if consumerName == "" || eventID == "" {
		return false, fmt.Errorf("consumer_name and event_id are required")
	}

	claim := &models.ProcessedEvent{
		ConsumerName: consumerName,
		EventID:      eventID,
		CreatedAt:    time.Now().UTC(),
	}
	result := r.db.Clauses(clause.OnConflict{
		Columns: []clause.Column{
			{Name: "consumer_name"},
			{Name: "event_id"},
		},
		DoNothing: true,
	}).Create(claim)
	if result.Error != nil {
		return false, result.Error
	}
	return result.RowsAffected > 0, nil
}

func (r *processedEventRepository) MarkEventProcessed(consumerName, eventID string) error {
	result := r.db.Model(&models.ProcessedEvent{}).
		Where("consumer_name = ? AND event_id = ? AND processed_at IS NULL", consumerName, eventID).
		Update("processed_at", time.Now().UTC())
	if result.Error != nil {
		return result.Error
	}
	if result.RowsAffected == 0 {
		return fmt.Errorf("no pending processed_events claim for consumer=%s event=%s", consumerName, eventID)
	}
	return nil
}

func (r *processedEventRepository) ReleaseEvent(consumerName, eventID string) error {
	return r.db.Where("consumer_name = ? AND event_id = ?", consumerName, eventID).
		Delete(&models.ProcessedEvent{}).Error
}

func (r *processedEventRepository) ReleaseStaleClaims(consumerName string, olderThan time.Time) error {
	query := r.db.Where("processed_at IS NULL AND created_at < ?", olderThan)
	if consumerName != "" {
		query = query.Where("consumer_name = ?", consumerName)
	}
	return query.Delete(&models.ProcessedEvent{}).Error
}
