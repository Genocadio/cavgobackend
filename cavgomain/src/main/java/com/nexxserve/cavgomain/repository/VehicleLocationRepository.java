package com.nexxserve.cavgomain.repository;

import com.nexxserve.cavgomain.entity.VehicleLocation;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface VehicleLocationRepository extends JpaRepository<VehicleLocation, Long> {
    
    List<VehicleLocation> findByVehicleIdAndRecordedAtAfter(Long vehicleId, LocalDateTime since);
    
    Optional<VehicleLocation> findTopByVehicleIdOrderByRecordedAtDesc(Long vehicleId);

    /** DB-backed freshness source: newest observation timestamp for a vehicle. */
    @Query("select max(vl.timestamp) from VehicleLocation vl where vl.vehicle.id = :vehicleId")
    Optional<Long> findLatestTimestampByVehicleId(@Param("vehicleId") Long vehicleId);

    /**
     * Used to suppress the legacy/canonical duplicate of one GPS sample. Both
     * representations carry the same source timestamp and coordinates.
     */
    boolean existsByVehicleIdAndTimestampAndLatitudeAndLongitude(
            Long vehicleId, Long timestamp, Double latitude, Double longitude);
    
    @Modifying
    @Query("DELETE FROM VehicleLocation vl WHERE vl.recordedAt < :cutoffTime")
    int deleteByRecordedAtBefore(@Param("cutoffTime") LocalDateTime cutoffTime);

    @Modifying
    @Query("DELETE FROM VehicleLocation vl WHERE vl.vehicle.id = :vehicleId")
    int deleteByVehicleId(@Param("vehicleId") Long vehicleId);
}







