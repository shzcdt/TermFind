package org.idubinov.termfind.service;

import org.idubinov.termfind.repositories.BookRepository;
import org.idubinov.termfind.repositories.CorpusRepository;
import org.idubinov.termfind.repositories.IndexingJobRepository;
import org.idubinov.termfind.util.PdfTextExtractor;
import org.idubinov.termfind.util.TextCleaner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class IndexingPublisher {
    public record Definition(String normalized, String display, int page, String text) {}
    private record IndexedTerm(long id, boolean finalized) {}

    private final BookRepository books;
    private final CorpusRepository corpus;
    private final IndexingJobRepository jobs;
    private final JdbcTemplate jdbc;
    private final JdbcClient queries;

    public IndexingPublisher(BookRepository books, CorpusRepository corpus,
                             IndexingJobRepository jobs, JdbcTemplate jdbc, JdbcClient queries) {
        this.books = books;
        this.corpus = corpus;
        this.jobs = jobs;
        this.jdbc = jdbc;
        this.queries = queries;
    }

    @Transactional(timeout = 60)
    public boolean publish(IndexingJobRepository.Claim claim, PdfTextExtractor.BookText text, String toc, List<Definition> definitions) {
        if (!jobs.ownsLease(claim)) return false;

        var book = books.findById(claim.bookId()).orElseThrow();
        var pages = text.pages().stream().filter(page -> !page.isEmpty()).toList();
        jdbc.batchUpdate("""
                insert into pages (book_id, page_number, cleaned_text) values (?, ?, ?)
                on conflict (book_id, page_number) do nothing
                """, pages, 50, (statement, page) -> {
            statement.setLong(1, claim.bookId());
            statement.setInt(2, page.pageNumber());
            statement.setString(3, TextCleaner.clean(page.text()).replace("\0", ""));
        });
        publishDefinitions(claim.bookId(), definitions);
        book.setTotalPages(text.totalPages());
        if (toc != null) book.setToc(toc);
        corpus.documentsChanged();
        jobs.complete(claim);
        return true;
    }

    private void publishDefinitions(long bookId, List<Definition> definitions) {
        if (definitions.isEmpty()) return;
        var utf8 = java.nio.charset.StandardCharsets.UTF_8;
        var displays = new TreeMap<String, String>((a, b) ->
                java.util.Arrays.compareUnsigned(a.getBytes(utf8), b.getBytes(utf8)));
        for (Definition definition : definitions) displays.putIfAbsent(definition.normalized(), definition.display());
        jdbc.batchUpdate("""
                insert into terms (display_form, normalized_form, finalized, is_verified, upvotes, downvotes)
                values (?, ?, false, false, 0, 0) on conflict (normalized_form) do nothing
                """, new ArrayList<>(displays.entrySet()), 100, (statement, display) -> {
            statement.setString(1, display.getValue());
            statement.setString(2, display.getKey());
        });

        var terms = new java.util.HashMap<String, IndexedTerm>();
        queries.sql("""
                select id, normalized_form, finalized from terms
                where normalized_form in (:keys) order by normalized_form collate "C" for update
                """).param("keys", List.copyOf(displays.keySet())).query((row, i) -> {
            terms.put(row.getString("normalized_form"), new IndexedTerm(row.getLong("id"), row.getBoolean("finalized")));
            return true;
        }).list();
        var pending = definitions.stream().filter(definition -> !terms.get(definition.normalized()).finalized()).toList();
        jdbc.batchUpdate("""
                insert into entries (term_id, book_id, page_number, entry_type, text, approved)
                values (?, ?, ?, 'DEFINITION', ?, false) on conflict do nothing
                """, pending, 100, (statement, definition) -> {
            statement.setLong(1, terms.get(definition.normalized()).id());
            statement.setLong(2, bookId);
            statement.setInt(3, definition.page());
            statement.setString(4, definition.text().replace("\0", ""));
        });
    }
}
