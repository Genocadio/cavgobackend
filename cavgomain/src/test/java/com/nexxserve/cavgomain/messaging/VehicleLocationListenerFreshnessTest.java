package com.nexxserve.cavgomain.messaging;

import com.nexxserve.cavgomain.dto.message.VehicleLocationMessage;
import com.nexxserve.cavgomain.entity.Vehicle;
import com.nexxserve.cavgomain.entity.VehicleLocation;
import com.nexxserve.cavgomain.repository.VehicleLocationRepository;
import com.nexxserve.cavgomain.repository.VehicleRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VehicleLocationListenerFreshnessTest {

    @Mock private VehicleRepository vehicleRepository;
    @Mock private VehicleLocationRepository locationRepository;
    @Mock private VehicleLocationFreshnessGuard freshnessGuard;

    @InjectMocks private VehicleLocationListener listener;

    @Test
    void staleLegacySampleIsNotSaved() {
        when(vehicleRepository.findById(2L)).thenReturn(Optional.of(new Vehicle()));
        when(freshnessGuard.isFresh(eq(2L), anyLong())).thenReturn(false);

        listener.handleLocationAndStatusUpdate(message(1_796_040_000_000L));

        verify(locationRepository, never()).save(any(VehicleLocation.class));
        verify(freshnessGuard, never()).recordApplied(anyLong(), anyLong());
    }

    @Test
    void freshLegacySampleIsSavedAndRecorded() {
        when(vehicleRepository.findById(2L)).thenReturn(Optional.of(new Vehicle()));
        when(freshnessGuard.isFresh(eq(2L), anyLong())).thenReturn(true);
        when(locationRepository.existsByVehicleIdAndTimestampAndLatitudeAndLongitude(
                eq(2L), anyLong(), any(), any())).thenReturn(false);

        listener.handleLocationAndStatusUpdate(message(1_796_040_000_000L));

        verify(locationRepository).save(any(VehicleLocation.class));
        verify(freshnessGuard).recordApplied(eq(2L), eq(1_796_040_000_000L));
    }

    @Test
    void missingTimestampCannotBeGuardedAndIsSkipped() {
        when(vehicleRepository.findById(2L)).thenReturn(Optional.of(new Vehicle()));

        listener.handleLocationAndStatusUpdate(message(null));

        verify(locationRepository, never()).save(any(VehicleLocation.class));
    }

    private static VehicleLocationMessage message(Long timestamp) {
        return new VehicleLocationMessage("ONLINE", "2", timestamp, -1.95d, 30.05d, 9.0d, 5.0d, 90.0d);
    }
}
