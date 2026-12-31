package org.idubinov.termfind.service;

import org.idubinov.termfind.models.Book;
import org.idubinov.termfind.models.BookRequest;
import org.idubinov.termfind.models.BookSubject;
import org.idubinov.termfind.models.Subject;
import org.idubinov.termfind.repositories.BookRepository;
import org.idubinov.termfind.repositories.CorpusRepository;
import org.idubinov.termfind.repositories.IndexingJobRepository;
import org.idubinov.termfind.repositories.BookRequestRepository;
import org.idubinov.termfind.repositories.BookSubjectRepository;
import org.idubinov.termfind.repositories.SubjectRepository;
import org.idubinov.termfind.util.PdfTextExtractor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.Semaphore;

/**
 * Конвейер книг: заявка (дедуп по SHA-256 + проверка на скан) → одобрение админом
 * → фоновое извлечение: текст страниц в pages, definition-кандидаты в entries,
 * оглавление в books.toc.
 */
@Service
public class BookService {
    public static final class RequestConflict extends RuntimeException {
        public RequestConflict(String message) {
            super(message);
        }
    }


    private static final Logger log = LoggerFactory.getLogger(BookService.class);
    /** Из первой трёх страниц: меньше символов — перед нами скан без текстового слоя. */
    private static final int SCAN_CHECK_MIN_CHARS = 100;
    private static final int SCAN_CHECK_PAGES = 3;

    public record RequestOutcome(boolean ok, String message, BookRequest request, String subjectName, HttpStatus status) {
    }

    private final BookRepository bookRepository;
    private final BookRequestRepository bookRequestRepository;
    private final BookSubjectRepository bookSubjectRepository;
    private final SubjectRepository subjectRepository;
    private final CorpusRepository corpus;
    private final IndexingJobRepository jobs;
    private final PdfTextExtractor pdfTextExtractor = new PdfTextExtractor();
    private final Semaphore preflightSlots = new Semaphore(2);

    public BookService(BookRepository bookRepository, BookRequestRepository bookRequestRepository,
                       BookSubjectRepository bookSubjectRepository, SubjectRepository subjectRepository,
                       CorpusRepository corpus, IndexingJobRepository jobs) {
        this.bookRepository = bookRepository;
        this.bookRequestRepository = bookRequestRepository;
        this.bookSubjectRepository = bookSubjectRepository;
        this.subjectRepository = subjectRepository;
        this.corpus = corpus;
        this.jobs = jobs;
    }

    /** Заявка на книгу: дедуп по хешу, проверка «не скан», сохранение в book_requests. */
    @Transactional
    public RequestOutcome createRequest(long userTelegramId, long subjectId, Path pdfPath, String displayFileName) {
        String hash;
        try {
            if (Files.size(pdfPath) > PdfTextExtractor.MAX_BYTES) {
                return new RequestOutcome(false, "Файл больше 20 МБ", null, null, HttpStatus.PAYLOAD_TOO_LARGE);
            }
            hash = sha256(pdfPath);
        } catch (IOException e) {
            return new RequestOutcome(false, "Не удалось прочитать файл", null, null, HttpStatus.BAD_REQUEST);
        }

        if (bookRepository.findByFileHash(hash).isPresent()) {
            return new RequestOutcome(false, "Эта книга уже есть в базе 📚", null, null, HttpStatus.CONFLICT);
        }
        if (bookRequestRepository.existsByFileHashAndStatus(hash, BookRequest.Status.PENDING)) {
            return new RequestOutcome(false, "Такая книга уже на рассмотрении ⏳", null, null, HttpStatus.CONFLICT);
        }

        if (!preflightSlots.tryAcquire()) {
            return new RequestOutcome(false, "Сервис проверки PDF занят", null, null, HttpStatus.SERVICE_UNAVAILABLE);
        }
        PdfTextExtractor.BookText bookText;
        try {
            bookText = pdfTextExtractor.extract(pdfPath.toFile(), SCAN_CHECK_PAGES);
        } catch (Exception e) {
            log.warn("Не удалось распарсить PDF от пользователя {}: {}", userTelegramId, e.getMessage());
            return new RequestOutcome(false, "Файл не читается как PDF 😕", null, null, HttpStatus.UNPROCESSABLE_ENTITY);
        } finally {
            preflightSlots.release();
        }
        int firstPagesChars = bookText.pages().stream()
                .limit(SCAN_CHECK_PAGES)
                .mapToInt(p -> p.text() == null ? 0 : p.text().length())
                .sum();
        if (firstPagesChars < SCAN_CHECK_MIN_CHARS) {
            return new RequestOutcome(false, "Похоже, это скан без текстового слоя — пока не поддерживается 🙈", null, null, HttpStatus.UNPROCESSABLE_ENTITY);
        }

        Subject subject = subjectRepository.findById(subjectId).orElse(null);
        if (subject == null) {
            return new RequestOutcome(false, "Предмет не найден", null, null, HttpStatus.NOT_FOUND);
        }

        corpus.lockUpload(hash);
        if (bookRepository.findByFileHash(hash).isPresent()
                || bookRequestRepository.existsByFileHashAndStatus(hash, BookRequest.Status.PENDING)) {
            return new RequestOutcome(false, "Эта книга уже загружена", null, null, HttpStatus.CONFLICT);
        }

        BookRequest request = new BookRequest(userTelegramId, subject, hash,
                pdfPath.toString(), sanitizeTitle(displayFileName));
        bookRequestRepository.save(request);
        return new RequestOutcome(true,
                "✅ Заявка отправлена админу — после одобрения книга появится в поиске",
                request, subject.getName(), HttpStatus.CREATED);
    }

    /** Одобрение: заявка → books + связь с предметом. Извлечение запускается отдельно (фон). */
    @Transactional
    public Book approve(Long requestId) {
        BookRequest request = bookRequestRepository.lockById(requestId)
                .orElseThrow(() -> new NoSuchElementException("Заявка не найдена"));
        if (request.getStatus() != BookRequest.Status.PENDING) {
            throw new RequestConflict("Заявка уже обработана");
        }
        corpus.lockUpload(request.getFileHash());
        request.setStatus(BookRequest.Status.APPROVED);

        Book book = new Book(sanitizeTitle(request.getTitle()), request.getPdfPath(), 0);
        book.setFileHash(request.getFileHash());
        book.setAuthor(request.getAuthor());
        book.setUploadedBy(request.getUserTelegramId());
        bookRepository.save(book);
        bookSubjectRepository.save(new BookSubject(book, request.getSubject()));
        jobs.enqueue(book.getId());
        return book;
    }

    @Transactional
    public BookRequest reject(Long requestId, String comment) {
        BookRequest request = bookRequestRepository.lockById(requestId)
                .orElseThrow(() -> new NoSuchElementException("Заявка не найдена"));
        if (request.getStatus() != BookRequest.Status.PENDING) {
            throw new RequestConflict("Заявка уже обработана");
        }
        request.setStatus(BookRequest.Status.REJECTED);
        request.setAdminComment(comment);
        return request;
    }

    @Transactional(readOnly = true)
    public List<BookRequest> pendingRequests() {
        return bookRequestRepository.findByStatusOrderByIdAsc(BookRequest.Status.PENDING);
    }

    @Transactional(readOnly = true)
    public List<BookRequest> pendingRequests(int page, int size) {
        return bookRequestRepository.findByStatusOrderByIdAsc(BookRequest.Status.PENDING, PageRequest.of(page, size));
    }

    private String sanitizeTitle(String title) {
        if (title == null || title.isBlank()) return "book.pdf";
        String clean = title.replaceAll("\\p{Cntrl}", "").strip();
        return clean.isBlank() ? "book.pdf" : clean.substring(0, clean.offsetByCodePoints(0,
                Math.min(255, clean.codePointCount(0, clean.length()))));
    }

    private static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
