package org.idubinov.termfind.service;

import org.idubinov.termfind.models.LlmCache;
import org.idubinov.termfind.repositories.LlmCacheRepository;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class CacheServiceTest {

    private final LlmCacheRepository repository = Mockito.mock(LlmCacheRepository.class);
    private final CacheService service = new CacheService(repository);

    @Test
    void getReturnsValueOnlyIfNotExpired() {
        LocalDateTime now = LocalDateTime.now();
        when(repository.findValid(eq("k1"), any())).thenReturn(Optional.of(new LlmCache("k1", "ответ", now, now.plusDays(7))));
        when(repository.findValid(eq("k2"), any())).thenReturn(Optional.empty());

        assertEquals(Optional.of("ответ"), service.get("k1"));
        assertEquals(Optional.empty(), service.get("k2"));
    }

    @Test
    void putStoresWithSevenDayTtl() {
        service.put("k", "v");
        var created = org.mockito.ArgumentCaptor.forClass(LocalDateTime.class);
        var expires = org.mockito.ArgumentCaptor.forClass(LocalDateTime.class);
        verify(repository).upsert(eq("k"), eq("v"), created.capture(), expires.capture());
        assertEquals(created.getValue().plusDays(7), expires.getValue());
    }
}
