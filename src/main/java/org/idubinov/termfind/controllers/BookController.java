package org.idubinov.termfind.controllers;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.idubinov.termfind.service.SubjectService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import org.idubinov.termfind.models.Book;
import org.idubinov.termfind.repositories.BookRepository;
import org.idubinov.termfind.repositories.IndexingJobRepository;
import org.idubinov.termfind.service.BookService;
import org.idubinov.termfind.service.UploadStorage;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/api")
public class BookController {
    public record BookView(long id, String title, String author, Integer year, int totalPages) {
        static BookView from(Book book) {
            return new BookView(book.getId(), book.getTitle(), book.getAuthor(), book.getYear(), book.getTotalPages());
        }
    }

    public record BooksPage(List<BookView> items, boolean hasNext) {}
    public record RequestView(long id, String status, String title) {}
    public record Rejection(@Size(max = 255) String comment) {}

    private final BookRepository books;
    private final IndexingJobRepository jobs;
    private final BookService requests;
    private final UploadStorage storage;
    private final SubjectService subjects;

    public BookController(BookRepository books, IndexingJobRepository jobs, BookService requests, UploadStorage storage, SubjectService subjects) {
        this.books = books;
        this.jobs = jobs;
        this.requests = requests;
        this.storage = storage;
        this.subjects = subjects;
    }

    @GetMapping("/books")
    BooksPage books(@RequestParam(defaultValue = "0") @Min(0) @Max(10000) int page,
                    @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        var found = books.findAll(PageRequest.of(page, size, Sort.by("id")));
        return new BooksPage(found.getContent().stream().map(BookView::from).toList(), found.hasNext());
    }

    @GetMapping("/books/{id}")
    BookView book(@PathVariable @Positive long id) {
        return BookView.from(books.findById(id).orElseThrow(() -> new NoSuchElementException("Book not found")));
    }

    @GetMapping("/subjects")
    List<SubjectService.SubjectView> subjects() {
        return subjects.listWithBookCounts();
    }

    @PostMapping(value = "/book-requests", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @SecurityRequirement(name = "admin")
    @ApiResponse(responseCode = "201", description = "Book request created")
    ResponseEntity<RequestView> upload(@RequestPart MultipartFile file, @RequestParam @Positive long subjectId)
            throws IOException {
        if (file.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "PDF is required");
        Path path = storage.allocate();
        boolean retained = false;
        try (var input = file.getInputStream()) {
            storage.copy(input, path);
            var outcome = requests.createRequest(0L, subjectId, path, file.getOriginalFilename());
            if (!outcome.ok()) {
                throw new ResponseStatusException(outcome.status(), outcome.message());
            }
            retained = true;
            return ResponseEntity.status(HttpStatus.CREATED).body(new RequestView(
                    outcome.request().getId(), outcome.request().getStatus().name(), outcome.request().getTitle()));
        } finally {
            if (!retained) Files.deleteIfExists(path);
        }
    }

    @PostMapping("/book-requests/{id}/approve")
    @SecurityRequirement(name = "admin")
    @ApiResponse(responseCode = "202", description = "Book accepted for background indexing")
    ResponseEntity<IndexingJobRepository.Job> approve(@PathVariable @Positive long id) {
        Book book = requests.approve(id);
        var job = jobs.forBook(book.getId()).orElseThrow();
        return ResponseEntity.accepted().location(URI.create("/api/indexing-jobs/" + job.id())).body(job);
    }

    @GetMapping("/book-requests")
    @SecurityRequirement(name = "admin")
    List<RequestView> pending(@RequestParam(defaultValue = "0") @Min(0) @Max(10000) int page,
                              @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return requests.pendingRequests(page, size).stream().map(request ->
                new RequestView(request.getId(), request.getStatus().name(), request.getTitle())).toList();
    }

    @PostMapping("/book-requests/{id}/reject")
    @SecurityRequirement(name = "admin")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void reject(@PathVariable @Positive long id, @Valid @RequestBody(required = false) Rejection rejection) {
        requests.reject(id, rejection == null ? null : rejection.comment());
    }

    @GetMapping("/indexing-jobs")
    @SecurityRequirement(name = "admin")
    List<IndexingJobRepository.Job> jobs(@RequestParam(defaultValue = "0") @Min(0) @Max(10000) int page,
                                       @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return jobs.recent(size, (long) page * size);
    }

    @GetMapping("/indexing-jobs/{id}")
    @SecurityRequirement(name = "admin")
    IndexingJobRepository.Job job(@PathVariable @Positive long id) {
        return jobs.find(id).orElseThrow(() -> new NoSuchElementException("Indexing job not found"));
    }

    @PostMapping("/indexing-jobs/{id}/retry")
    @SecurityRequirement(name = "admin")
    @ApiResponse(responseCode = "202", description = "Failed job queued again")
    ResponseEntity<IndexingJobRepository.Job> retry(@PathVariable @Positive long id) {
        if (!jobs.retry(id)) {
            job(id);
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only failed jobs can be retried");
        }
        return ResponseEntity.accepted().location(URI.create("/api/indexing-jobs/" + id)).body(job(id));
    }
}
