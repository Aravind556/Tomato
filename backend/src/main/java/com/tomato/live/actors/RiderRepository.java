package com.tomato.live.actors;

import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface RiderRepository extends JpaRepository<Rider, UUID> {

    /** The DB clock (transaction start, {@code now()}) in epoch millis: liveness timestamps use the DB clock. */
    @Query(value = "SELECT floor(extract(epoch FROM now()) * 1000)::bigint", nativeQuery = true)
    long dbNowMillis();
}
