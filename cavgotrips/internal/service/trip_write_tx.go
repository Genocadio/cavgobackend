package service

import (
	"cavgotrips/internal/models"
	"cavgotrips/internal/repository"
	"fmt"

	"gorm.io/gorm"
)

type gormLifecycleWriter struct {
	db          *gorm.DB
	outbox      repository.OutboxRepository
	logsEnabled bool
}

// NewGormLifecycleWriter is the only component that owns the domain
// transaction boundary for trip lifecycle changes.
func NewGormLifecycleWriter(db *gorm.DB, outbox repository.OutboxRepository, logsEnabled bool) LifecycleWriter {
	return &gormLifecycleWriter{db: db, outbox: outbox, logsEnabled: logsEnabled}
}

func (w *gormLifecycleWriter) Write(fn func(tx TripWriteTx) error) error {
	if w == nil || w.db == nil {
		return fmt.Errorf("trip lifecycle writer is not configured")
	}
	return w.db.Transaction(func(tx *gorm.DB) error {
		return fn(gormTripWriteTx{
			trips: repository.NewTripRepository(tx),
			logs:  repository.NewTripLogRepository(tx),
			outbox: txOutboxEnqueuer{
				repo: w.outbox,
				tx:   tx,
			},
		})
	})
}

func (w *gormLifecycleWriter) LogsEnabled() bool {
	return w != nil && w.logsEnabled
}

type gormTripWriteTx struct {
	trips  repository.TripRepository
	logs   repository.TripLogRepository
	outbox OutboxEnqueuer
}

func (tx gormTripWriteTx) Trips() repository.TripRepository {
	return tx.trips
}

func (tx gormTripWriteTx) Logs() repository.TripLogRepository {
	return tx.logs
}

func (tx gormTripWriteTx) Outbox() OutboxEnqueuer {
	return tx.outbox
}

type txOutboxEnqueuer struct {
	repo repository.OutboxRepository
	tx   *gorm.DB
}

func (e txOutboxEnqueuer) Enqueue(event *models.OutboxEvent) error {
	if e.repo == nil {
		return fmt.Errorf("outbox repository is not configured")
	}
	return e.repo.InsertInTx(e.tx, event)
}
