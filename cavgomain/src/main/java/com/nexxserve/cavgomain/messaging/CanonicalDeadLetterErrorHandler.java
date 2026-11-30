package com.nexxserve.cavgomain.messaging;

import com.nexxserve.cavgomain.config.RabbitMQConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.ConditionalRejectingErrorHandler;
import org.springframework.amqp.rabbit.listener.FatalExceptionStrategy;
import org.springframework.amqp.rabbit.support.ListenerExecutionFailedException;

import java.time.Instant;
import java.util.Map;

/**
 * Rejects invalid canonical deliveries instead of requeueing them forever and
 * publishes a copy to the shared cavgo.events.dlx (same DLQ as adminaggregate).
 *
 * <p>Only schema/conversion failures are treated as fatal. Transient failures
 * keep the default requeue behaviour so a database outage does not discard data.
 */
@Slf4j
public class CanonicalDeadLetterErrorHandler extends ConditionalRejectingErrorHandler {

    private final RabbitTemplate rabbitTemplate;

    public CanonicalDeadLetterErrorHandler(RabbitTemplate rabbitTemplate) {
        super(new SchemaAwareFatalExceptionStrategy());
        this.rabbitTemplate = rabbitTemplate;
    }

    @Override
    public void handleError(Throwable throwable) {
        if (isSchemaFailure(throwable)) {
            Message failedMessage = failedMessage(throwable);
            if (failedMessage != null) {
                try {
                    publishToDeadLetterQueue(failedMessage, throwable);
                } catch (RuntimeException dlqError) {
                    log.error("Failed to publish rejected message to {}", RabbitMQConfig.DEAD_LETTER_QUEUE, dlqError);
                }
            }
        }
        // The custom fatal strategy makes super throw AmqpRejectAndDontRequeueException,
        // so the broker nacks without an endless redelivery loop.
        super.handleError(throwable);
    }

    static boolean isSchemaFailure(Throwable throwable) {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause()) {
            if (cause instanceof CanonicalEventValidationException
                    || "MessageConversionException".equals(cause.getClass().getSimpleName())) {
                return true;
            }
        }
        return false;
    }

    private static Message failedMessage(Throwable throwable) {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause()) {
            if (cause instanceof ListenerExecutionFailedException listenerFailure
                    && listenerFailure.getFailedMessage() != null) {
                return listenerFailure.getFailedMessage();
            }
        }
        return null;
    }

    private static class SchemaAwareFatalExceptionStrategy implements FatalExceptionStrategy {

        private final DefaultExceptionStrategy delegate = new DefaultExceptionStrategy();

        @Override
        public boolean isFatal(Throwable throwable) {
            return isSchemaFailure(throwable) || delegate.isFatal(throwable);
        }
    }

    private void publishToDeadLetterQueue(Message message, Throwable failure) {
        MessageProperties original = message.getMessageProperties();
        MessageProperties properties = new MessageProperties();
        properties.setContentType(original.getContentType());
        properties.setContentEncoding(original.getContentEncoding());
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        if (original.getHeaders() != null) {
            for (Map.Entry<String, Object> header : original.getHeaders().entrySet()) {
                properties.setHeader(header.getKey(), header.getValue());
            }
        }
        properties.setHeader("x-original-queue", RabbitMQConfig.CANONICAL_LOCATION_QUEUE);
        if (original.getReceivedExchange() != null) {
            properties.setHeader("x-original-exchange", original.getReceivedExchange());
        }
        if (original.getReceivedRoutingKey() != null) {
            properties.setHeader("x-original-routing-key", original.getReceivedRoutingKey());
        }
        properties.setHeader("x-failure-reason", failure.getClass().getSimpleName());
        properties.setHeader("x-failed-at", Instant.now().toString());

        // send() bypasses the JSON converter: the rejection keeps the original bytes.
        rabbitTemplate.send(RabbitMQConfig.DEAD_LETTER_EXCHANGE, "",
                new Message(message.getBody(), properties), (CorrelationData) null);
        log.warn("Rejected invalid canonical message to {}: {}",
                RabbitMQConfig.DEAD_LETTER_QUEUE, failure.getMessage());
    }
}
