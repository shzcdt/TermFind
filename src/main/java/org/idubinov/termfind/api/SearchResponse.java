package org.idubinov.termfind.api;

import org.idubinov.termfind.models.Entry;
import java.util.List;

public record SearchResponse(String term, int found, int filteredOut, long elapsedMs,
                             int page, int size, boolean hasNext, List<Occurrence> results) {
    public record Occurrence(long id, Entry.EntryType type, boolean approved, int page, String book, String text) {
        public static Occurrence from(Entry entry) {
            return new Occurrence(entry.getId(), entry.getType(), entry.isApproved(), entry.getPageNumber(),
                    entry.getBook().getTitle(), entry.getText());
        }
    }
}
