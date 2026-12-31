package org.idubinov.termfind.repositories;

import org.idubinov.termfind.models.LlmCache;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Optional;

@Repository
public interface LlmCacheRepository extends JpaRepository<LlmCache, String> {

    @Query("select c from LlmCache c where c.key = :key and c.expiresAt > :now")
    Optional<LlmCache> findValid(@Param("key") String key, @Param("now") LocalDateTime now);

    @Modifying
    @Query(value = """
            insert into llm_cache (key, value, created_at, expires_at) values (:key, :value, :created, :expires)
            on conflict (key) do update set value = excluded.value, created_at = excluded.created_at,
                expires_at = excluded.expires_at
            """, nativeQuery = true)
    void upsert(@Param("key") String key, @Param("value") String value,
                @Param("created") LocalDateTime created, @Param("expires") LocalDateTime expires);

    @Modifying
    @Query(value = """
            delete from llm_cache where key in (
                select key from llm_cache where expires_at <= now() order by expires_at limit 1000
                for update skip locked
            )
            """, nativeQuery = true)
    int removeExpiredBatch();
}
