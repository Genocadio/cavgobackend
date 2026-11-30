package com.nexxserve.cavgomqt.service;

import com.nexxserve.cavgomqt.proto.LocationProto.LocationBatch;
import com.nexxserve.cavgomqt.proto.LocationProto.LocationPoint;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MqttLocationBatchUserTest {

    @Test
    void decodesUserIdEmbeddedByAndroidBatchEncoder() throws Exception {
        byte[] batchBytes = LocationBatch.newBuilder()
                .setVehicleId("2")
                .setUserId("driver-9")
                .build()
                .toByteArray();

        LocationBatch parsed = LocationBatch.parseFrom(batchBytes);
        assertTrue(parsed.hasUserId());
        assertEquals("2", parsed.getVehicleId());
        assertEquals("driver-9", parsed.getUserId());
    }

    @Test
    void decodesManuallyEncodedWireFormatFromAndroid() throws Exception {
        // Mirrors MqttLocationPublisher.encodeLocationBatch and
        // encodeLocationPoint: vehicleId="2", one full LocationPoint, user_id.
        ByteArrayOutputStream point = new ByteArrayOutputStream();
        point.write(0x09);
        point.write(doubleBytes(1.0d));
        point.write(0x11);
        point.write(doubleBytes(2.0d));
        point.write(0x1D);
        point.write(floatBytes(3.0f));
        byte[] pointBytes = point.toByteArray();

        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        payload.write(new byte[]{0x0A, 0x01, '2'});
        payload.write(0x1A);
        payload.write(pointBytes.length);
        payload.write(pointBytes);
        byte[] userId = "driver-9".getBytes(StandardCharsets.UTF_8);
        payload.write(0x22);
        payload.write(userId.length);
        payload.write(userId);

        LocationBatch parsed = LocationBatch.parseFrom(payload.toByteArray());
        assertEquals("2", parsed.getVehicleId());
        assertEquals(1, parsed.getPointsCount());
        assertEquals("driver-9", parsed.getUserId());
        assertEquals(1.0d, parsed.getPoints(0).getLat(), 0.0001d);
    }

    @Test
    void trustedBindingFeedsDriverStateAndGps() throws Exception {
        MqttLocationListenerService service = serviceWithBinding(VehicleDriverBindingValidator.Result.MATCH);
        DriverStateInboundHandler handler = (DriverStateInboundHandler) ReflectionTestUtils.getField(service,
                "driverStateInboundHandler");
        RabbitMQVehicleLocationPublisherService locationPublisher =
                (RabbitMQVehicleLocationPublisherService) ReflectionTestUtils.getField(service,
                        "vehicleLocationPublisherService");

        service.processLocationBatch("vehicles/2/location/batch", batchWithPoint());

        verify(handler).handleUserLocation("driver-9", "2");
        verify(locationPublisher).publishLocationUpdate("2", "ONLINE", 1_700_000_000_000L,
                1.0d, 2.0d, 3d * 3.6d, null, null);
    }

    @Test
    void mismatchedBindingIgnoresUserIdButKeepsGps() throws Exception {
        MqttLocationListenerService service = serviceWithBinding(VehicleDriverBindingValidator.Result.MISMATCH);
        DriverStateInboundHandler handler = (DriverStateInboundHandler) ReflectionTestUtils.getField(service,
                "driverStateInboundHandler");
        RabbitMQVehicleLocationPublisherService locationPublisher =
                (RabbitMQVehicleLocationPublisherService) ReflectionTestUtils.getField(service,
                        "vehicleLocationPublisherService");

        service.processLocationBatch("vehicles/2/location/batch", batchWithPoint());

        verify(handler, never()).handleUserLocation("driver-9", "2");
        verify(locationPublisher).publishLocationUpdate("2", "ONLINE", 1_700_000_000_000L,
                1.0d, 2.0d, 3d * 3.6d, null, null);
    }

    @Test
    void unknownBindingIgnoresUserIdButKeepsGps() throws Exception {
        MqttLocationListenerService service = serviceWithBinding(VehicleDriverBindingValidator.Result.UNKNOWN);
        DriverStateInboundHandler handler = (DriverStateInboundHandler) ReflectionTestUtils.getField(service,
                "driverStateInboundHandler");
        RabbitMQVehicleLocationPublisherService locationPublisher =
                (RabbitMQVehicleLocationPublisherService) ReflectionTestUtils.getField(service,
                        "vehicleLocationPublisherService");

        service.processLocationBatch("vehicles/2/location/batch", batchWithPoint());

        verify(handler, never()).handleUserLocation("driver-9", "2");
        verify(locationPublisher).publishLocationUpdate("2", "ONLINE", 1_700_000_000_000L,
                1.0d, 2.0d, 3d * 3.6d, null, null);
    }

    private static byte[] batchWithPoint() {
        LocationPoint point = LocationPoint.newBuilder()
                .setLat(1.0d)
                .setLng(2.0d)
                .setSpeed(3.0f)
                .setTimestamp(1_700_000_000_000L)
                .build();
        return LocationBatch.newBuilder()
                .setVehicleId("2")
                .setUserId("driver-9")
                .addPoints(point)
                .build()
                .toByteArray();
    }

    private static MqttLocationListenerService serviceWithBinding(
            VehicleDriverBindingValidator.Result binding) {
        MqttLocationListenerService service = new MqttLocationListenerService();
        DriverStateInboundHandler handler = mock(DriverStateInboundHandler.class);
        VehicleDriverBindingValidator validator = mock(VehicleDriverBindingValidator.class);
        RabbitMQVehicleLocationPublisherService locationPublisher =
                mock(RabbitMQVehicleLocationPublisherService.class);
        when(validator.check("2", "driver-9")).thenReturn(binding);

        ReflectionTestUtils.setField(service, "navigaService", mock(NavigaService.class));
        ReflectionTestUtils.setField(service, "rabbitMQNavigaLocationUpdatePublisher",
                mock(RabbitMQNavigaLocationUpdatePublisher.class));
        ReflectionTestUtils.setField(service, "vehicleLocationPublisherService", locationPublisher);
        ReflectionTestUtils.setField(service, "vehicleRegistryService", mock(VehicleRegistryService.class));
        ReflectionTestUtils.setField(service, "driverStateInboundHandler", handler);
        ReflectionTestUtils.setField(service, "vehicleDriverBindingValidator", validator);
        ReflectionTestUtils.setField(service, "locationFreshnessService", new LocationFreshnessService());
        return service;
    }

    private static byte[] doubleBytes(double value) {
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(value).array();
    }

    private static byte[] floatBytes(float value) {
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(value).array();
    }
}
