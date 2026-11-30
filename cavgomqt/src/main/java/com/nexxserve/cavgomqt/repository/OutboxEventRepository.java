package com.nexxserve.cavgomqt.repository;

import com.nexxserve.cavgomqt.entity.OutboxEventEntity;
import com.nexxserve.cavgomqt.entity.OutboxStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** Outbox persistence with a deterministic idempotency key per destination. */
@Repository
public interface OutboxEventRepository extends JpaRepository<OutboxEventEntity, Long> {

    Optional<OutboxEventEntity> findByEventIdAndDestinationExchangeAndRoutingKey(
            String eventId, String destinationExchange, String routingKey);

    /**
     * Ordered, bounded claim set. The default method keeps relay call sites
     * stable while letting the query use a fixed PENDING status.
     */
    default List<OutboxEventEntity> findClaimable(Pageable pageable) {
        return findClaimable(LocalDateTime.now(), pageable);
    }

    @Query("select o from OutboxEventEntity o "
            + "where o.status = com.nexxserve.cavgomqt.entity.OutboxStatus.PENDING "
            + "and o.nextAttemptAt <= :now "
            + "order by o.nextAttemptAt asc, o.id asc")
    List<OutboxEventEntity> findClaimable(@Param("now") LocalDateTime now, Pageable pageable);
}
