package org.idubinov.termfind.service;

import io.micrometer.core.instrument.MeterRegistry;
import org.idubinov.termfind.api.SearchResponse;
import org.idubinov.termfind.api.SearchResponse.Occurrence;
import org.idubinov.termfind.repositories.CorpusRepository;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;

@Service
public class SearchQueryService {
    public record Result(int found, int filteredOut, boolean hasNext, List<Occurrence> occurrences) {}

    private final SearchService search;
    private final EntryService entries;
    private final CorpusRepository corpus;
    private final RedisCache cache;
    private final MeterRegistry meters;

    public SearchQueryService(SearchService search, EntryService entries, CorpusRepository corpus,
                              RedisCache cache, MeterRegistry meters) {
        this.search = search;
        this.entries = entries;
        this.corpus = corpus;
        this.cache = cache;
        this.meters = meters;
    }

    public SearchResponse search(String term, int page, int size) {
        long start = System.nanoTime();
        try {
            String key = corpus.revision().presentation() + ":" + page + ":" + size + ":" + term.strip();
            Result result = cache.getOrLoad("search", key, Result.class, Duration.ofMinutes(5),
                    () -> load(term, page, size)).value();
            return new SearchResponse(term, result.found(), result.filteredOut(),
                    Duration.ofNanos(System.nanoTime() - start).toMillis(), page, size,
                    result.hasNext(), result.occurrences());
        } finally {
            meters.timer("termfind.search").record(Duration.ofNanos(System.nanoTime() - start));
        }
    }

    private Result load(String term, int page, int size) {
        var raw = search.search(term);
        var visible = entries.presentable(raw);
        int start = (int) Math.min((long) page * size, visible.size());
        int end = Math.min(start + size, visible.size());
        return new Result(visible.size(), raw.size() - visible.size(), end < visible.size(),
                visible.subList(start, end).stream().map(Occurrence::from).toList());
    }
}
