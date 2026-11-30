package com.nexxserve.cavgomqt.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexxserve.cavgomqt.config.MqttConfiguration;
import com.nexxserve.cavgomqt.dto.VehicleLocationUpdateMessage;
import com.nexxserve.cavgomqt.proto.LocationProto.LocationBatch;
import com.nexxserve.cavgomqt.proto.LocationProto.LocationPoint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Freshness is shared by protobuf batches, car status and heartbeat ingress. */
class LocationFreshnessTest {

    private static final long BASE_TS = 1_700_000_000_000L;

    private LocationFreshnessService freshness;
    private RabbitMQVehicleLocationPublisherService locationPublisher;
    private NavigaService navigaService;

    @BeforeEach
    void setUp() {
        freshness = new LocationFreshnessService();
        locationPublisher = mock(RabbitMQVehicleLocationPublisherService.class);
        navigaService = mock(NavigaService.class);
    }

    @Test
    void gateAcceptsMonotonicTimestampsOnly() {
        assertTrue(freshness.accept("2", BASE_TS));
        assertFalse(freshness.accept("2", BASE_TS));
        assertFalse(freshness.accept("2", BASE_TS - 1L));
        assertTrue(freshness.accept("CAR-2", BASE_TS + 1L)); // prefix is the same vehicle
        assertFalse(freshness.accept("2", System.currentTimeMillis() + 120_000L));
        assertEquals(BASE_TS + 1L, freshness.lastAcceptedTimestamp("2"));
    }

    @Test
    void batchRejectsOlderBatchBeforePublishAndNaviga() {
        MqttLocationListenerService service = locationService();

        service.processLocationBatch("vehicles/2/location/batch", batch(BASE_TS + 1_000L));
        service.processLocationBatch("vehicles/2/location/batch", batch(BASE_TS));

        ArgumentCaptor<Long> timestamps = ArgumentCaptor.forClass(Long.class);
        verify(locationPublisher, times(1)).publishLocationUpdate(
                eq("2"), eq("ONLINE"), timestamps.capture(),
                anyDouble(), anyDouble(), anyDouble(), any(), any());
        assertEquals(BASE_TS + 1_000L, timestamps.getValue());
        verify(navigaService, times(1)).updateGpsBatch(eq("2"), any());
    }

    @Test
    void statusAndHeartbeatShareTheSameWatermark() {
        MqttConfiguration config = configuration();

        config.carStatusHandler().handleMessage(statusMessage("car/2/status", BASE_TS + 1_000L, true));
        config.vehicleHeartbeatHandler().handleMessage(statusMessage("car/2/heartbeat", BASE_TS, true));
        config.vehicleHeartbeatHandler().handleMessage(statusMessage("car/2/heartbeat", BASE_TS + 2_000L, true));

        ArgumentCaptor<VehicleLocationUpdateMessage> messages =
                ArgumentCaptor.forClass(VehicleLocationUpdateMessage.class);
        verify(locationPublisher, times(3)).publish(messages.capture());
        assertNotNull(messages.getAllValues().get(0).getCurrentLatitude());
        assertNull(messages.getAllValues().get(1).getCurrentLatitude()); // stale heartbeat
        assertNotNull(messages.getAllValues().get(2).getCurrentLatitude());
        verify(navigaService, times(2)).updateGps(eq("2"), anyDouble(), anyDouble(),
                any(), any(), any(), any());
    }

    @Test
    void locationlessIngressAndEmptyBatchDoNotMoveTheWatermark() {
        MqttConfiguration config = configuration();
        MqttLocationListenerService service = locationService();

        service.processLocationBatch("vehicles/2/location/batch",
                LocationBatch.newBuilder().setVehicleId("2").build().toByteArray());
        config.vehicleHeartbeatHandler().handleMessage(statusMessage("car/2/heartbeat", BASE_TS - 5_000L, false));

        assertEquals(0L, freshness.lastAcceptedTimestamp("2"));

        service.processLocationBatch("vehicles/2/location/batch", batch(BASE_TS));
        config.vehicleHeartbeatHandler().handleMessage(statusMessage("car/2/heartbeat", BASE_TS + 5_000L, false));
        assertEquals(BASE_TS, freshness.lastAcceptedTimestamp("2"));

        config.carStatusHandler().handleMessage(statusMessage("car/2/status", BASE_TS - 1L, true));
        assertEquals(BASE_TS, freshness.lastAcceptedTimestamp("2"));

        config.carStatusHandler().handleMessage(statusMessage("car/2/status", BASE_TS + 1L, true));
        assertEquals(BASE_TS + 1L, freshness.lastAcceptedTimestamp("2"));
        verify(navigaService, times(1)).updateGpsBatch(eq("2"), any());
    }

    private MqttConfiguration configuration() {
        MqttConfiguration config = new MqttConfiguration();
        ReflectionTestUtils.setField(config, "vehicleRegistryService", mock(VehicleRegistryService.class));
        ReflectionTestUtils.setField(config, "vehicleLocationPublisherService", locationPublisher);
        ReflectionTestUtils.setField(config, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(config, "navigaService", navigaService);
        ReflectionTestUtils.setField(config, "locationFreshnessService", freshness);
        return config;
    }

    private MqttLocationListenerService locationService() {
        MqttLocationListenerService service = new MqttLocationListenerService();
        ReflectionTestUtils.setField(service, "navigaService", navigaService);
        ReflectionTestUtils.setField(service, "rabbitMQNavigaLocationUpdatePublisher",
                mock(RabbitMQNavigaLocationUpdatePublisher.class));
        ReflectionTestUtils.setField(service, "vehicleLocationPublisherService", locationPublisher);
        ReflectionTestUtils.setField(service, "vehicleRegistryService", mock(VehicleRegistryService.class));
        ReflectionTestUtils.setField(service, "driverStateInboundHandler", mock(DriverStateInboundHandler.class));
        ReflectionTestUtils.setField(service, "vehicleDriverBindingValidator",
                mock(VehicleDriverBindingValidator.class));
        ReflectionTestUtils.setField(service, "locationFreshnessService", freshness);
        return service;
    }

    private static byte[] batch(long timestampMs) {
        LocationPoint point = LocationPoint.newBuilder()
                .setLat(1.0d)
                .setLng(2.0d)
                .setSpeed(1.0f)
                .setTimestamp(timestampMs)
                .build();
        return LocationBatch.newBuilder()
                .setVehicleId("2")
                .addPoints(point)
                .build()
                .toByteArray();
    }

    private static Message<String> statusMessage(String topic, long timestampMs, boolean withLocation) {
        String payload = "{\"status\":\"ONLINE\",\"car_id\":\"2\",\"timestamp\":" + timestampMs
                + (withLocation
                        ? ",\"current_latitude\":1.0,\"current_longitude\":2.0,\"current_speed\":10.0"
                        : "")
                + "}";
        return MessageBuilder.withPayload(payload)
                .setHeader("mqtt_receivedTopic", topic)
                .build();
    }
}
