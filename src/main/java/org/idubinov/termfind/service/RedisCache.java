package org.idubinov.termfind.service;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

@Component
public class RedisCache {
    public record Loaded<T>(T value, boolean hit) {}

    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final MeterRegistry meters;
    private final ReentrantLock[] stripes = new ReentrantLock[256];

    public RedisCache(StringRedisTemplate redis, JsonMapper json, MeterRegistry meters) {
        this.redis = redis;
        this.json = json;
        this.meters = meters;
        java.util.Arrays.setAll(stripes, index -> new ReentrantLock());
    }

    public <T> Loaded<T> getOrLoad(String area, String key, Class<T> type, Duration ttl, Supplier<T> loader) {
        String redisKey = "termfind:v1:" + area + ":" + key;
        T cached = read(area, redisKey, type);
        if (cached != null) return hit(area, cached);

        ReentrantLock lock = stripes[Math.floorMod(redisKey.hashCode(), stripes.length)];
        lock.lock();
        try {
            cached = read(area, redisKey, type);
            if (cached != null) return hit(area, cached);
            meters.counter("termfind.cache", "area", area, "outcome", "miss").increment();

            T value = loader.get();
            if (value != null && (!(value instanceof String text) || !text.isBlank())) {
                try {
                    long jitter = ThreadLocalRandom.current().nextLong(1, Math.max(2, ttl.toSeconds() / 10));
                    redis.opsForValue().set(redisKey, json.writeValueAsString(value), ttl.plusSeconds(jitter));
                } catch (DataAccessException | tools.jackson.core.JacksonException e) {
                    meters.counter("termfind.cache", "area", area, "outcome", "error").increment();
                }
            }
            return new Loaded<>(value, false);
        } finally {
            lock.unlock();
        }
    }

    private <T> Loaded<T> hit(String area, T value) {
        meters.counter("termfind.cache", "area", area, "outcome", "hit").increment();
        return new Loaded<>(value, true);
    }

    private <T> T read(String area, String key, Class<T> type) {
        try {
            String value = redis.opsForValue().get(key);
            return value == null ? null : json.readValue(value, type);
        } catch (DataAccessException | tools.jackson.core.JacksonException e) {
            meters.counter("termfind.cache", "area", area, "outcome", "error").increment();
            return null;
        }
    }
}
