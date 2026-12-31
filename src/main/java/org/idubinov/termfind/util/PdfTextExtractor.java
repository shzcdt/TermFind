package org.idubinov.termfind.util;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

import java.io.File;
import java.io.IOException;
import java.io.Writer;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Bounded, page-by-page extraction with disk-backed PDFBox scratch storage. */
public class PdfTextExtractor {
    public static final long MAX_BYTES = 20L * 1024 * 1024;
    private static final int MAX_PAGES = 1000;
    private static final int MAX_PAGE_CHARS = 100_000;
    private static final int MAX_BOOK_CHARS = 4_000_000;
    private static final Duration BUDGET = Duration.ofMinutes(2);

    public record PageText(int pageNumber, String text) {
        public boolean isEmpty() {
            return text == null || text.isBlank();
        }
    }

    public record BookText(int totalPages, List<PageText> pages) {}

    public BookText extract(File file) throws IOException {
        return extract(file, MAX_PAGES);
    }

    public BookText extract(File file, int pagesToRead) throws IOException {
        if (Files.size(file.toPath()) > MAX_BYTES) throw new IOException("PDF exceeds the file size limit");

        long started = System.nanoTime();
        try (PDDocument document = Loader.loadPDF(file, IOUtils.createTempFileOnlyStreamCache())) {
            int totalPages = document.getNumberOfPages();
            if (totalPages > MAX_PAGES) throw new IOException("PDF exceeds the page limit");
            List<PageText> pages = new ArrayList<>();
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            int remaining = MAX_BOOK_CHARS;

            for (int page = 1; page <= Math.min(totalPages, pagesToRead); page++) {
                if (System.nanoTime() - started > BUDGET.toNanos() || Thread.currentThread().isInterrupted()) {
                    throw new IOException("PDF extraction deadline exceeded");
                }
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                var output = new BoundedWriter(Math.min(MAX_PAGE_CHARS, remaining));
                stripper.writeText(document, output);
                remaining -= output.text.length();
                pages.add(new PageText(page, output.text.toString()));
            }
            return new BookText(totalPages, pages);
        }
    }

    private static final class BoundedWriter extends Writer {
        private final StringBuilder text = new StringBuilder();
        private final int limit;

        private BoundedWriter(int limit) {
            this.limit = limit;
        }

        @Override
        public void write(char[] chars, int offset, int length) throws IOException {
            if (length > limit - text.length()) throw new IOException("PDF exceeds the text limit");
            text.append(chars, offset, length);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    }
}
