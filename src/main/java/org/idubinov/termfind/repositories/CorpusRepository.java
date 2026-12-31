package org.idubinov.termfind.repositories;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class CorpusRepository {
    public record Revision(long documents, long presentation) {}

    private final JdbcClient jdbc;

    public CorpusRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Revision revision() {
        return jdbc.sql("select documents, presentation from corpus_revision")
                .query((row, i) -> new Revision(row.getLong(1), row.getLong(2))).single();
    }

    public void documentsChanged() {
        jdbc.sql("update corpus_revision set documents = documents + 1, presentation = presentation + 1")
                .update();
    }

    public void presentationChanged() {
        jdbc.sql("update corpus_revision set presentation = presentation + 1").update();
    }

    public void lockUpload(String hash) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:hash, 0))")
                .param("hash", hash).query((row, i) -> true).single();
    }

    public void ensureTerm(String display, String normalized) {
        jdbc.sql("""
                insert into terms (display_form, normalized_form, finalized, is_verified, upvotes, downvotes)
                values (:display, :normalized, false, false, 0, 0)
                on conflict (normalized_form) do nothing
                """).param("display", display).param("normalized", normalized).update();
    }

    private String limitText(String text) {
        String clean = text.replace("\0", "");
        return clean.length() <= 4000 ? clean : clean.substring(0, clean.offsetByCodePoints(0,
                Math.min(4000, clean.codePointCount(0, clean.length()))));
    }

    public void addEntry(long term, long book, int page, String type, String text) {
        jdbc.sql("""
                insert into entries (term_id, book_id, page_number, entry_type, text, approved)
                values (:term, :book, :page, :type, :text, false)
                on conflict do nothing
                """).param("term", term).param("book", book).param("page", page)
                .param("type", type).param("text", limitText(text)).update();
    }
}
