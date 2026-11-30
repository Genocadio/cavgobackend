package com.gocavgo.Navigation.config;

import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

@Configuration
public class RabbitConfig {
    public static final String TRIP_UPDATE_EXCHANGE = "navigation.trip.update";
    public static final String CANONICAL_EVENTS_EXCHANGE = "cavgo.events";
    public static final String CANONICAL_NAVIGATION_COMPLETED_ROUTING_KEY =
            "cavgo.navigation.v1.trip.completed";

    @Bean
    public FanoutExchange tripUpdateExchange() {
        return new FanoutExchange(TRIP_UPDATE_EXCHANGE, true, false);
    }

    @Bean
    public TopicExchange canonicalEventsExchange() {
        return new TopicExchange(CANONICAL_EVENTS_EXCHANGE, true, false);
    }

    @Bean
    public Jackson2JsonMessageConverter jackson2JsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    @Bean
    @Primary
    public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory,
                                         Jackson2JsonMessageConverter messageConverter) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(messageConverter);
        return template;
    }

    /** Dedicated template: confirm/return handling for outbox rows only. */
    @Bean
    public RabbitTemplate relayRabbitTemplate(ConnectionFactory connectionFactory,
                                              Jackson2JsonMessageConverter messageConverter) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(messageConverter);
        template.setMandatory(true);
        return template;
    }
}
