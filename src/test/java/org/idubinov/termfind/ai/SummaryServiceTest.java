package org.idubinov.termfind.ai;

import org.idubinov.termfind.models.Book;
import org.idubinov.termfind.models.Entry;
import org.idubinov.termfind.models.Term;
import org.idubinov.termfind.repositories.EntryRepository;
import org.idubinov.termfind.repositories.TermRepository;
import org.idubinov.termfind.service.LlmAnswerCache;
import org.idubinov.termfind.service.RedisCache;
import org.idubinov.termfind.repositories.CorpusRepository;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.function.Supplier;
import org.idubinov.termfind.service.EntryService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Тесты кэша и логики SummaryService с фейковым LlmClient.
 */
class SummaryServiceTest {

    interface CompleteFn {
        String apply(String system, String user);
    }

    private static class FakeLlmClient extends LlmClient {
        private final CompleteFn fn;
        private int calls = 0;

        FakeLlmClient(boolean enabled, CompleteFn fn) {
            super("http://localhost:0", enabled ? "key" : "", "test-model", false, "test-model");
            this.fn = fn;
        }

        @Override
        public String complete(String systemPrompt, String userPrompt) {
            calls++;
            return fn.apply(systemPrompt, userPrompt);
        }
    }

    private static Entry entry(Entry.EntryType type, int page, String text) {
        return new Entry(new Term("тензор", "тенз"), new Book("Глинский", "books/x.pdf", 100),
                page, text, type, false);
    }

    @Test
    void cachesAnswer_secondCallDoesNotHitLlm() {
        LlmClient fake = spy(new FakeLlmClient(true, (s, u) -> "Тензор — это математический объект."));
        EntryService entryService = Mockito.mock(EntryService.class);
        Term term = new Term("тензор", "тенз");
        when(entryService.findTermByQuery("тензор")).thenReturn(Optional.of(term));
        when(entryService.presentable("тензор"))
                .thenReturn(List.of(entry(Entry.EntryType.DEFINITION, 14, "тензором называется величина")));

        LlmAnswerCache cache = mock(LlmAnswerCache.class);
        java.util.Map<String, String> cached = new java.util.HashMap<>();
        when(cache.resolve(anyString(), anyString(), anyString(), any())).thenAnswer(invocation -> {
            String prompt = invocation.getArgument(2);
            boolean hit = cached.containsKey(prompt);
            Supplier<String> generator = invocation.getArgument(3);
            return new RedisCache.Loaded<>(cached.computeIfAbsent(prompt, ignored -> generator.get()), hit);
        });
        SummaryService service = service(fake, entryService, cache);

        var first = service.explain("тензор");
        var second = service.explain("тензор");

        assertTrue(first.isPresent() && second.isPresent());
        assertEquals(1, ((FakeLlmClient) fake).calls, "второй вызов должен взять кэш");
        assertEquals(first.get().text(), second.get().text());
        assertTrue(second.get().fromCache());
    }

    private SummaryService service(LlmClient client, EntryService entries, LlmAnswerCache cache) {
        CorpusRepository corpus = mock(CorpusRepository.class);
        when(corpus.revision()).thenReturn(new CorpusRepository.Revision(1, 1));
        return new SummaryService(client, entries, mock(TermRepository.class), mock(EntryRepository.class),
                cache, corpus, mock(TransactionTemplate.class));
    }

    @Test
    void disabledWithoutApiKey() {
        LlmClient fake = new FakeLlmClient(false, (s, u) -> "не должно вызываться");
        SummaryService service = service(fake, mock(EntryService.class), mock(LlmAnswerCache.class));
        assertFalse(service.isEnabled());
        assertTrue(service.explain("тензор").isEmpty());
    }

    @Test
    void noDataNoCall() {
        LlmClient fake = spy(new FakeLlmClient(true, (s, u) -> "ответ"));
        EntryService entryService = Mockito.mock(EntryService.class);
        Term term = new Term("чушь", "чуш");
        when(entryService.findTermByQuery("чушь")).thenReturn(Optional.of(term));
        when(entryService.presentable("чушь")).thenReturn(List.of());

        SummaryService service = service(fake, entryService, mock(LlmAnswerCache.class));
        assertTrue(service.explain("чушь").isEmpty());
        assertEquals(0, ((FakeLlmClient) fake).calls);
    }
}
