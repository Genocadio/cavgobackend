package com.gocavgo.delivary.repository.credential;

import com.gocavgo.delivary.entity.credential.PackageCredentialScanEventEntity;
import com.gocavgo.delivary.enums.credential.CredentialScanSource;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
public interface PackageCredentialScanEventJpaRepository
        extends JpaRepository<PackageCredentialScanEventEntity, UUID> {

    @Query("select count(e) from PackageCredentialScanEventEntity e " +
            "where e.source = :source and e.actorId = :actorId and e.createdAt >= :since")
    long countByActorSince(@Param("source") CredentialScanSource source,
                           @Param("actorId") Long actorId,
                           @Param("since") Instant since);

    @Query("select count(e) from PackageCredentialScanEventEntity e " +
            "where e.source = :source and e.deviceHash = :deviceHash and e.createdAt >= :since")
    long countByDeviceSince(@Param("source") CredentialScanSource source,
                            @Param("deviceHash") String deviceHash,
                            @Param("since") Instant since);

    @Query("select count(e) from PackageCredentialScanEventEntity e " +
            "where e.source = :source and e.ipHash = :ipHash and e.createdAt >= :since")
    long countByIpSince(@Param("source") CredentialScanSource source,
                        @Param("ipHash") String ipHash,
                        @Param("since") Instant since);

    @Query("select e from PackageCredentialScanEventEntity e " +
            "where e.stockId = :stockId and e.actorId <> :actorId and e.createdAt >= :since " +
            "order by e.createdAt desc")
    List<PackageCredentialScanEventEntity> findOtherActorScansSince(
            @Param("stockId") UUID stockId,
            @Param("actorId") Long actorId,
            @Param("since") Instant since);

    List<PackageCredentialScanEventEntity> findByStockIdOrderByCreatedAtDesc(UUID stockId);
}
