package com.gocavgo.delivary.repository.credential;

import com.gocavgo.delivary.entity.credential.PackageCredentialOutboxEntity;
import com.gocavgo.delivary.enums.credential.CredentialOutboxStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
public interface PackageCredentialOutboxJpaRepository
        extends JpaRepository<PackageCredentialOutboxEntity, UUID> {

    @Query("select o from PackageCredentialOutboxEntity o " +
            "where o.status = :status and o.nextAttemptAt <= :now order by o.nextAttemptAt asc")
    List<PackageCredentialOutboxEntity> findDue(@Param("status") CredentialOutboxStatus status,
                                                @Param("now") Instant now);

    @Modifying
    @Query("update PackageCredentialOutboxEntity o set o.status = :to " +
            "where o.id = :id and o.status = :from")
    int claim(@Param("id") UUID id,
              @Param("from") CredentialOutboxStatus from,
              @Param("to") CredentialOutboxStatus to);

    boolean existsByIdempotencyKey(String idempotencyKey);
}
