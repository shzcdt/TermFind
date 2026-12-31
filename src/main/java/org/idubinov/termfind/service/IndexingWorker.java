package org.idubinov.termfind.service;

import io.micrometer.core.instrument.MeterRegistry;
import org.idubinov.termfind.repositories.BookRepository;
import org.idubinov.termfind.repositories.IndexingJobRepository;
import org.idubinov.termfind.util.PdfTextExtractor;
import org.idubinov.termfind.util.DefinitionDetector;
import org.idubinov.termfind.util.TermNormalizer;
import org.idubinov.termfind.util.TocExtractor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

@Component
public class IndexingWorker {
    public record Finished(long jobId, String title, int totalPages) {}

    private static final Logger log = LoggerFactory.getLogger(IndexingWorker.class);
    private final IndexingJobRepository jobs;
    private final BookRepository books;
    private final IndexingPublisher publisher;
    private final MeterRegistry meters;
    private final ApplicationEventPublisher events;
    private final boolean enabled;
    private final DefinitionDetector detector = new DefinitionDetector();
    private final PdfTextExtractor extractor = new PdfTextExtractor();

    public IndexingWorker(IndexingJobRepository jobs, BookRepository books, IndexingPublisher publisher,
                          MeterRegistry meters, ApplicationEventPublisher events,
                          @Value("${termfind.indexing.enabled}") boolean enabled) {
        this.jobs = jobs;
        this.books = books;
        this.publisher = publisher;
        this.meters = meters;
        this.events = events;
        this.enabled = enabled;
        for (String status : new String[]{"PENDING", "RUNNING", "COMPLETED", "FAILED"}) {
            meters.gauge("termfind.indexing.jobs", java.util.List.of(io.micrometer.core.instrument.Tag.of("status", status)),
                    jobs, repository -> repository.count(status));
        }
    }

    @Scheduled(fixedDelayString = "${termfind.indexing.poll-ms:1000}")
    public void poll() {
        if (enabled) runOnce();
    }

    public void runOnce() {
        jobs.claim().ifPresent(this::process);
    }

    private void process(IndexingJobRepository.Claim claim) {
        Finished finished;
        try {
            var book = books.findById(claim.bookId()).orElseThrow();
            var file = Path.of(book.getPdfPath()).toFile();
            var text = extractor.extract(file);
            String toc = null;
            try {
                toc = TocExtractor.extractToJson(file);
            } catch (IOException e) {
                log.warn("Cannot extract TOC for job {}", claim.id(), e);
            }
            if (!publisher.publish(claim, text, toc, definitions(text))) return;
            finished = new Finished(claim.id(), book.getTitle(), text.totalPages());
        } catch (Exception e) {
            log.warn("Indexing attempt failed for job {}", claim.id(), e);
            meters.counter("termfind.indexing.errors").increment();
            jobs.fail(claim, "PDF processing failed");
            return;
        }
        events.publishEvent(finished);
    }

    private List<IndexingPublisher.Definition> definitions(PdfTextExtractor.BookText book) {
        var definitions = new ArrayList<IndexingPublisher.Definition>();
        for (var page : book.pages()) {
            for (var candidate : detector.detect(page.text(), page.pageNumber())) {
                String normalized = TermNormalizer.normalize(candidate.term());
                if (normalized.isEmpty()) continue;
                if (definitions.size() == 10_000) return definitions;
                definitions.add(new IndexingPublisher.Definition(normalized, candidate.term(),
                        page.pageNumber(), candidate.definition()));
            }
        }
        return definitions;
    }
}
