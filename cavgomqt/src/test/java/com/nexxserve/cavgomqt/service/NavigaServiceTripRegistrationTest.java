package com.nexxserve.cavgomqt.service;

import com.nexxserve.cavgomqt.dto.naviga.NavigaGpsUpdateRequest;
import com.nexxserve.cavgomqt.entity.NavigaTripEntity;
import com.nexxserve.cavgomqt.repository.NavigaTripRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class NavigaServiceTripRegistrationTest {

    private NavigaService navigaService;
    private RestTemplate restTemplate;
    private NavigaTripRepository navigaTripRepository;

    @BeforeEach
    void setUp() {
        navigaService = new NavigaService();
        restTemplate = mock(RestTemplate.class);
        navigaTripRepository = mock(NavigaTripRepository.class);

        ReflectionTestUtils.setField(navigaService, "navigaBaseUrl", "http://naviga");
        ReflectionTestUtils.setField(navigaService, "restTemplate", restTemplate);
        ReflectionTestUtils.setField(navigaService, "navigaTripRepository", navigaTripRepository);
        ReflectionTestUtils.setField(navigaService, "leaseTtlMinutes", 15L);
    }

    @Test
    void skipsNavigaGpsBatchWhenCarHasNoRegisteredActiveTrip() {
        when(navigaTripRepository.findByCarId("2")).thenReturn(Optional.empty());

        navigaService.updateGpsBatch("CAR-2", List.of(gpsRequest()));

        verify(navigaTripRepository).findByCarId("2");
        verify(navigaTripRepository, never()).deleteByCarId(anyString());
        verifyNoInteractions(restTemplate);
    }

    @Test
    void skipsSingleNavigaGpsUpdateWhenCarHasNoRegisteredActiveTrip() {
        when(navigaTripRepository.findByCarId("2")).thenReturn(Optional.empty());

        navigaService.updateGps("CAR-2", -1.95d, 30.05d, 1d, null, 10d, 1796004010194L);

        verify(navigaTripRepository).findByCarId("2");
        verifyNoInteractions(restTemplate);
    }

    @Test
    void naviga404KeepsRegistrationUntilLeaseExpires() {
        NavigaTripEntity registration = activeRegistration();
        when(navigaTripRepository.findByCarId("2")).thenReturn(Optional.of(registration));
        when(restTemplate.exchange(
                anyString(),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                eq(String.class)))
                .thenThrow(notFound());

        navigaService.updateGpsBatch("CAR-2", List.of(gpsRequest()));

        verify(restTemplate).exchange(
                anyString(),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                eq(String.class));
        verify(navigaTripRepository, never()).deleteByCarId(anyString());
        verify(navigaTripRepository, never()).save(any(NavigaTripEntity.class));
    }

    @Test
    void successfulGpsBatchRenewsLeaseWithoutDeletingRegistration() {
        NavigaTripEntity registration = activeRegistration();
        when(navigaTripRepository.findByCarId("2")).thenReturn(Optional.of(registration));
        when(restTemplate.exchange(
                anyString(),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                eq(String.class)))
                .thenReturn(ResponseEntity.ok(""));

        navigaService.updateGpsBatch("CAR-2", List.of(gpsRequest()));

        verify(navigaTripRepository).save(registration);
        assertNotNull(registration.getLastSeenAt());
        assertNotNull(registration.getLeaseExpiresAt());
        assertTrue(registration.getLeaseExpiresAt().isAfter(registration.getLastSeenAt()));
        verify(navigaTripRepository, never()).deleteByCarId(anyString());
    }

    @Test
    void expiredLeaseIsReclaimedLazilyBeforeGpsCall() {
        NavigaTripEntity expired = activeRegistration();
        expired.setLeaseExpiresAt(LocalDateTime.now().minusMinutes(1));
        when(navigaTripRepository.findByCarId("2")).thenReturn(Optional.of(expired));

        navigaService.updateGpsBatch("CAR-2", List.of(gpsRequest()));

        verify(navigaTripRepository).deleteByCarId("2");
        verify(navigaTripRepository, never()).save(any(NavigaTripEntity.class));
        verifyNoInteractions(restTemplate);
    }

    @Test
    void legacyRowWithoutLeaseExpiresAtUsesLastSeenForLazyExpiry() {
        NavigaTripEntity stale = activeRegistration();
        stale.setLeaseExpiresAt(null);
        stale.setLastSeenAt(LocalDateTime.now().minusMinutes(30));
        when(navigaTripRepository.findByCarId("2")).thenReturn(Optional.of(stale));

        navigaService.updateGpsBatch("CAR-2", List.of(gpsRequest()));

        verify(navigaTripRepository).deleteByCarId("2");
        verifyNoInteractions(restTemplate);
    }

    @Test
    void scheduledCleanupRemovesOnlyExplicitlyExpiredLeases() {
        NavigaTripEntity expired = activeRegistration();
        when(navigaTripRepository.findByLeaseExpiresAtBefore(any(LocalDateTime.class)))
                .thenReturn(List.of(expired));

        navigaService.expireStaleLeases();

        verify(navigaTripRepository).deleteAllInBatch(List.of(expired));
    }

    private static NavigaTripEntity activeRegistration() {
        NavigaTripEntity entity = new NavigaTripEntity();
        entity.setTripId(77L);
        entity.setCarId("2");
        entity.setLastSeenAt(LocalDateTime.now());
        entity.setLeaseExpiresAt(LocalDateTime.now().plusMinutes(15));
        return entity;
    }

    private static NavigaGpsUpdateRequest gpsRequest() {
        NavigaGpsUpdateRequest request = new NavigaGpsUpdateRequest();
        request.setLatitude(-1.95d);
        request.setLongitude(30.05d);
        request.setSpeed(1d);
        return request;
    }

    private static HttpClientErrorException notFound() {
        return HttpClientErrorException.create(
                HttpStatus.NOT_FOUND,
                "Not Found",
                new HttpHeaders(),
                new byte[0],
                StandardCharsets.UTF_8);
    }
}
