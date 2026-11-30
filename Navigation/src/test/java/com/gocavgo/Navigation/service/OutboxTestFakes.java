package com.gocavgo.Navigation.service;

import com.gocavgo.Navigation.model.OutboxEvent;
import com.gocavgo.Navigation.model.Trip;
import com.gocavgo.Navigation.model.enums.OutboxStatus;
import com.gocavgo.Navigation.store.OutboxEventRepository;
import com.gocavgo.Navigation.store.TripRepository;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Optional;

/** Hand-rolled fakes: no Mockito, no Spring context, no database. */
final class OutboxTestFakes {
    private OutboxTestFakes() {
    }

    record Send(String exchange, String routingKey, Object payload, Message message) {
    }

    static final class RecordingRabbitTemplate extends RabbitTemplate {
        final List<Send> sends = new ArrayList<>();

        List<Send> canonicalSends() {
            return sends.stream()
                    .filter(send -> "cavgo.events".equals(send.exchange()))
                    .toList();
        }

        @Override
        public void convertAndSend(String exchange, String routingKey, Object object) {
            sends.add(new Send(exchange, routingKey, object, null));
        }

        @Override
        public void convertAndSend(String exchange, String routingKey, Object object,
                MessagePostProcessor messagePostProcessor) {
            Message message = new Message("{}".getBytes(StandardCharsets.UTF_8));
            messagePostProcessor.postProcessMessage(message);
            sends.add(new Send(exchange, routingKey, object, message));
        }
    }

    static final class OutboxRepositoryFake {
        final List<OutboxEvent> rows = new ArrayList<>();
        RuntimeException saveFailure;

        OutboxEventRepository proxy() {
            return (OutboxEventRepository) Proxy.newProxyInstance(
                    OutboxEventRepository.class.getClassLoader(),
                    new Class<?>[] { OutboxEventRepository.class },
                    (proxy, method, args) -> {
                        String name = method.getName();
                        return switch (name) {
                            case "findByEventId" -> rows.stream()
                                    .filter(row -> row.getEventId().equals(args[0]))
                                    .findFirst();
                            case "findPendingBatch" -> pendingBatch((Instant) args[0], (Integer) args[1]);
                            case "save" -> save((OutboxEvent) args[0]);
                            case "toString" -> "OutboxRepositoryFake";
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == args[0];
                            default -> throw new UnsupportedOperationException("Unexpected repository call: " + name);
                        };
                    });
        }

        private List<OutboxEvent> pendingBatch(Instant now, int limit) {
            return rows.stream()
                    .filter(row -> row.getStatus() == OutboxStatus.PENDING)
                    .filter(row -> row.getNextAttemptAt() == null || !row.getNextAttemptAt().isAfter(now))
                    .sorted(Comparator.comparing(OutboxEvent::getId,
                            Comparator.nullsLast(Comparator.naturalOrder())))
                    .limit(limit)
                    .toList();
        }

        private OutboxEvent save(OutboxEvent event) {
            if (saveFailure != null) {
                throw saveFailure;
            }
            if (event.getId() == null) {
                event.setId((long) (rows.size() + 1));
            }
            rows.removeIf(row -> row.getId().equals(event.getId()));
            rows.add(event);
            rows.sort(Comparator.comparing(OutboxEvent::getId));
            return event;
        }
    }

    static final class TripRepositoryFake {
        Trip trip;
        int saves;

        TripRepository proxy() {
            return (TripRepository) Proxy.newProxyInstance(
                    TripRepository.class.getClassLoader(),
                    new Class<?>[] { TripRepository.class },
                    (proxy, method, args) -> {
                        String name = method.getName();
                        return switch (name) {
                            case "findMostRecentByCarIdAndStatuses" -> Optional.ofNullable(trip);
                            case "save" -> {
                                saves++;
                                yield args[0];
                            }
                            case "toString" -> "TripRepositoryFake";
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == args[0];
                            default -> throw new UnsupportedOperationException("Unexpected repository call: " + name);
                        };
                    });
        }
    }

    static final class ResultPublisher implements OutboxPublisher {
        final Deque<OutboxPublisher.Result> results = new ArrayDeque<>();
        final List<OutboxEvent> published = new ArrayList<>();

        @Override
        public OutboxPublisher.Result publish(OutboxEvent event) {
            published.add(event);
            OutboxPublisher.Result result = results.pollFirst();
            if (result == null) {
                throw new IllegalStateException("No queued publish result");
            }
            return result;
        }
    }
}
