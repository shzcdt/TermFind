package org.idubinov.termfind.service;

import org.idubinov.termfind.models.Entry;
import org.idubinov.termfind.models.Term;
import org.idubinov.termfind.repositories.EntryRepository;
import org.idubinov.termfind.repositories.CorpusRepository;
import org.idubinov.termfind.repositories.TermRepository;
import org.idubinov.termfind.util.EntryScorer;
import org.idubinov.termfind.util.TermNormalizer;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
@Transactional(readOnly = true)
public class EntryService {

    private final EntryRepository entryRepository;
    private final TermRepository termRepository;

    private final CorpusRepository corpus;
    private final SearchService search;

    @Autowired
    public EntryService(EntryRepository entryRepository, TermRepository termRepository,
                        CorpusRepository corpus, SearchService search) {
        this.entryRepository = entryRepository;
        this.termRepository = termRepository;
        this.corpus = corpus;
        this.search = search;
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<Entry> findNotApprovedEntriesByTerm(String query) {
        return search.search(query).stream().filter(entry -> !entry.isApproved()).toList();
    }

    /** Reuse the current corpus snapshot for Telegram callbacks, Word and LLM evidence. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<Entry> presentable(String query) {
        return presentable(search.search(query));
    }

    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    public List<Entry> presentable(List<Entry> all) {
        Map<String, Entry> deduped = new LinkedHashMap<>();
        for (Entry e : all.stream().sorted(Comparator.comparing(Entry::isApproved).reversed()).toList()) {
            if (!EntryScorer.passesFilter(e.getText())) continue;
            deduped.putIfAbsent(EntryScorer.dedupKey(e.getText()), e);
        }

        return deduped.values().stream()
                .sorted(Comparator
                        .comparing(Entry::isApproved).reversed()  // approved первыми
                        .thenComparing(e -> e.getType() == Entry.EntryType.DEFINITION ? 0 : 1) // определения выше упоминаний
                        .thenComparing(e -> -EntryScorer.score(e.getText(),
                                e.getType() == Entry.EntryType.DEFINITION))
                        .thenComparing(Entry::getPageNumber)
                        .thenComparing(Entry::getId, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    /** Аппрув отдельного вхождения. Их может быть несколько — до финализации термина. */
    @Transactional
    public boolean approveEntry(Long id) {
        return entryRepository.findById(id).map(entry -> {
            Term term = termRepository.lockById(entry.getTerm().getId()).orElseThrow();
            if (term.isFinalized()) {
                return false; // финализированный термин изменять нельзя
            }
            if (!entry.isApproved()) {
                entry.setApproved(true);
                term.setSummary(null);
                corpus.presentationChanged();
            }
            return true;
        }).orElse(false);
    }

    /**
     * Финализация термина: закрепляем аппрувнутые вхождения, все неподтвержденные удаляем.
     * После этого термин «запомнен» — аппрувы и индексация для него больше не выполняются.
     */
    @Transactional
    public boolean finalizeTerm(Long termId) {
        return termRepository.lockById(termId).map(term -> {
            entryRepository.deleteByTermIdAndApprovedFalse(termId);
            term.setFinalized(true);
            term.setSummary(null);
            corpus.presentationChanged();
            return true;
        }).orElse(false);
    }

    public Optional<Entry> findEntryWithBook(Long id) {
        return entryRepository.findWithBookById(id);
    }

    public Optional<Term> findTermById(Long id) {
        return termRepository.findById(id);
    }

    public Optional<Term> findTermByQuery(String query) {
        return termRepository.findByNormalizedForm(TermNormalizer.normalize(query));
    }
}
