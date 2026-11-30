package service

import (
	"cavgotrips/internal/models"
	"cavgotrips/internal/repository"
	"crypto/sha1"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"runtime/debug"
	"strconv"
	"sync"
	"time"

	amqp "github.com/rabbitmq/amqp091-go"
)

const (
	// CanonicalEventsExchange is the single topic exchange for domain facts.
	CanonicalEventsExchange = "cavgo.events"
	CanonicalSchemaVersion  = "1.0"
	CanonicalSourceService  = "cavgotrips"

	// CanonicalRetryHeader travels with a requeued delivery so each retry is
	// counted explicitly instead of relying solely on broker x-death headers.
	CanonicalRetryHeader = "x-canonical-retry-count"
	// CanonicalMaxRetries is the number of requeues before a fact goes to DLQ.
	CanonicalMaxRetries = 3
	// CanonicalClaimStaleAfter bounds how long a crashed worker may hold a
	// pending processed_events claim before startup releases it.
	CanonicalClaimStaleAfter = 15 * time.Minute

	canonicalDLQSuffix = ".dlq"

	// PublisherConfirmTimeout bounds how long the outbox relay waits for the
	// broker to acknowledge a canonical publish.
	PublisherConfirmTimeout = 5 * time.Second
)

// canonicalEventSeen is a legacy process-local helper kept for older callers
// and tests. Production navigation-completion dedupe uses the Postgres
// processed_events table via ProcessCanonicalOnce, which is shared by replicas
// and survives restarts.
var canonicalEventSeen sync.Map

const canonicalEventDedupeWindow = 24 * time.Hour

// Helper function to get map keys for debugging
func getMapKeys(m map[string]interface{}) []string {
	keys := make([]string, 0, len(m))
	for k := range m {
		keys = append(keys, k)
	}
	return keys
}

type RabbitMQService struct {
	conn               *amqp.Connection
	channel            *amqp.Channel
	queue              amqp.Queue
	processedEventRepo repository.ProcessedEventRepository

	// A dedicated channel is kept in publisher-confirm mode so consumer
	// traffic and legacy fanout publishes cannot disturb confirmation
	// sequence tracking.
	publishMu     sync.Mutex
	publishCh     *amqp.Channel
	confirmations <-chan amqp.Confirmation
	returns       <-chan amqp.Return
}

var _ OutboxEventPublisher = (*RabbitMQService)(nil)

func NewRabbitMQService(url, queueName string) (*RabbitMQService, error) {
	conn, err := amqp.Dial(url)
	if err != nil {
		return nil, fmt.Errorf("failed to connect to RabbitMQ: %w", err)
	}
	ch, err := conn.Channel()
	if err != nil {
		return nil, fmt.Errorf("failed to open channel: %w", err)
	}
	q, err := ch.QueueDeclare(
		queueName,
		true,  // durable
		false, // autoDelete
		false, // exclusive
		false, // noWait
		amqp.Table{
			"x-dead-letter-exchange":    "",
			"x-dead-letter-routing-key": queueName + ".dlq",
		},
	)
	if err != nil {
		return nil, fmt.Errorf("failed to declare queue: %w", err)
	}
	return &RabbitMQService{conn: conn, channel: ch, queue: q}, nil
}

// EnablePublisherConfirms puts a dedicated channel into confirm mode. The Go
// AMQP client names this operation Channel.Confirm; it is the equivalent of a
// RabbitTemplate ConfirmDeclare callback. Publish and NotifyPublish delivery
// tags are then matched by sequence before an outbox row may be marked done.
func (r *RabbitMQService) EnablePublisherConfirms() error {
	if r == nil || r.conn == nil {
		return fmt.Errorf("cannot enable publisher confirms without a connection")
	}
	r.publishMu.Lock()
	defer r.publishMu.Unlock()
	if r.publishCh != nil {
		return nil
	}

	ch, err := r.conn.Channel()
	if err != nil {
		return fmt.Errorf("open publisher channel: %w", err)
	}
	if err := ch.Confirm(false); err != nil {
		_ = ch.Close()
		return fmt.Errorf("enable publisher confirms: %w", err)
	}

	r.publishCh = ch
	r.confirmations = ch.NotifyPublish(make(chan amqp.Confirmation, 64))
	r.returns = ch.NotifyReturn(make(chan amqp.Return, 16))
	log.Printf("[Canonical] Publisher confirms enabled on dedicated channel")
	return nil
}

// Publish implements OutboxEventPublisher. It publishes the already-built
// canonical envelope bytes and returns only after the broker accepts them.
func (r *RabbitMQService) Publish(routingKey string, body []byte) error {
	if r == nil {
		return fmt.Errorf("RabbitMQ service is nil")
	}
	r.publishMu.Lock()
	defer r.publishMu.Unlock()

	if r.publishCh == nil || r.confirmations == nil {
		return fmt.Errorf("publisher confirms are not enabled")
	}
	if routingKey == "" {
		return fmt.Errorf("canonical routing key is required")
	}

	select {
	case returned := <-r.returns:
		return fmt.Errorf("broker returned canonical publish to %q: %d %s", returned.RoutingKey, returned.ReplyCode, returned.ReplyText)
	default:
	}

	seq := r.publishCh.GetNextPublishSeqNo()
	err := r.publishCh.Publish(
		CanonicalEventsExchange,
		routingKey,
		true,  // mandatory: an unroutable fact must not be marked published
		false, // immediate
		amqp.Publishing{
			ContentType:  "application/json",
			Body:         body,
			DeliveryMode: amqp.Persistent,
		},
	)
	if err != nil {
		return fmt.Errorf("publish canonical event %q: %w", routingKey, err)
	}

	timer := time.NewTimer(PublisherConfirmTimeout)
	defer timer.Stop()
	for {
		select {
		case confirm, ok := <-r.confirmations:
			if !ok {
				return fmt.Errorf("publisher confirmation channel closed before ack %d", seq)
			}
			if confirm.DeliveryTag < seq {
				continue
			}
			if confirm.DeliveryTag != seq {
				return fmt.Errorf("out-of-order publisher confirmation: got %d, want %d", confirm.DeliveryTag, seq)
			}
			if !confirm.Ack {
				return fmt.Errorf("broker nacked canonical publish %q", routingKey)
			}
			select {
			case returned := <-r.returns:
				return fmt.Errorf("broker returned canonical publish to %q: %d %s", returned.RoutingKey, returned.ReplyCode, returned.ReplyText)
			default:
			}
			return nil
		case returned := <-r.returns:
			return fmt.Errorf("broker returned canonical publish to %q: %d %s", returned.RoutingKey, returned.ReplyCode, returned.ReplyText)
		case <-timer.C:
			return fmt.Errorf("timed out waiting for publisher confirmation %d", seq)
		}
	}
}

func (r *RabbitMQService) PublishTripEvent(event string, trip models.Trip) error {
	msg := models.TripEventMessage{
		Event: event,
		Data:  trip,
	}
	body, err := json.Marshal(msg)
	if err != nil {
		return err
	}

	// Log the full JSON structure to the console
	log.Printf("[RabbitMQ Publish] Queue: %s, Event: %s, Message: %s\n", r.queue.Name, event, string(body))

	err = r.channel.Publish(
		"",           // exchange
		r.queue.Name, // routing key
		false,        // mandatory
		false,        // immediate
		amqp.Publishing{
			ContentType: "application/json",
			Body:        body,
		},
	)
	return err
}

// PublishTripEventToExchange publishes trip events to a fanout exchange
func (r *RabbitMQService) PublishTripEventToExchange(exchangeName string, event string, trip models.Trip) error {
	msg := models.TripEventMessage{
		Event: event,
		Data:  trip,
	}
	body, err := json.Marshal(msg)
	if err != nil {
		return err
	}

	// Log the full JSON structure to the console
	log.Printf("[RabbitMQ Publish Fanout] Exchange: %s, Event: %s, Message: %s\n", exchangeName, event, string(body))

	err = r.channel.Publish(
		exchangeName, // fanout exchange
		"",           // routing key (empty for fanout)
		false,        // mandatory
		false,        // immediate
		amqp.Publishing{
			ContentType: "application/json",
			Body:        body,
		},
	)
	return err
}

// PublishCanonicalTripEvent publishes one authoritative trip lifecycle fact.
// The event id is derived from the domain fact, not from publish time, so
// republishing the same fact stays deduplicable.
func (r *RabbitMQService) PublishCanonicalTripEvent(event string, trip models.Trip) error {
	envelope, err := buildCanonicalTripEnvelope(event, trip, time.Now().UTC())
	if err != nil {
		return err
	}
	body, err := json.Marshal(envelope)
	if err != nil {
		return err
	}
	return r.Publish(canonicalTripRoutingKey(event), body)
}

func canonicalTripEventType(event string) string {
	return fmt.Sprintf("trip.%s.v1", event)
}

func canonicalTripEventID(tripID int64, eventType, occurredAt string) string {
	sum := sha1.Sum([]byte(fmt.Sprintf("%d|%s|%s", tripID, eventType, occurredAt)))
	return hex.EncodeToString(sum[:])
}

// canonicalTripOccurredAt picks the domain timestamp that identifies the
// fact. No time.Now() is used here: sleep/retry/republish must not change it.
func canonicalTripOccurredAt(trip models.Trip, event string) string {
	switch event {
	case "created":
		return canonicalTimeString(trip.CreatedAt)
	case "started":
		return canonicalEpochString(trip.DepartureTime)
	case "completed":
		if trip.CompletionTime != nil {
			return canonicalEpochString(*trip.CompletionTime)
		}
		return canonicalTimeString(trip.UpdatedAt)
	case "updated", "cancelled", "deleted":
		return canonicalTimeString(trip.UpdatedAt)
	default:
		return canonicalTimeString(trip.UpdatedAt)
	}
}

func canonicalTimeString(value time.Time) string {
	if value.IsZero() {
		return canonicalNoTimestamp
	}
	return value.UTC().Format(time.RFC3339Nano)
}

func canonicalEpochString(epochSeconds int64) string {
	if epochSeconds <= 0 {
		return canonicalNoTimestamp
	}
	return time.Unix(epochSeconds, 0).UTC().Format(time.RFC3339Nano)
}

// DeclareCanonicalExchange declares the shared topic backbone.
func (r *RabbitMQService) DeclareCanonicalExchange() error {
	return r.channel.ExchangeDeclare(
		CanonicalEventsExchange,
		"topic",
		true,  // durable
		false, // auto-delete
		false, // internal
		false, // no-wait
		nil,
	)
}

// DeclareCanonicalQueueBinding declares a durable consumer queue on the
// canonical topic exchange. Failed deliveries are routed to its DLQ.
func (r *RabbitMQService) DeclareCanonicalQueueBinding(queueName, routingKey string) error {
	q, err := r.channel.QueueDeclare(
		queueName,
		true,
		false,
		false,
		false,
		amqp.Table{
			"x-dead-letter-exchange":    "",
			"x-dead-letter-routing-key": queueName + ".dlq",
		},
	)
	if err != nil {
		return fmt.Errorf("failed to declare canonical queue: %w", err)
	}
	if err = r.DeclareCanonicalDLQ(queueName); err != nil {
		return err
	}
	if err = r.channel.QueueBind(q.Name, routingKey, CanonicalEventsExchange, false, nil); err != nil {
		return fmt.Errorf("failed to bind canonical queue: %w", err)
	}
	log.Printf("[Canonical] Bound queue %s to %s with key %s", queueName, CanonicalEventsExchange, routingKey)
	return nil
}

// DeclareCanonicalDLQ declares the durable dead-letter queue for a canonical
// consumer. Existing canonical queues were declared with
// x-dead-letter-exchange "" (the default exchange), so the DLQ is reachable by
// routing key <queue>.dlq. Redeclaring the consumer queue with a different DLX
// would trip a PRECONDITION_FAILED and close the channel, so the default
// exchange is used rather than a separate dlx.
func (r *RabbitMQService) DeclareCanonicalDLQ(queueName string) error {
	if queueName == "" {
		return fmt.Errorf("canonical DLQ requires a queue name")
	}
	if r.channel == nil {
		return fmt.Errorf("RabbitMQ channel is nil")
	}
	dlqName := queueName + canonicalDLQSuffix
	if _, err := r.channel.QueueDeclare(dlqName, true, false, false, false, nil); err != nil {
		return fmt.Errorf("failed to declare canonical DLQ %s: %w", dlqName, err)
	}
	log.Printf("[Canonical] DLQ %s ready via default exchange", dlqName)
	return nil
}

// RemoveLegacyNavigaTripConsumer unbinds and removes the queue that made
// cavgotrips consume its own trip facts after they had been laundered through
// cavgomqt and Naviga. Those derived events caused duplicate completion and
// auto-return trips. Completion now arrives directly from Navigation as a
// canonical navigation.trip.completed.v1 event.
func (r *RabbitMQService) RemoveLegacyNavigaTripConsumer() {
	if err := r.channel.QueueUnbind("cavgotrips.trip-updates", "", "cavgomqt.trip.updates", nil); err != nil {
		log.Printf("[Canonical] Could not unbind legacy cavgotrips.trip-updates queue: %v", err)
	}
	if _, err := r.channel.QueueDelete("cavgotrips.trip-updates", false, false, false); err != nil {
		log.Printf("[Canonical] Could not delete legacy cavgotrips.trip-updates queue: %v", err)
	}
}

// ShouldProcessCanonicalEvent returns false for event ids already handled in
// the dedupe window. Call ForgetCanonicalEvent if processing subsequently
// fails so a redelivery can retry it.
func (r *RabbitMQService) ShouldProcessCanonicalEvent(eventID string) bool {
	if eventID == "" {
		return true
	}
	now := time.Now()
	canonicalEventSeen.Range(func(key, value interface{}) bool {
		if seenAt, ok := value.(time.Time); ok && now.Sub(seenAt) > canonicalEventDedupeWindow {
			canonicalEventSeen.Delete(key)
		}
		return true
	})
	_, loaded := canonicalEventSeen.LoadOrStore(eventID, now)
	return !loaded
}

func (r *RabbitMQService) ForgetCanonicalEvent(eventID string) {
	if eventID != "" {
		canonicalEventSeen.Delete(eventID)
	}
}

// SetProcessedEventRepository installs the Postgres-backed dedupe store.
// Canonical reliable consumers require it; the in-memory helpers above are
// kept only for legacy callers and unit tests.
func (r *RabbitMQService) SetProcessedEventRepository(repo repository.ProcessedEventRepository) {
	r.processedEventRepo = repo
}

func (r *RabbitMQService) requireProcessedEventRepo() (repository.ProcessedEventRepository, error) {
	if r.processedEventRepo == nil {
		return nil, fmt.Errorf("processed event repository is not configured")
	}
	return r.processedEventRepo, nil
}

// ClaimCanonicalEvent atomically claims an event for a consumer. A false
// result means another replica (or an earlier delivery) already owns it.
func (r *RabbitMQService) ClaimCanonicalEvent(consumerName, eventID string) (bool, error) {
	repo, err := r.requireProcessedEventRepo()
	if err != nil {
		return false, err
	}
	return repo.ClaimEvent(consumerName, eventID)
}

// CompleteCanonicalEvent finalizes a successful claim.
func (r *RabbitMQService) CompleteCanonicalEvent(consumerName, eventID string) error {
	repo, err := r.requireProcessedEventRepo()
	if err != nil {
		return err
	}
	return repo.MarkEventProcessed(consumerName, eventID)
}

// ReleaseCanonicalEvent drops a claim so the broker redelivery can retry it.
func (r *RabbitMQService) ReleaseCanonicalEvent(consumerName, eventID string) error {
	repo, err := r.requireProcessedEventRepo()
	if err != nil {
		return err
	}
	return repo.ReleaseEvent(consumerName, eventID)
}

// ReleaseStaleCanonicalClaims clears in-flight claims left by crashed workers.
func (r *RabbitMQService) ReleaseStaleCanonicalClaims(consumerName string, olderThan time.Time) error {
	repo, err := r.requireProcessedEventRepo()
	if err != nil {
		return err
	}
	return repo.ReleaseStaleClaims(consumerName, olderThan)
}

// ProcessCanonicalOnce is the DB-authoritative dedupe path for canonical
// handlers. The claim is inserted before the handler runs and finalized only
// on success; failures release it so a redelivery can retry.
func (r *RabbitMQService) ProcessCanonicalOnce(consumerName, eventID string, handler func() error) (bool, error) {
	if handler == nil {
		return false, fmt.Errorf("canonical handler is nil")
	}
	claimed, err := r.ClaimCanonicalEvent(consumerName, eventID)
	if err != nil {
		return false, err
	}
	if !claimed {
		log.Printf("[Canonical] Duplicate event %s for consumer %s skipped", eventID, consumerName)
		return false, nil
	}

	if err := handler(); err != nil {
		r.releaseClaimOnFailure(consumerName, eventID)
		return false, err
	}
	if err := r.CompleteCanonicalEvent(consumerName, eventID); err != nil {
		r.releaseClaimOnFailure(consumerName, eventID)
		return false, err
	}
	return true, nil
}

func (r *RabbitMQService) releaseClaimOnFailure(consumerName, eventID string) {
	if err := r.ReleaseCanonicalEvent(consumerName, eventID); err != nil {
		log.Printf("[Canonical] Failed to release claim consumer=%s event=%s: %v", consumerName, eventID, err)
	}
}

func (r *RabbitMQService) ListenTripEvents(handler func(models.TripEventMessage)) error {
	msgs, err := r.channel.Consume(
		r.queue.Name,
		"",    // consumer
		true,  // auto-ack
		false, // exclusive
		false, // no-local
		false, // no-wait
		nil,   // args
	)
	if err != nil {
		return err
	}
	go func() {
		for d := range msgs {
			var event models.TripEventMessage
			if err := json.Unmarshal(d.Body, &event); err != nil {
				log.Printf("Failed to unmarshal trip event: %v", err)
				continue
			}
			handler(event)
		}
	}()
	return nil
}

// DeclareFanoutExchange declares a fanout exchange and binds a queue to it
func (r *RabbitMQService) DeclareFanoutExchange(exchangeName, queueName string) error {
	// Declare the fanout exchange
	err := r.channel.ExchangeDeclare(
		exchangeName, // name
		"fanout",     // type
		true,         // durable
		false,        // auto-deleted
		false,        // internal
		false,        // no-wait
		nil,          // arguments
	)
	if err != nil {
		return fmt.Errorf("failed to declare fanout exchange: %w", err)
	}

	// Declare the queue
	q, err := r.channel.QueueDeclare(
		queueName, // name
		true,      // durable
		false,     // delete when unused
		false,     // exclusive
		false,     // no-wait
		nil,       // arguments
	)
	if err != nil {
		return fmt.Errorf("failed to declare queue: %w", err)
	}

	// Bind the queue to the exchange
	err = r.channel.QueueBind(
		q.Name,       // queue name
		"",           // routing key (empty for fanout)
		exchangeName, // exchange
		false,        // no-wait
		nil,          // arguments
	)
	if err != nil {
		return fmt.Errorf("failed to bind queue to exchange: %w", err)
	}

	log.Printf("[RabbitMQ] Successfully declared fanout exchange '%s' and bound queue '%s' to it", exchangeName, queueName)
	return nil
}

// ListenTripSnapshots listens for trip snapshot messages from the booking snapshot fanout exchange
func (r *RabbitMQService) ListenTripSnapshots(queueName string, handler func(models.TripSnapshot)) error {
	log.Printf("[TripSnapshot MQ] Setting up consumer for queue: %s", queueName)

	msgs, err := r.channel.Consume(
		queueName,
		"",    // consumer
		false, // auto-ack (manual ack for reliability)
		false, // exclusive
		false, // no-local
		false, // no-wait
		nil,   // args
	)
	if err != nil {
		log.Printf("[TripSnapshot MQ] ERROR: Failed to start consumer for queue %s: %v", queueName, err)
		return err
	}

	log.Printf("[TripSnapshot MQ] ✅ Consumer started for queue: %s", queueName)
	log.Printf("[TripSnapshot MQ] ⏳ Waiting for snapshot messages on queue: %s", queueName)

	go func() {
		defer func() {
			if r := recover(); r != nil {
				log.Printf("[TripSnapshot MQ] 🚨 PANIC in snapshot consumer goroutine: %v", r)
			}
		}()

		log.Printf("[TripSnapshot MQ] 🎯 Snapshot consumer goroutine started - listening on queue: %s", queueName)
		messageCount := 0

		for d := range msgs {
			messageCount++
			log.Printf("[TripSnapshot MQ] 📨 Message #%d received from queue %s (size: %d bytes)",
				messageCount, queueName, len(d.Body))
			log.Printf("[TripSnapshot MQ] 📋 Raw message content: %s", string(d.Body))

			var snapshot models.TripSnapshot
			if err := json.Unmarshal(d.Body, &snapshot); err != nil {
				log.Printf("[TripSnapshot MQ] ❌ Failed to unmarshal snapshot message: %v", err)
				log.Printf("[TripSnapshot MQ] 🔍 Problematic message: %s", string(d.Body))
				d.Nack(false, false) // Don't requeue malformed messages
				continue
			}

			log.Printf("[TripSnapshot MQ] ✅ Successfully unmarshaled snapshot")
			log.Printf("[TripSnapshot MQ] 📊 Trip: %s | Status: %s | Available Seats: %d | Occupied: %d | Pending: %d",
				snapshot.TripID, snapshot.TripStatus,
				snapshot.Capacity.AvailableSeats,
				snapshot.Capacity.OccupiedSeats,
				snapshot.Capacity.PendingPaymentSeats)
			log.Printf("[TripSnapshot MQ] ⏰ Snapshot timestamp: %s", snapshot.LastUpdated)

			log.Printf("[TripSnapshot MQ] 🔄 Calling handler to process snapshot for trip %s", snapshot.TripID)
			handler(snapshot)
			log.Printf("[TripSnapshot MQ] ✅ Handler completed for snapshot #%d", messageCount)

			d.Ack(false) // Acknowledge successful processing
			log.Printf("[TripSnapshot MQ] 📤 Message #%d acknowledged and removed from queue", messageCount)
		}

		log.Printf("[TripSnapshot MQ] 🛑 Consumer goroutine for queue %s has exited (channel closed)", queueName)
		log.Printf("[TripSnapshot MQ] 📊 Total snapshots processed: %d", messageCount)
	}()

	return nil
}

// ListenMQTTTripEvents listens for trip events from the MQTT service
func (r *RabbitMQService) ListenMQTTTripEvents(queueName string, handler func(models.MQTTTripEventMessage)) error {
	log.Printf("[MQTT Trip MQ] Setting up consumer for queue: %s", queueName)

	// Check if channel is open
	if r.channel == nil {
		return fmt.Errorf("RabbitMQ channel is nil")
	}

	// Check if connection is open
	if r.conn == nil {
		return fmt.Errorf("RabbitMQ connection is nil")
	}

	// First, check if the queue exists
	_, err := r.channel.QueueInspect(queueName)
	if err != nil {
		log.Printf("[MQTT Trip MQ] Queue %s does not exist, trying to declare it: %v", queueName, err)
		// Try to declare the queue if it doesn't exist
		_, err = r.channel.QueueDeclare(
			queueName,
			true,  // durable
			false, // delete when unused
			false, // exclusive
			false, // no-wait
			nil,   // arguments
		)
		if err != nil {
			log.Printf("[MQTT Trip MQ] ERROR: Failed to declare queue %s: %v", queueName, err)
			return err
		}
		log.Printf("[MQTT Trip MQ] ✅ Queue %s declared successfully", queueName)
	} else {
		log.Printf("[MQTT Trip MQ] ✅ Queue %s already exists", queueName)
	}

	msgs, err := r.channel.Consume(
		queueName,
		"",    // consumer
		true,  // auto-ack
		false, // exclusive
		false, // no-local
		false, // no-wait
		nil,   // args
	)
	if err != nil {
		log.Printf("[MQTT Trip MQ] ERROR: Failed to start consumer for queue %s: %v", queueName, err)
		return err
	}
	log.Printf("[MQTT Trip MQ] ✅ Consumer started for queue: %s", queueName)
	go func() {
		defer func() {
			if r := recover(); r != nil {
				log.Printf("[MQTT Trip MQ] PANIC in trip consumer goroutine: %v", r)
			}
		}()
		log.Printf("[MQTT Trip MQ] 🎯 Trip consumer goroutine started and waiting for messages on queue: %s", queueName)
		log.Printf("[MQTT Trip MQ] 📡 Consumer is ready to receive messages...")
		for d := range msgs {
			log.Printf("[MQTT Trip MQ] Raw message received: %s", string(d.Body))

			// First, try to unmarshal as generic JSON to understand the structure
			var genericData map[string]interface{}
			if err := json.Unmarshal(d.Body, &genericData); err != nil {
				log.Printf("[MQTT Trip MQ] ❌ Failed to unmarshal as generic JSON: %v", err)
				log.Printf("[MQTT Trip MQ] Raw message that failed: %s", string(d.Body))
				continue
			}

			log.Printf("[MQTT Trip MQ] Message structure: %+v", genericData)

			// Now try to unmarshal as MQTTTripEventMessage
			var event models.MQTTTripEventMessage
			if err := json.Unmarshal(d.Body, &event); err != nil {
				log.Printf("[MQTT Trip MQ] ❌ Failed to unmarshal trip event: %v", err)
				log.Printf("[MQTT Trip MQ] Expected structure: {event: string, data: Trip}")
				log.Printf("[MQTT Trip MQ] Actual structure keys: %v", getMapKeys(genericData))
				continue
			}

			log.Printf("[MQTT Trip MQ] ✅ Successfully unmarshaled trip event: %s", event.Event)
			handler(event)
		}
		log.Printf("[MQTT Trip MQ] Consumer goroutine for queue %s has exited (channel closed)", queueName)
	}()
	return nil
}

// ListQueues lists all available queues (for debugging)
func (r *RabbitMQService) ListQueues() error {
	log.Printf("[MQTT Trip MQ] 🔍 Listing available queues...")

	// Try to get queue info
	queue, err := r.channel.QueueInspect("trips.publisher.queue")
	if err != nil {
		log.Printf("[MQTT Trip MQ] ❌ Queue 'trips.publisher.queue' not found: %v", err)
	} else {
		log.Printf("[MQTT Trip MQ] ✅ Queue 'trips.publisher.queue' found - Messages: %d, Consumers: %d", queue.Messages, queue.Consumers)
	}

	// Try other possible queue names
	possibleQueues := []string{"trips.queue", "trips.publisher.queue"}
	for _, queueName := range possibleQueues {
		queue, err := r.channel.QueueInspect(queueName)
		if err != nil {
			log.Printf("[MQTT Trip MQ] ❌ Queue '%s' not found: %v", queueName, err)
		} else {
			log.Printf("[MQTT Trip MQ] ✅ Queue '%s' found - Messages: %d, Consumers: %d", queueName, queue.Messages, queue.Consumers)
		}
	}

	return nil
}

func (r *RabbitMQService) Close() {
	if r.publishCh != nil {
		_ = r.publishCh.Close()
	}
	r.channel.Close()
	r.conn.Close()
}

// ListenFanoutQueue consumes JSON messages from a bound queue and unmarshals into dest type via handler
func (r *RabbitMQService) ListenFanoutQueue(queueName string, rawHandler func([]byte)) error {
	msgs, err := r.channel.Consume(
		queueName,
		"",    // consumer
		true,  // auto-ack
		false, // exclusive
		false, // no-local
		false, // no-wait
		nil,   // args
	)
	if err != nil {
		return fmt.Errorf("failed to start consumer for queue %s: %w", queueName, err)
	}

	go func() {
		for d := range msgs {
			rawHandler(d.Body)
		}
		log.Printf("[RabbitMQ] Consumer for queue %s exited", queueName)
	}()
	return nil
}

// CanonicalReliableHandler returns an error when the fact was not applied.
// Only a nil error results in an ACK; everything else is retried or dead-lettered.
type CanonicalReliableHandler func(body []byte) error

type canonicalRetryAction string

const (
	canonicalRetryRequeue canonicalRetryAction = "requeue"
	canonicalRetryDLQ     canonicalRetryAction = "dlq"
)

// ConsumeReliable is the canonical listener's manual-ACK consumer with the
// standard bounded retry policy.
func (r *RabbitMQService) ConsumeReliable(queueName string, handler CanonicalReliableHandler) error {
	return r.ConsumeWithRetry(queueName, CanonicalMaxRetries, handler)
}

// ConsumeWithRetry consumes with manual ACK/NACK. A failed handler is retried
// up to maxRetries times (by republishing with an incremented retry header and
// ACKing the original delivery), then moved to <queue>.dlq with error/stack
// details and ACKed. Existing auto-ack listeners are intentionally untouched.
func (r *RabbitMQService) ConsumeWithRetry(queueName string, maxRetries int, handler CanonicalReliableHandler) error {
	if handler == nil {
		return fmt.Errorf("canonical handler is nil")
	}
	if r.channel == nil {
		return fmt.Errorf("RabbitMQ channel is nil")
	}
	if maxRetries < 0 {
		maxRetries = 0
	}
	if err := r.DeclareCanonicalDLQ(queueName); err != nil {
		return err
	}

	msgs, err := r.channel.Consume(
		queueName,
		"",    // consumer
		false, // auto-ack: never acknowledge before the handler succeeds
		false, // exclusive
		false, // no-local
		false, // no-wait
		nil,   // args
	)
	if err != nil {
		return fmt.Errorf("failed to start reliable consumer for queue %s: %w", queueName, err)
	}

	log.Printf("[Canonical] Reliable consumer started for queue %s (max retries %d)", queueName, maxRetries)
	go func() {
		defer func() {
			if recovered := recover(); recovered != nil {
				log.Printf("[Canonical] Panic in reliable consumer for %s: %v\n%s", queueName, recovered, debug.Stack())
			}
		}()
		for delivery := range msgs {
			r.handleCanonicalDelivery(delivery, queueName, maxRetries, handler)
		}
		log.Printf("[Canonical] Reliable consumer for queue %s exited", queueName)
	}()
	return nil
}

func (r *RabbitMQService) handleCanonicalDelivery(delivery amqp.Delivery, queueName string, maxRetries int, handler CanonicalReliableHandler) {
	handlerErr, stack := runCanonicalHandler(handler, delivery.Body)
	if handlerErr == nil {
		ackCanonicalDelivery(delivery, "handled")
		return
	}

	retryCount := canonicalRetryCountFromHeaders(delivery.Headers)
	action, nextRetry := canonicalRetryDecision(retryCount, maxRetries)
	log.Printf("[Canonical] Handler failed queue=%s message=%s retry=%d/%d action=%s error=%v",
		queueName, delivery.MessageId, nextRetry, maxRetries, action, handlerErr)

	switch action {
	case canonicalRetryRequeue:
		if err := r.republishCanonicalRetry(delivery, queueName, nextRetry); err != nil {
			log.Printf("[Canonical] Retry republish failed for queue=%s retry=%d: %v", queueName, nextRetry, err)
			if nackErr := delivery.Nack(false, true); nackErr != nil {
				log.Printf("[Canonical] Requeue NACK failed for queue=%s: %v", queueName, nackErr)
			}
			return
		}
		ackCanonicalDelivery(delivery, "retry-requeued")
	case canonicalRetryDLQ:
		message := newCanonicalDLQMessage(delivery, queueName, nextRetry, handlerErr, stack, time.Now().UTC())
		if err := r.publishCanonicalDLQ(queueName, delivery, nextRetry, message); err != nil {
			log.Printf("[Canonical] DLQ publish failed for queue=%s: %v", queueName, err)
			// Poison messages must not spin forever if the DLQ is unavailable.
			if nackErr := delivery.Nack(false, false); nackErr != nil {
				log.Printf("[Canonical] DLQ NACK failed for queue=%s: %v", queueName, nackErr)
			}
			return
		}
		log.Printf("[Canonical] Moved message=%s from %s to %s%s after %d retries",
			delivery.MessageId, queueName, queueName, canonicalDLQSuffix, nextRetry-1)
		ackCanonicalDelivery(delivery, "dead-lettered")
	}
}

// runCanonicalHandler converts a panic into an error and captures a stack so
// the DLQ record contains actionable failure information.
func runCanonicalHandler(handler CanonicalReliableHandler, body []byte) (handlerErr error, stack string) {
	defer func() {
		if recovered := recover(); recovered != nil {
			stack = string(debug.Stack())
			handlerErr = fmt.Errorf("canonical handler panic: %v", recovered)
		}
	}()
	handlerErr = handler(body)
	if handlerErr != nil {
		stack = string(debug.Stack())
	}
	return handlerErr, stack
}

func canonicalRetryDecision(currentRetry, maxRetries int) (canonicalRetryAction, int) {
	if currentRetry < 0 {
		currentRetry = 0
	}
	if maxRetries < 0 {
		maxRetries = 0
	}
	next := currentRetry + 1
	if next > maxRetries {
		return canonicalRetryDLQ, next
	}
	return canonicalRetryRequeue, next
}

func canonicalRetryCountFromHeaders(headers amqp.Table) int {
	if headers == nil {
		return 0
	}
	value, ok := headers[CanonicalRetryHeader]
	if !ok {
		return 0
	}
	switch typed := value.(type) {
	case int:
		return typed
	case int32:
		return int(typed)
	case int64:
		return int(typed)
	case uint:
		return int(typed)
	case uint32:
		return int(typed)
	case uint64:
		return int(typed)
	case float64:
		return int(typed)
	case json.Number:
		parsed, err := strconv.Atoi(typed.String())
		if err == nil {
			return parsed
		}
	case string:
		parsed, err := strconv.Atoi(typed)
		if err == nil {
			return parsed
		}
	}
	return 0
}

func cloneCanonicalHeaders(headers amqp.Table) amqp.Table {
	cloned := amqp.Table{}
	for key, value := range headers {
		cloned[key] = value
	}
	return cloned
}

func (r *RabbitMQService) republishCanonicalRetry(delivery amqp.Delivery, queueName string, retryCount int) error {
	headers := cloneCanonicalHeaders(delivery.Headers)
	headers[CanonicalRetryHeader] = int32(retryCount)
	headers["x-canonical-original-exchange"] = delivery.Exchange
	headers["x-canonical-original-routing-key"] = delivery.RoutingKey

	// Republish to this consumer queue only. Using the original topic exchange
	// would also redeliver the retry to every other queue bound to that key.
	return r.channel.Publish(
		"",        // default exchange
		queueName, // routing key == this consumer's queue
		false,
		false,
		amqp.Publishing{
			Headers:         headers,
			ContentType:     delivery.ContentType,
			ContentEncoding: delivery.ContentEncoding,
			Body:            delivery.Body,
			DeliveryMode:    amqp.Persistent,
			MessageId:       delivery.MessageId,
			CorrelationId:   delivery.CorrelationId,
			Timestamp:       delivery.Timestamp,
		},
	)
}

type canonicalDLQMessage struct {
	OriginalPayload string     `json:"original_payload"`
	OriginalHeaders amqp.Table `json:"original_headers,omitempty"`
	Error           string     `json:"error"`
	Stack           string     `json:"stack,omitempty"`
	Queue           string     `json:"queue"`
	RetryCount      int        `json:"retry_count"`
	FailedAt        string     `json:"failed_at"`
}

func newCanonicalDLQMessage(delivery amqp.Delivery, queueName string, retryCount int, handlerErr error, stack string, failedAt time.Time) canonicalDLQMessage {
	errorText := ""
	if handlerErr != nil {
		errorText = handlerErr.Error()
	}
	return canonicalDLQMessage{
		OriginalPayload: string(delivery.Body),
		OriginalHeaders: cloneCanonicalHeaders(delivery.Headers),
		Error:           errorText,
		Stack:           stack,
		Queue:           queueName,
		RetryCount:      retryCount,
		FailedAt:        failedAt.UTC().Format(time.RFC3339Nano),
	}
}

func (r *RabbitMQService) publishCanonicalDLQ(queueName string, delivery amqp.Delivery, retryCount int, message canonicalDLQMessage) error {
	body, err := json.Marshal(message)
	if err != nil {
		return fmt.Errorf("failed to marshal canonical DLQ message: %w", err)
	}
	headers := cloneCanonicalHeaders(delivery.Headers)
	headers[CanonicalRetryHeader] = int32(retryCount)
	headers["x-canonical-error"] = message.Error
	headers["x-canonical-failed-at"] = message.FailedAt

	dlqName := queueName + canonicalDLQSuffix
	return r.channel.Publish(
		"",      // default exchange, matching the queue's x-dead-letter-exchange
		dlqName, // routing key == declared DLQ queue name
		false,
		false,
		amqp.Publishing{
			Headers:      headers,
			ContentType:  "application/json",
			Body:         body,
			DeliveryMode: amqp.Persistent,
		},
	)
}

func ackCanonicalDelivery(delivery amqp.Delivery, action string) {
	if err := delivery.Ack(false); err != nil {
		log.Printf("[Canonical] ACK failed after %s for message=%s: %v", action, delivery.MessageId, err)
	}
}
