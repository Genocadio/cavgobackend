package com.nexxserve.cavgomain.messaging;

import com.nexxserve.cavgomain.dto.message.CanonicalVehicleLocationEvent;
import com.nexxserve.cavgomain.dto.message.VehicleLocationObservedData;
import com.nexxserve.cavgomain.entity.Vehicle;
import com.nexxserve.cavgomain.entity.VehicleLocation;
import com.nexxserve.cavgomain.repository.ProcessedEventRepository;
import com.nexxserve.cavgomain.repository.VehicleLocationRepository;
import com.nexxserve.cavgomain.repository.VehicleRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CanonicalVehicleLocationListenerDedupeTest {

    @Mock private VehicleRepository vehicleRepository;
    @Mock private VehicleLocationRepository locationRepository;
    @Mock private ProcessedEventRepository processedEventRepository;
    @Mock private VehicleLocationFreshnessGuard freshnessGuard;

    @InjectMocks private CanonicalVehicleLocationListener listener;

    @Test
    void invalidEnvelopeIsRejectedBeforeAnyDedupeClaim() {
        CanonicalVehicleLocationEvent event = validEvent();
        event.setEventId("");

        assertThrows(CanonicalEventValidationException.class,
                () -> listener.handleVehicleLocationObserved(event));
        verifyNoInteractions(processedEventRepository, locationRepository, freshnessGuard);
    }

    @Test
    void duplicateEventIdIsSkipped() {
        when(processedEventRepository.claim(CanonicalVehicleLocationListener.CONSUMER_NAME, "loc-1"))
                .thenReturn(0);

        listener.handleVehicleLocationObserved(validEvent());

        verifyNoInteractions(locationRepository, freshnessGuard);
    }

    @Test
    void staleSampleIsNotSaved() {
        when(processedEventRepository.claim(CanonicalVehicleLocationListener.CONSUMER_NAME, "loc-1"))
                .thenReturn(1);
        when(freshnessGuard.isFresh(eq(2L), anyLong())).thenReturn(false);

        listener.handleVehicleLocationObserved(validEvent());

        verify(locationRepository, never()).save(any(VehicleLocation.class));
        verify(freshnessGuard, never()).recordApplied(anyLong(), anyLong());
    }

    @Test
    void freshSampleIsSavedAndRecordedForFreshness() {
        when(processedEventRepository.claim(CanonicalVehicleLocationListener.CONSUMER_NAME, "loc-1"))
                .thenReturn(1);
        when(freshnessGuard.isFresh(eq(2L), anyLong())).thenReturn(true);
        when(locationRepository.existsByVehicleIdAndTimestampAndLatitudeAndLongitude(
                eq(2L), anyLong(), any(), any())).thenReturn(false);
        when(vehicleRepository.findById(2L)).thenReturn(Optional.of(new Vehicle()));

        listener.handleVehicleLocationObserved(validEvent());

        verify(locationRepository).save(any(VehicleLocation.class));
        verify(freshnessGuard).recordApplied(eq(2L), anyLong());
    }

    private static CanonicalVehicleLocationEvent validEvent() {
        CanonicalVehicleLocationEvent event = new CanonicalVehicleLocationEvent();
        event.setEventId("loc-1");
        event.setEventType(CanonicalEventValidator.LOCATION_EVENT_TYPE);
        event.setSchemaVersion("1.0");
        event.setOccurredAt(Instant.now().minusSeconds(2).toString());
        event.setRecordedAt(Instant.now().minusSeconds(1).toString());
        event.setSourceService("cavgomqt");

        VehicleLocationObservedData data = new VehicleLocationObservedData();
        data.setCarId("2");
        data.setLatitude(-1.9546684d);
        data.setLongitude(30.052621d);
        data.setSpeedMps(9.861d);
        data.setAccuracyM(12.5d);
        data.setBearingDeg(180d);
        event.setData(data);
        return event;
    }
}
