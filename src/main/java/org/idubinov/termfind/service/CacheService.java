package org.idubinov.termfind.service;

import org.idubinov.termfind.models.LlmCache;
import org.idubinov.termfind.repositories.LlmCacheRepository;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

/** Durable cache used when Redis misses or is unreachable. */
@Service
public class CacheService {
    private static final Duration TTL = Duration.ofDays(7);
    private final LlmCacheRepository repository;

    public CacheService(LlmCacheRepository repository) {
        this.repository = repository;
    }

    @Transactional(readOnly = true)
    public Optional<String> get(String key) {
        return repository.findValid(key, LocalDateTime.now(ZoneOffset.UTC)).map(LlmCache::getValue);
    }

    @Transactional
    public void put(String key, String value) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        repository.upsert(key, value, now, now.plus(TTL));
    }

    @Scheduled(fixedDelay = 60_000)
    @Transactional
    public void removeExpired() {
        repository.removeExpiredBatch();
    }
}
