package com.gocavgo.Navigation.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gocavgo.Navigation.model.OutboxEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

@Component
@Slf4j
public class RabbitOutboxPublisher implements OutboxPublisher {

    private final RabbitTemplate relayRabbitTemplate;
    private final ObjectMapper objectMapper;
    private final long confirmTimeoutMs;
    private final Map<String, PendingConfirm> pending = new ConcurrentHashMap<>();

    public RabbitOutboxPublisher(
            @Qualifier("relayRabbitTemplate") RabbitTemplate relayRabbitTemplate,
            ObjectMapper objectMapper,
            @Value("${navigation.outbox.confirm-timeout-ms:5000}") long confirmTimeoutMs) {
        this.relayRabbitTemplate = relayRabbitTemplate;
        this.objectMapper = objectMapper;
        this.confirmTimeoutMs = confirmTimeoutMs;

        relayRabbitTemplate.setMandatory(true);
        relayRabbitTemplate.setConfirmCallback((correlationData, ack, cause) -> {
            String eventId = correlationData == null ? null : correlationData.getId();
            PendingConfirm confirm = eventId == null ? null : pending.get(eventId);
            if (confirm == null) {
                return;
            }
            confirm.result.compareAndSet(null, ack ? Result.ACK : Result.NACK);
            confirm.latch.countDown();
        });
        relayRabbitTemplate.setReturnsCallback(returned -> {
            String eventId = returned.getMessage().getMessageProperties().getMessageId();
            PendingConfirm confirm = eventId == null ? null : pending.get(eventId);
            if (confirm == null) {
                return;
            }
            confirm.result.compareAndSet(null, Result.RETURNED);
            confirm.latch.countDown();
        });
    }

    @Override
    public Result publish(OutboxEvent event) {
        Object payload;
        try {
            payload = objectMapper.readValue(event.getPayload(), Object.class);
        } catch (Exception ex) {
            log.error("Cannot deserialize outbox payload for eventId {}", event.getEventId(), ex);
            return Result.ERROR;
        }

        PendingConfirm confirm = new PendingConfirm();
        pending.put(event.getEventId(), confirm);
        try {
            relayRabbitTemplate.convertAndSend(event.getExchange(), event.getRoutingKey(), payload,
                    message -> {
                        message.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
                        message.getMessageProperties().setMessageId(event.getEventId());
                        return message;
                    },
                    new CorrelationData(event.getEventId()));

            if (!confirm.latch.await(confirmTimeoutMs, TimeUnit.MILLISECONDS)) {
                log.warn("Timed out waiting for broker confirm for outbox eventId {}", event.getEventId());
                return Result.ERROR;
            }
            Result result = confirm.result.get();
            return result == null ? Result.ERROR : result;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Result.ERROR;
        } catch (Exception ex) {
            log.error("Failed to publish outbox eventId {}", event.getEventId(), ex);
            return Result.ERROR;
        } finally {
            pending.remove(event.getEventId());
        }
    }

    private static final class PendingConfirm {
        private final CountDownLatch latch = new CountDownLatch(1);
        private final AtomicReference<Result> result = new AtomicReference<>();
    }
}
