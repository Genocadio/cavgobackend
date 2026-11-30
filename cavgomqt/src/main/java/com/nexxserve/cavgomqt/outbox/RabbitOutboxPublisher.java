package com.nexxserve.cavgomqt.outbox;

import com.nexxserve.cavgomqt.entity.OutboxEventEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Rabbit implementation with mandatory routing, persistent delivery and confirms. */
public class RabbitOutboxPublisher implements OutboxPublisher {

    private static final Logger logger = LoggerFactory.getLogger(RabbitOutboxPublisher.class);

    private final RabbitTemplate rabbitTemplate;
    private final Map<String, CompletableFuture<Result>> pending = new ConcurrentHashMap<>();
    private final Map<String, String> messageKeyToRowId = new ConcurrentHashMap<>();
    private final Set<String> returnedRowIds = ConcurrentHashMap.newKeySet();

    private long confirmTimeoutMs = 5_000L;

    public RabbitOutboxPublisher(RabbitTemplate rabbitTemplate) {
        this.rabbitTemplate = rabbitTemplate;
        this.rabbitTemplate.setMandatory(true);
        this.rabbitTemplate.setConfirmCallback(this::confirm);
        this.rabbitTemplate.setReturnsCallback(this::returned);
    }

    public void setConfirmTimeoutMs(long confirmTimeoutMs) {
        this.confirmTimeoutMs = confirmTimeoutMs;
    }

    @Override
    public Result send(OutboxEventEntity row) {
        if (row == null || row.getId() == null) {
            return Result.ERROR;
        }

        String rowId = String.valueOf(row.getId());
        String eventId = row.getEventId();
        CompletableFuture<Result> outcome = new CompletableFuture<>();
        pending.put(rowId, outcome);
        returnedRowIds.remove(rowId);
        String messageKey = messageKey(eventId, row.getDestinationExchange(), row.getRoutingKey());
        if (messageKey != null) {
            messageKeyToRowId.put(messageKey, rowId);
        }

        try {
            MessageProperties properties = new MessageProperties();
            properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            if (eventId != null) {
                properties.setMessageId(eventId);
                properties.setCorrelationId(eventId);
            }

            Message message = new Message(row.getPayloadJson().getBytes(StandardCharsets.UTF_8), properties);
            rabbitTemplate.send(row.getDestinationExchange(), row.getRoutingKey(), message,
                    new CorrelationData(rowId));

            Result result = outcome.get(confirmTimeoutMs, TimeUnit.MILLISECONDS);
            if (result == Result.ACK && returnedRowIds.contains(rowId)) {
                return Result.RETURNED;
            }
            return result;
        } catch (TimeoutException e) {
            logger.warn("Outbox row {} timed out waiting for broker confirm", rowId);
            return Result.ERROR;
        } catch (Exception e) {
            logger.warn("Outbox row {} publish failed: {}", rowId, e.getMessage());
            return Result.ERROR;
        } finally {
            pending.remove(rowId);
            returnedRowIds.remove(rowId);
            if (messageKey != null) {
                messageKeyToRowId.remove(messageKey);
            }
        }
    }

    /** Confirm callback; correlated by outbox row id via CorrelationData. */
    public void confirm(CorrelationData correlationData, boolean ack, String cause) {
        if (correlationData == null || correlationData.getId() == null) {
            return;
        }
        CompletableFuture<Result> outcome = pending.get(correlationData.getId());
        if (outcome == null) {
            return;
        }
        outcome.complete(ack ? Result.ACK : Result.NACK);
        if (!ack) {
            logger.warn("Outbox row {} NACKED: {}", correlationData.getId(), cause);
        }
    }

    /** Return callback; mandatory routing maps this to RETURNED, not ACK. */
    public void returned(ReturnedMessage returned) {
        if (returned == null || returned.getMessage() == null) {
            return;
        }
        MessageProperties properties = returned.getMessage().getMessageProperties();
        String canonicalEventId = properties.getCorrelationId();
        if (canonicalEventId == null) {
            canonicalEventId = properties.getMessageId();
        }
        String messageKey = messageKey(canonicalEventId, returned.getExchange(), returned.getRoutingKey());
        String rowId = messageKey == null ? null : messageKeyToRowId.get(messageKey);
        if (rowId == null) {
            return;
        }
        returnedRowIds.add(rowId);
        CompletableFuture<Result> outcome = pending.get(rowId);
        if (outcome != null) {
            outcome.complete(Result.RETURNED);
        }
    }

    private static String messageKey(String eventId, String exchange, String routingKey) {
        if (eventId == null) {
            return null;
        }
        return eventId + "|" + exchange + "|" + (routingKey == null ? "" : routingKey);
    }
}
