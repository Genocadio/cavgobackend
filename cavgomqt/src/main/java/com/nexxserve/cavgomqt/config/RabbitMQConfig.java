package com.nexxserve.cavgomqt.config;

import com.nexxserve.cavgomqt.outbox.OutboxPublisher;
import com.nexxserve.cavgomqt.outbox.RabbitOutboxPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableRabbit
public class RabbitMQConfig {
    private static final Logger logger = LoggerFactory.getLogger(RabbitMQConfig.class);

    public static final String BOOKINGS_QUEUE = "bookings.queue";
    public static final String TRIPS_QUEUE = "tripservicesend";
    // Trip Service fanout exchange we must subscribe to
    public static final String TRIP_SERVICE_TRIPS_UPDATES_EXCHANGE = "tripservice.trips.updates";
    public static final String BOOKINGS_BUNDLE_QUEUE = "bookingbundles.queue";
    public static final String BOOKINGS_BUNDLE_REPLY_QUEUE = "bookingbundles.reply.queue";
    // Only the fanout exchange is declared here. The real consuming queue
    // "vehicle.location.updates.queue" belongs to cavgomain; the legacy queue
    // "vehicle.location.updates" had no consumer and accumulated messages.
    public static final String VEHICLE_LOCATION_UPDATES_EXCHANGE = "vehicle.location.updates.fanout";
    public static final String VEHICLE_SETTINGS_QUEUE = "vehicle.settings.queue";
    public static final String VEHICLE_SETTINGS_EXCHANGE = "vehicle.settings.exchange";
    // Navigation API fanout exchange for completed trips
    public static final String NAVIGATION_TRIP_UPDATE_EXCHANGE = "navigation.trip.update";
    public static final String NAVIGATION_TRIP_UPDATE_QUEUE = "navigation.trip.update.queue";
    public static final String CAVGOMQT_LOCATION_UPDATES_EXCHANGE = "cavgomqt.location.updates";
    public static final String CAVGOMQT_TRIP_UPDATES_EXCHANGE = "cavgomqt.trip.updates";
    public static final String CAVGOMQT_DRIVER_EVENTS_QUEUE = "cavgomqt.driver-state.driver.events.queue";
    public static final String CAVGOMQT_VEHICLE_EVENTS_QUEUE = "cavgomqt.driver-state.vehicle.events.queue";

    /** Canonical domain-event backbone. Routing keys are versioned by domain. */
    public static final String CANONICAL_EVENTS_EXCHANGE = "cavgo.events";

    @Bean
    public TopicExchange canonicalEventsExchange() {
        logger.info("Declaring canonical domain events exchange: {}", CANONICAL_EVENTS_EXCHANGE);
        return new TopicExchange(CANONICAL_EVENTS_EXCHANGE, true, false);
    }

    @Bean
    public FanoutExchange cavgomqtLocationUpdatesExchange() {
        logger.info("Declaring CavgoMQT Location Updates fanout exchange: {}", CAVGOMQT_LOCATION_UPDATES_EXCHANGE);
        return new FanoutExchange(CAVGOMQT_LOCATION_UPDATES_EXCHANGE, true, false);
    }

    @Bean
    public FanoutExchange cavgomqtTripUpdatesExchange() {
        logger.info("Declaring CavgoMQT Trip Updates fanout exchange: {}", CAVGOMQT_TRIP_UPDATES_EXCHANGE);
        return new FanoutExchange(CAVGOMQT_TRIP_UPDATES_EXCHANGE, true, false);
    }

    @Bean
    public FanoutExchange bookingsFanoutExchange() {
        return new FanoutExchange("bookings.fanout");
    }

    @Bean
    public Binding bookingsQueueBinding(Queue bookingsQueue, FanoutExchange bookingsFanoutExchange) {
        return BindingBuilder.bind(bookingsQueue).to(bookingsFanoutExchange);
    }

    @Bean
    public Queue bookingsQueue() {
        return QueueBuilder.durable(BOOKINGS_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", BOOKINGS_QUEUE + ".dlq")
                .build();
    }

    @Bean
    public Queue tripsQueue() {
        return QueueBuilder.durable(TRIPS_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", TRIPS_QUEUE + ".dlq")
                .build();
    }

    // Removed trips.publisher.queue: no producer or consumer referenced it.
    // Trip lifecycle now travels on the canonical `cavgo.events` exchange.

    @Bean
    public Queue bookingsDeadLetterQueue() {
        return QueueBuilder.durable(BOOKINGS_QUEUE + ".dlq").build();
    }

    @Bean
    public Queue tripsDeadLetterQueue() {
        return QueueBuilder.durable(TRIPS_QUEUE + ".dlq").build();
    }

    @Bean
    public Queue bookingsBundleQueue() {
        return QueueBuilder.durable(BOOKINGS_BUNDLE_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", BOOKINGS_BUNDLE_QUEUE + ".dlq")
                .build();
    }

    @Bean
    public Queue bookingsBundleDeadLetterQueue() {
        return QueueBuilder.durable(BOOKINGS_BUNDLE_QUEUE + ".dlq").build();
    }

    @Bean
    public Queue bookingsBundleReplyQueue() {
        return QueueBuilder.durable(BOOKINGS_BUNDLE_REPLY_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", BOOKINGS_BUNDLE_REPLY_QUEUE + ".dlq")
                .build();
    }

    @Bean
    public Queue bookingsBundleReplyDeadLetterQueue() {
        return QueueBuilder.durable(BOOKINGS_BUNDLE_REPLY_QUEUE + ".dlq").build();
    }

    @Bean
    public FanoutExchange vehicleLocationUpdatesFanoutExchange() {
        return new FanoutExchange(VEHICLE_LOCATION_UPDATES_EXCHANGE);
    }

    // Removed local trips fanout (trips.fanout) as it's no longer used

    /**
     * Bind our local trips queue to the Trip Service fanout exchange so we receive
     * created/cancelled trip events from the Trip Service.
     */
    @Bean
    public FanoutExchange tripServiceTripsUpdatesExchange() {
        logger.info("Declaring Trip Service fanout exchange: {}", TRIP_SERVICE_TRIPS_UPDATES_EXCHANGE);
        return new FanoutExchange(TRIP_SERVICE_TRIPS_UPDATES_EXCHANGE, true, false);
    }

    @Bean
    public Binding tripServiceTripsUpdatesBinding(Queue tripsQueue, FanoutExchange tripServiceTripsUpdatesExchange) {
        Binding binding = BindingBuilder.bind(tripsQueue).to(tripServiceTripsUpdatesExchange);
        logger.info("Binding queue '{}' to exchange '{}' (fanout)", TRIPS_QUEUE, TRIP_SERVICE_TRIPS_UPDATES_EXCHANGE);
        return binding;
    }

    /**
     * Navigation API fanout exchange for completed trip events.
     * This exchange is published to by the Navigation API when trips complete.
     */
    @Bean
    public FanoutExchange navigationTripUpdateExchange() {
        logger.info("Declaring Navigation API fanout exchange: {}", NAVIGATION_TRIP_UPDATE_EXCHANGE);
        return new FanoutExchange(NAVIGATION_TRIP_UPDATE_EXCHANGE, true, false);
    }

    @Bean
    public Queue navigationTripUpdateQueue() {
        return QueueBuilder.durable(NAVIGATION_TRIP_UPDATE_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", NAVIGATION_TRIP_UPDATE_QUEUE + ".dlq")
                .build();
    }

    @Bean
    public Queue navigationTripUpdateDeadLetterQueue() {
        return QueueBuilder.durable(NAVIGATION_TRIP_UPDATE_QUEUE + ".dlq").build();
    }

    @Bean
    public Binding navigationTripUpdateBinding(Queue navigationTripUpdateQueue, FanoutExchange navigationTripUpdateExchange) {
        Binding binding = BindingBuilder.bind(navigationTripUpdateQueue).to(navigationTripUpdateExchange);
        logger.info("Binding queue '{}' to exchange '{}' (fanout)", NAVIGATION_TRIP_UPDATE_QUEUE, NAVIGATION_TRIP_UPDATE_EXCHANGE);
        return binding;
    }

    @Bean
    public TopicExchange vehicleSettingsExchange() {
        return new TopicExchange(VEHICLE_SETTINGS_EXCHANGE);
    }

    @Bean
    public Queue vehicleSettingsQueue() {
        return QueueBuilder.durable(VEHICLE_SETTINGS_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", VEHICLE_SETTINGS_QUEUE + ".dlq")
                .build();
    }

    @Bean
    public Queue vehicleSettingsDeadLetterQueue() {
        return QueueBuilder.durable(VEHICLE_SETTINGS_QUEUE + ".dlq").build();
    }

    @Bean
    public Binding vehicleSettingsBinding(Queue vehicleSettingsQueue, TopicExchange vehicleSettingsExchange) {
        // Bind with wildcard to receive settings for all vehicles
        return BindingBuilder.bind(vehicleSettingsQueue)
                .to(vehicleSettingsExchange)
                .with("vehicle.settings.*");
    }

    // Dedicated queues for driver-state triggers. Fanout exchanges deliver a
    // copy to each bound queue, so adminaggregate keeps its own messages.
    @Bean
    public FanoutExchange driverStateDriverEventsExchange() {
        return new FanoutExchange("driver.events", true, false);
    }

    @Bean
    public FanoutExchange driverStateVehicleEventsExchange() {
        return new FanoutExchange("vehicle.events", true, false);
    }

    @Bean
    public Queue driverStateDriverEventsQueue() {
        return QueueBuilder.durable(CAVGOMQT_DRIVER_EVENTS_QUEUE).build();
    }

    @Bean
    public Queue driverStateVehicleEventsQueue() {
        return QueueBuilder.durable(CAVGOMQT_VEHICLE_EVENTS_QUEUE).build();
    }

    @Bean
    public Binding driverStateDriverEventsBinding(Queue driverStateDriverEventsQueue,
                                                   FanoutExchange driverStateDriverEventsExchange) {
        return BindingBuilder.bind(driverStateDriverEventsQueue).to(driverStateDriverEventsExchange);
    }

    @Bean
    public Binding driverStateVehicleEventsBinding(Queue driverStateVehicleEventsQueue,
                                                    FanoutExchange driverStateVehicleEventsExchange) {
        return BindingBuilder.bind(driverStateVehicleEventsQueue).to(driverStateVehicleEventsExchange);
    }

    @Bean
    public MessageConverter jsonMessageConverter() {
        Jackson2JsonMessageConverter converter = new Jackson2JsonMessageConverter();
        // Infer type from method signature instead of relying on __TypeId__ header
        // This matches the publisher configuration in cavgomain service
        converter.setAlwaysConvertToInferredType(true);
        return converter;
    }

    @Bean
    public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory,
            MessageConverter jsonMessageConverter) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(jsonMessageConverter);
        return template;
    }

    /**
     * Dedicated template for the relay: mandatory routing and confirm/return
     * callbacks are isolated from ordinary ingress/egress publishers.
     */
    @Bean
    public RabbitTemplate outboxRabbitTemplate(ConnectionFactory connectionFactory,
            MessageConverter jsonMessageConverter) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(jsonMessageConverter);
        template.setMandatory(true);
        return template;
    }

    @Bean
    public OutboxPublisher outboxPublisher(
            @Qualifier("outboxRabbitTemplate") RabbitTemplate outboxRabbitTemplate) {
        return new RabbitOutboxPublisher(outboxRabbitTemplate);
    }

    @Bean
    public SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            ConnectionFactory connectionFactory) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setMessageConverter(jsonMessageConverter());
        factory.setConcurrentConsumers(3);
        factory.setMaxConcurrentConsumers(10);
        factory.setPrefetchCount(5);
        return factory;
    }
}