package service

import (
	"cavgotrips/internal/models"
	"context"
	"fmt"
	"log"
	"sort"
	"sync"
	"time"
)

const (
	outboxDefaultPollInterval = time.Second
	outboxDefaultBatchSize    = 100
	outboxDefaultMaxAttempts  = 3
	outboxClaimStaleAfter     = 10 * time.Minute
	outboxBaseRetryDelay      = time.Second
)

// OutboxRelayRepository is the narrow relay view of the outbox table.
type OutboxRelayRepository interface {
	ClaimBatch(ctx context.Context, limit int, now time.Time, workerID string, maxAttempts int) ([]models.OutboxEvent, error)
	MarkPublished(ctx context.Context, eventID, workerID string, publishedAt time.Time) error
	MarkFailed(ctx context.Context, eventID, workerID string, availableAt time.Time, lastError string, dead bool) error
	ReleaseStaleClaims(ctx context.Context, workerID string, olderThan time.Time) error
}

type OutboxRelayConfig struct {
	Enabled      bool
	PollInterval time.Duration
	BatchSize    int
	MaxAttempts  int
	WorkerID     string
}

type OutboxRelay struct {
	repo      OutboxRelayRepository
	publisher OutboxEventPublisher
	cfg       OutboxRelayConfig
	now       func() time.Time

	stop     chan struct{}
	stopOnce sync.Once
}

func NewOutboxRelay(repo OutboxRelayRepository, publisher OutboxEventPublisher, cfg OutboxRelayConfig) *OutboxRelay {
	if cfg.PollInterval <= 0 {
		cfg.PollInterval = outboxDefaultPollInterval
	}
	if cfg.BatchSize <= 0 {
		cfg.BatchSize = outboxDefaultBatchSize
	}
	if cfg.MaxAttempts <= 0 {
		cfg.MaxAttempts = outboxDefaultMaxAttempts
	}
	if cfg.WorkerID == "" {
		cfg.WorkerID = "cavgotrips"
	}
	return &OutboxRelay{
		repo:      repo,
		publisher: publisher,
		cfg:       cfg,
		now:       time.Now,
		stop:      make(chan struct{}),
	}
}

// Run processes a batch immediately, then polls until its context is cancelled
// or Shutdown is called.
func (r *OutboxRelay) Run(ctx context.Context) error {
	if r == nil || !r.cfg.Enabled {
		return nil
	}
	if err := r.ReleaseStaleClaims(ctx); err != nil {
		log.Printf("[Outbox] Could not release stale claims: %v", err)
	}

	ticker := time.NewTicker(r.cfg.PollInterval)
	defer ticker.Stop()
	for {
		if err := r.ProcessBatch(ctx); err != nil && ctx.Err() == nil {
			log.Printf("[Outbox] Relay batch failed: %v", err)
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-r.stop:
			return nil
		case <-ticker.C:
		}
	}
}

// Shutdown is the graceful stop hook called before the process exits.
func (r *OutboxRelay) Shutdown() {
	if r == nil {
		return
	}
	r.stopOnce.Do(func() { close(r.stop) })
}

func (r *OutboxRelay) ReleaseStaleClaims(ctx context.Context) error {
	if r.repo == nil {
		return fmt.Errorf("outbox repository is not configured")
	}
	olderThan := r.currentTime().Add(-outboxClaimStaleAfter)
	return r.repo.ReleaseStaleClaims(ctx, r.cfg.WorkerID, olderThan)
}

func (r *OutboxRelay) ProcessBatch(ctx context.Context) error {
	if r.repo == nil {
		return fmt.Errorf("outbox repository is not configured")
	}
	if r.publisher == nil {
		return fmt.Errorf("outbox publisher is not configured")
	}

	now := r.currentTime()
	events, err := r.repo.ClaimBatch(ctx, r.cfg.BatchSize, now, r.cfg.WorkerID, r.cfg.MaxAttempts)
	if err != nil {
		return err
	}
	sort.SliceStable(events, func(i, j int) bool {
		return outboxEventLess(events[i], events[j])
	})

	for _, event := range events {
		if event.Status != models.OutboxStatusPending {
			continue
		}

		body := []byte(event.Payload)
		if err := ValidateCanonicalEnvelopeJSON(body, event.EventType); err != nil {
			if markErr := r.markFailure(ctx, event, now, fmt.Errorf("stored envelope is invalid: %w", err)); markErr != nil {
				return markErr
			}
			continue
		}

		if err := r.publisher.Publish(event.RoutingKey, body); err != nil {
			if markErr := r.markFailure(ctx, event, now, err); markErr != nil {
				return markErr
			}
			continue
		}

		if err := r.repo.MarkPublished(ctx, event.EventID, r.cfg.WorkerID, now); err != nil {
			return fmt.Errorf("mark outbox event %s published: %w", event.EventID, err)
		}
	}
	return nil
}

func (r *OutboxRelay) markFailure(ctx context.Context, event models.OutboxEvent, now time.Time, publishErr error) error {
	attempts := event.Attempts + 1
	dead := attempts >= r.cfg.MaxAttempts
	availableAt := now
	if !dead {
		availableAt = now.Add(outboxRetryDelay(attempts))
	}
	err := r.repo.MarkFailed(ctx, event.EventID, r.cfg.WorkerID, availableAt, publishErr.Error(), dead)
	if err != nil {
		return fmt.Errorf("mark outbox event %s failed: %w", event.EventID, err)
	}
	return nil
}

func (r *OutboxRelay) currentTime() time.Time {
	now := r.now
	if now == nil {
		now = time.Now
	}
	return now().UTC()
}

func outboxEventLess(a, b models.OutboxEvent) bool {
	if a.AggregateType != b.AggregateType {
		return a.AggregateType < b.AggregateType
	}
	if a.AggregateID != b.AggregateID {
		return a.AggregateID < b.AggregateID
	}
	if a.AggregateVersion != b.AggregateVersion {
		return a.AggregateVersion < b.AggregateVersion
	}
	return a.ID < b.ID
}

func outboxRetryDelay(attempt int) time.Duration {
	if attempt <= 1 {
		return outboxBaseRetryDelay
	}
	shift := attempt - 1
	if shift > 10 {
		shift = 10
	}
	return outboxBaseRetryDelay * time.Duration(1<<uint(shift))
}
