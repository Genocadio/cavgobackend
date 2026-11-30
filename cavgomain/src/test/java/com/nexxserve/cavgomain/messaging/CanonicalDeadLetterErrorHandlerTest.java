package com.nexxserve.cavgomain.messaging;

import com.nexxserve.cavgomain.config.RabbitMQConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.support.ListenerExecutionFailedException;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class CanonicalDeadLetterErrorHandlerTest {

    @Mock
    private RabbitTemplate rabbitTemplate;

    private CanonicalDeadLetterErrorHandler handler;

    @BeforeEach
    void setUp() {
        handler = new CanonicalDeadLetterErrorHandler(rabbitTemplate);
    }

    @Test
    void publishesInvalidEnvelopeToDlqAndRejectsWithoutRequeue() {
        Message message = new Message("{}".getBytes(StandardCharsets.UTF_8), new MessageProperties());
        ListenerExecutionFailedException failure = new ListenerExecutionFailedException(
                "listener failed",
                new CanonicalEventValidationException(List.of("event_id is required")),
                message);

        assertThrows(AmqpRejectAndDontRequeueException.class, () -> handler.handleError(failure));
        verify(rabbitTemplate).send(eq(RabbitMQConfig.DEAD_LETTER_EXCHANGE), eq(""),
                any(Message.class), any());
    }

    @Test
    void transientFailuresKeepDefaultRequeueBehaviour() {
        ListenerExecutionFailedException failure = new ListenerExecutionFailedException(
                "listener failed", new IllegalStateException("db down"));

        assertDoesNotThrow(() -> handler.handleError(failure));
        verify(rabbitTemplate, org.mockito.Mockito.never()).send(any(), any(), any(), any());
    }

    @Test
    void recognisesSchemaFailuresInTheCauseChain() {
        RuntimeException wrapped = new RuntimeException(new CanonicalEventValidationException(List.of("bad")));
        org.junit.jupiter.api.Assertions.assertTrue(CanonicalDeadLetterErrorHandler.isSchemaFailure(wrapped));
        org.junit.jupiter.api.Assertions.assertFalse(
                CanonicalDeadLetterErrorHandler.isSchemaFailure(new IllegalStateException("db down")));
    }
}
