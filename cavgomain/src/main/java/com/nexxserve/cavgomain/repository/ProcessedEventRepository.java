package com.nexxserve.cavgomain.repository;

import com.nexxserve.cavgomain.entity.ProcessedEvent;
import com.nexxserve.cavgomain.entity.ProcessedEventId;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface ProcessedEventRepository extends JpaRepository<ProcessedEvent, ProcessedEventId> {

    /**
     * Atomic claim: one concurrent replica inserts the row, every other replica
     * gets 0 and must skip the delivery. Runs inside the listener transaction,
     * so a failed write rolls the claim back and a DLQ replay can retry.
     */
    @Modifying
    @Query(value = "INSERT INTO processed_events (consumer_name, event_id, processed_at) "
            + "VALUES (:consumerName, :eventId, CURRENT_TIMESTAMP) "
            + "ON CONFLICT (consumer_name, event_id) DO NOTHING",
            nativeQuery = true)
    int claim(@Param("consumerName") String consumerName, @Param("eventId") String eventId);
}
