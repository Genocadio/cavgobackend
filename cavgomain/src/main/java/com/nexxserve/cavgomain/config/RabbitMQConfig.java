package com.nexxserve.cavgomain.config;

import com.nexxserve.cavgomain.messaging.CanonicalDeadLetterErrorHandler;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableRabbit
public class RabbitMQConfig {

    // Exchange names
    public static final String VEHICLE_LOCATION_EXCHANGE = "vehicle.location.updates.fanout";
    public static final String VEHICLE_LOCATION_QUEUE = "vehicle.location.updates.queue";

    /** Canonical event backbone; routing keys are versioned by domain. */
    public static final String CANONICAL_EVENTS_EXCHANGE = "cavgo.events";
    public static final String CANONICAL_LOCATION_QUEUE = "cavgomain.canonical.location.queue";
    public static final String CANONICAL_LOCATION_ROUTING_KEY = "cavgo.location.v1.vehicle.#";

    /** Invalid canonical deliveries are preserved here, not requeued forever. */
    public static final String DEAD_LETTER_EXCHANGE = "cavgo.events.dlx";
    public static final String DEAD_LETTER_QUEUE = "cavgo.events.dlq";

    // Exchange for settings
    public static final String VEHICLE_SETTINGS_EXCHANGE = "vehicle.settings.exchange";
    public static final String VEHICLE_SETTINGS_ROUTING_KEY_PREFIX = "vehicle.settings.";

    // Exchanges published to downstream consumers (adminaggregate)
    public static final String VEHICLE_EVENTS_EXCHANGE = "vehicle.events";
    public static final String DRIVER_EVENTS_EXCHANGE = "driver.events";

    // Bean for vehicle location fanout exchange
    @Bean
    public FanoutExchange vehicleLocationExchange() {
        return new FanoutExchange(VEHICLE_LOCATION_EXCHANGE, true, false);
    }

    // Bean for queue bound to vehicle location exchange
    @Bean
    public Queue vehicleLocationQueue() {
        return new Queue(VEHICLE_LOCATION_QUEUE, true);
    }

    // Bind queue to fanout exchange
    @Bean
    public Binding vehicleLocationBinding() {
        return BindingBuilder.bind(vehicleLocationQueue())
                .to(vehicleLocationExchange());
    }

    @Bean
    public TopicExchange canonicalEventsExchange() {
        return new TopicExchange(CANONICAL_EVENTS_EXCHANGE, true, false);
    }

    @Bean
    public Queue canonicalLocationQueue() {
        return new Queue(CANONICAL_LOCATION_QUEUE, true);
    }

    @Bean
    public Binding canonicalLocationBinding() {
        return BindingBuilder.bind(canonicalLocationQueue())
                .to(canonicalEventsExchange())
                .with(CANONICAL_LOCATION_ROUTING_KEY);
    }

    // Reuses the same DLX/DLQ topology as adminaggregate. No x-dead-letter
    // arguments are added to existing queues; the error handler publishes the
    // rejected payload explicitly, which works with already-declared queues.
    @Bean
    public FanoutExchange deadLetterExchange() {
        return new FanoutExchange(DEAD_LETTER_EXCHANGE, true, false);
    }

    @Bean
    public Queue deadLetterQueue() {
        return new Queue(DEAD_LETTER_QUEUE, true);
    }

    @Bean
    public Binding deadLetterBinding() {
        return BindingBuilder.bind(deadLetterQueue()).to(deadLetterExchange());
    }

    // Bean for settings exchange (topic exchange for flexible routing)
    @Bean
    public TopicExchange vehicleSettingsExchange() {
        return new TopicExchange(VEHICLE_SETTINGS_EXCHANGE);
    }

    // Durable fanout exchanges for vehicle/driver events (consumed by adminaggregate)
    @Bean
    public FanoutExchange vehicleEventsExchange() {
        return new FanoutExchange(VEHICLE_EVENTS_EXCHANGE, true, false);
    }

    @Bean
    public FanoutExchange driverEventsExchange() {
        return new FanoutExchange(DRIVER_EVENTS_EXCHANGE, true, false);
    }

    // Message converter for JSON
    @Bean
    public MessageConverter jsonMessageConverter() {
        Jackson2JsonMessageConverter converter = new Jackson2JsonMessageConverter();
        // Don't use __TypeId__ header - infer type from method signature instead
        converter.setAlwaysConvertToInferredType(true);
        return converter;
    }

    // RabbitTemplate with JSON converter
    @Bean
    public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(jsonMessageConverter());
        return template;
    }

    // Listener container factory with JSON converter
    @Bean
    public CanonicalDeadLetterErrorHandler canonicalDeadLetterErrorHandler(RabbitTemplate rabbitTemplate) {
        return new CanonicalDeadLetterErrorHandler(rabbitTemplate);
    }

    @Bean
    public SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            ConnectionFactory connectionFactory,
            CanonicalDeadLetterErrorHandler errorHandler) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setErrorHandler(errorHandler);
        factory.setMessageConverter(jsonMessageConverter());
        factory.setConcurrentConsumers(3);
        factory.setMaxConcurrentConsumers(10);
        factory.setPrefetchCount(5);
        return factory;
    }
}

