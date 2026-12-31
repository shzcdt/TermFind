package org.idubinov.termfind.service;

import org.idubinov.termfind.repositories.CorpusRepository;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

@Service
public class LlmAnswerCache {
    private static final Duration REDIS_TTL = Duration.ofHours(24);
    private final RedisCache redis;
    private final CacheService postgres;
    private final CorpusRepository corpus;

    public LlmAnswerCache(RedisCache redis, CacheService postgres, CorpusRepository corpus) {
        this.redis = redis;
        this.postgres = postgres;
        this.corpus = corpus;
    }

    public RedisCache.Loaded<String> resolve(String model, String system, String prompt, Supplier<String> generator) {
        String key = digest(corpus.revision().presentation(), model, system, prompt);
        var postgresHit = new AtomicBoolean();
        var result = redis.getOrLoad("llm", key, String.class, REDIS_TTL, () -> {
            String existing = postgres.get(key).orElse(null);
            if (existing != null) {
                postgresHit.set(true);
                return existing;
            }
            String answer = generator.get();
            if (answer != null && !answer.isBlank()) postgres.put(key, answer);
            return answer;
        });
        return new RedisCache.Loaded<>(result.value(), result.hit() || postgresHit.get());
    }

    private static String digest(long revision, String model, String system, String prompt) {
        String input = revision + ":" + model.length() + ":" + model + system.length() + ":" + system + prompt;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
