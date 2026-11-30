package repository

import (
	"cavgotrips/internal/models"
	"context"
	"fmt"
	"time"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

const outboxClaimStaleAfter = 10 * time.Minute

type outboxRepository struct {
	db *gorm.DB
}

func NewOutboxRepository(db *gorm.DB) OutboxRepository {
	return &outboxRepository{db: db}
}

// InsertInTx writes an outbox row using the caller's transaction. The unique
// event_id makes a repeated lifecycle fact a no-op instead of a duplicate.
func (r *outboxRepository) InsertInTx(tx *gorm.DB, event *models.OutboxEvent) error {
	if tx == nil {
		return fmt.Errorf("outbox insert requires a transaction")
	}
	if event == nil {
		return fmt.Errorf("outbox event is nil")
	}
	if event.EventID == "" {
		return fmt.Errorf("outbox event_id is required")
	}
	if event.Status == "" {
		event.Status = models.OutboxStatusPending
	}
	if event.CreatedAt.IsZero() {
		event.CreatedAt = time.Now().UTC()
	}
	if event.AvailableAt.IsZero() {
		event.AvailableAt = event.CreatedAt
	}

	return tx.Clauses(clause.OnConflict{
		Columns:   []clause.Column{{Name: "event_id"}},
		DoNothing: true,
	}).Create(event).Error
}

// ClaimBatch atomically locks a bounded set of pending rows. UPDATE ... RETURNING
// with FOR UPDATE SKIP LOCKED lets multiple relay replicas work without handing
// the same event to two publishers.
func (r *outboxRepository) ClaimBatch(ctx context.Context, limit int, now time.Time, workerID string, maxAttempts int) ([]models.OutboxEvent, error) {
	if limit <= 0 {
		return nil, fmt.Errorf("outbox claim limit must be positive")
	}
	if workerID == "" {
		workerID = "unknown"
	}
	if maxAttempts <= 0 {
		maxAttempts = 1
	}

	staleBefore := now.Add(-outboxClaimStaleAfter)
	const query = `
UPDATE outbox_events
SET locked_at = ?, locked_by = ?
WHERE event_id IN (
    SELECT event_id
    FROM outbox_events
    WHERE status = ?
      AND available_at <= ?
      AND attempts < ?
      AND (locked_at IS NULL OR locked_at < ?)
    ORDER BY id
    FOR UPDATE SKIP LOCKED
    LIMIT ?
)
RETURNING id, event_id, event_type, schema_version, aggregate_type,
          aggregate_id, aggregate_version, routing_key, payload, status,
          attempts, available_at, locked_at, locked_by, created_at,
          published_at, last_error, occurred_at, recorded_at`

	var events []models.OutboxEvent
	err := r.db.WithContext(ctx).Raw(query,
		now,
		workerID,
		models.OutboxStatusPending,
		now,
		maxAttempts,
		staleBefore,
		limit,
	).Scan(&events).Error
	if err != nil {
		return nil, fmt.Errorf("claim outbox batch: %w", err)
	}
	return events, nil
}

func (r *outboxRepository) MarkPublished(ctx context.Context, eventID, workerID string, publishedAt time.Time) error {
	result := r.db.WithContext(ctx).Model(&models.OutboxEvent{}).
		Where("event_id = ?", eventID).
		Where("locked_by IS NULL OR locked_by = ?", workerID).
		Updates(map[string]interface{}{
			"status":       models.OutboxStatusPublished,
			"published_at": publishedAt,
			"locked_at":    nil,
			"locked_by":    nil,
			"last_error":   "",
		})
	if result.Error != nil {
		return fmt.Errorf("mark outbox event %s published: %w", eventID, result.Error)
	}
	return nil
}

func (r *outboxRepository) MarkFailed(ctx context.Context, eventID, workerID string, availableAt time.Time, lastError string, dead bool) error {
	status := models.OutboxStatusPending
	if dead {
		status = models.OutboxStatusDead
	}
	result := r.db.WithContext(ctx).Model(&models.OutboxEvent{}).
		Where("event_id = ?", eventID).
		Where("locked_by IS NULL OR locked_by = ?", workerID).
		Updates(map[string]interface{}{
			"status":       status,
			"attempts":     gorm.Expr("attempts + 1"),
			"available_at": availableAt,
			"locked_at":    nil,
			"locked_by":    nil,
			"last_error":   lastError,
		})
	if result.Error != nil {
		return fmt.Errorf("mark outbox event %s failed: %w", eventID, result.Error)
	}
	return nil
}

func (r *outboxRepository) ReleaseStaleClaims(ctx context.Context, workerID string, olderThan time.Time) error {
	query := r.db.WithContext(ctx).Model(&models.OutboxEvent{}).
		Where("status = ?", models.OutboxStatusPending).
		Where("locked_at IS NOT NULL").
		Where("locked_at < ?", olderThan)
	if workerID != "" {
		query = query.Where("locked_by = ?", workerID)
	}
	result := query.Updates(map[string]interface{}{
		"locked_at": nil,
		"locked_by": nil,
	})
	if result.Error != nil {
		return fmt.Errorf("release stale outbox claims: %w", result.Error)
	}
	return nil
}
