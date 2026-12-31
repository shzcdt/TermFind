package org.idubinov.termfind.ai;

import org.idubinov.termfind.models.Entry;
import org.idubinov.termfind.repositories.CorpusRepository;
import org.idubinov.termfind.repositories.EntryRepository;
import org.idubinov.termfind.repositories.TermRepository;
import org.idubinov.termfind.service.EntryService;
import org.idubinov.termfind.service.LlmAnswerCache;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

@Service
public class SummaryService {
    private static final int CLASSIFY_LIMIT = 20;

    public record Explanation(String text, String sources, boolean fromCache) {}
    public record Variant(String text, String sources, boolean fromCache) {}

    private final LlmClient llm;
    private final EntryService entries;
    private final TermRepository terms;
    private final EntryRepository repository;
    private final LlmAnswerCache cache;
    private final CorpusRepository corpus;
    private final TransactionTemplate transactions;

    public SummaryService(LlmClient llm, EntryService entries, TermRepository terms,
                          EntryRepository repository, LlmAnswerCache cache,
                          CorpusRepository corpus, TransactionTemplate transactions) {
        this.llm = llm;
        this.entries = entries;
        this.terms = terms;
        this.repository = repository;
        this.cache = cache;
        this.corpus = corpus;
        this.transactions = transactions;
    }

    public boolean isEnabled() {
        return llm.isEnabled();
    }

    public Optional<Explanation> explain(String query) {
        if (!isEnabled()) return Optional.empty();
        long revision = corpus.revision().presentation();
        List<Entry> evidence = entries.presentable(query);
        if (evidence.isEmpty()) return Optional.empty();
        var term = entries.findTermByQuery(query).orElse(null);
        if (term == null) return Optional.empty();

        String system = TermPromptBuilder.SYSTEM_PROMPT;
        String prompt = TermPromptBuilder.build(query, evidence);
        var answer = cache.resolve(llm.cacheIdentity(), system, prompt, () -> llm.complete(system, prompt));
        transactions.executeWithoutResult(status -> terms.lockById(term.getId()).ifPresent(locked -> {
            if (corpus.revision().presentation() == revision && locked.getIndexedRevision() == term.getIndexedRevision()) {
                locked.setSummary(answer.value());
            }
        }));
        return Optional.of(new Explanation(answer.value(), sources(evidence), answer.hit()));
    }

    public Optional<Variant> variant(String query, boolean stricter) {
        if (!isEnabled()) return Optional.empty();
        List<Entry> evidence = entries.presentable(query);
        if (evidence.isEmpty()) return Optional.empty();

        String system = stricter ? TermPromptBuilder.STRICTER_PROMPT : TermPromptBuilder.SIMPLER_PROMPT;
        String prompt = TermPromptBuilder.build(query, evidence);
        var answer = cache.resolve(llm.cacheIdentity(), system, prompt, () -> llm.complete(system, prompt));
        return Optional.of(new Variant(answer.value(), sources(evidence), answer.hit()));
    }

    public int classifyTerm(String query) {
        if (!isEnabled()) return 0;
        List<Entry> evidence = entries.presentable(query).stream().limit(CLASSIFY_LIMIT).toList();
        if (evidence.isEmpty()) return 0;

        String system = TermPromptBuilder.CLASSIFY_PROMPT;
        String prompt = TermPromptBuilder.buildNumbered(query, evidence);
        var answer = cache.resolve(llm.cacheIdentity(), system, prompt, () -> llm.complete(system, prompt));
        List<Long> ids = evidence.stream().map(Entry::getId).toList();
        var marks = ClassificationParser.parse(answer.value());
        transactions.executeWithoutResult(status -> {
            var managed = repository.findAllById(ids).stream().collect(Collectors.toMap(Entry::getId, entry -> entry));
            for (var mark : marks) {
                int index = mark.index() - 1;
                if (index >= 0 && index < ids.size()) {
                    Entry entry = managed.get(ids.get(index));
                    if (entry != null) {
                        entry.setLlmType(mark.type());
                        entry.setLlmScore((double) mark.score());
                    }
                }
            }
        });
        return evidence.size();
    }

    private String sources(List<Entry> evidence) {
        return evidence.stream()
                .map(e -> e.getBook().getTitle() + ", стр. " + e.getPageNumber())
                .distinct()
                .limit(10)
                .collect(Collectors.joining("; "));
    }
}
