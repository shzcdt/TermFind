package org.idubinov.termfind.service;

import org.idubinov.termfind.models.Entry;
import org.idubinov.termfind.models.Term;
import org.idubinov.termfind.repositories.CorpusRepository;
import org.idubinov.termfind.repositories.EntryRepository;
import org.idubinov.termfind.repositories.PageRepository;
import org.idubinov.termfind.repositories.TermRepository;
import org.idubinov.termfind.util.DefinitionDetector;
import org.idubinov.termfind.util.TermNormalizer;
import org.idubinov.termfind.util.TextCleaner;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class SearchService {
    private static final int CANDIDATE_LIMIT = 300;

    private final TermRepository terms;
    private final EntryRepository entries;
    private final PageRepository pages;
    private final CorpusRepository corpus;
    private final DefinitionDetector detector = new DefinitionDetector();

    public SearchService(TermRepository terms, EntryRepository entries, PageRepository pages,
                         CorpusRepository corpus) {
        this.terms = terms;
        this.entries = entries;
        this.pages = pages;
        this.corpus = corpus;
    }

    @Transactional
    public List<Entry> search(String query) {
        if (query == null || query.length() > 200) return List.of();
        String normalized = TermNormalizer.normalize(query);
        if (normalized.isEmpty()) return List.of();

        long revision = corpus.revision().documents();
        var state = terms.searchState(normalized).orElse(null);
        if (state == null || !state.getFinalized() && state.getIndexedRevision() < revision) {
            if (state == null) corpus.ensureTerm(query.strip(), normalized);
            Term term = terms.lockByNormalizedForm(normalized).orElseThrow();
            if (!term.isFinalized() && term.getIndexedRevision() < revision) {
                materialize(query, normalized, term);
                term.setIndexedRevision(revision);
                term.setSummary(null);
            }
        }
        return entries.findWithBookByTermNormalizedForm(normalized);
    }

    private void materialize(String query, String normalized, Term term) {
        for (var page : pages.findSearchCandidates(query, CANDIDATE_LIMIT)) {
            long bookId = page.getBook().getId();
            int number = page.getPageNumber();
            String text = page.getCleanedText();
            for (var candidate : detector.detect(text, number)) {
                if (TermNormalizer.normalize(candidate.term()).contains(normalized)) {
                    corpus.addEntry(term.getId(), bookId, number, "DEFINITION", candidate.definition());
                }
            }

            for (String sentence : TextCleaner.sentences(text)) {
                if (TermNormalizer.normalize(sentence).contains(normalized)) {
                    corpus.addEntry(term.getId(), bookId, number, "MENTION", sentence.strip());
                    break;
                }
            }
        }
    }
}
