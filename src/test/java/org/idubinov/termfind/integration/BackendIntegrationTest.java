package org.idubinov.termfind.integration;

import jakarta.persistence.EntityManagerFactory;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.hibernate.SessionFactory;
import org.flywaydb.core.Flyway;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.idubinov.termfind.repositories.CorpusRepository;
import org.idubinov.termfind.repositories.IndexingJobRepository;
import org.idubinov.termfind.service.BookService;
import org.idubinov.termfind.service.IndexingPublisher;
import org.idubinov.termfind.service.IndexingWorker;
import org.idubinov.termfind.service.LlmAnswerCache;
import org.idubinov.termfind.service.RedisCache;
import org.idubinov.termfind.service.SearchQueryService;
import org.idubinov.termfind.util.PdfTextExtractor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.idubinov.termfind.SpringBootAppApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class BackendIntegrationTest {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Container
    static final GenericContainer<?> redis = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);

    private static ConfigurableApplicationContext context;
    @TempDir static Path uploads;

    @BeforeAll
    static void startApp() {
        context = new SpringApplicationBuilder(SpringBootAppApplication.class).run(
                "--server.port=0", "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.data.redis.url=redis://" + redis.getHost() + ":" + redis.getMappedPort(6379),
                "--bot.token=", "--llm.api-key=", "--termfind.admin.token=integration-only",
                "--termfind.upload-dir=" + uploads,
                "--termfind.indexing.enabled=false", "--spring.jpa.properties.hibernate.generate_statistics=true",
                "--logging.level.org.hibernate.engine.internal.StatisticalLoggingSessionEventListener=OFF");
    }

    @AfterAll
    static void stopApp() {
        if (context != null) context.close();
    }

    private int port;
    private JdbcClient jdbc;
    private JsonMapper json;
    private BookService books;
    private IndexingJobRepository jobs;
    private IndexingPublisher publisher;
    private IndexingWorker worker;
    private SearchQueryService search;
    private LlmAnswerCache llm;
    private RedisCache cache;
    private CorpusRepository corpus;
    private TransactionTemplate transactions;
    private EntityManagerFactory entityManager;
    private io.micrometer.core.instrument.MeterRegistry meters;
    @TempDir Path temp;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void reset() {
        port = ((WebServerApplicationContext) context).getWebServer().getPort();
        jdbc = context.getBean(JdbcClient.class);
        json = context.getBean(JsonMapper.class);
        books = context.getBean(BookService.class);
        jobs = context.getBean(IndexingJobRepository.class);
        publisher = context.getBean(IndexingPublisher.class);
        worker = context.getBean(IndexingWorker.class);
        search = context.getBean(SearchQueryService.class);
        llm = context.getBean(LlmAnswerCache.class);
        cache = context.getBean(RedisCache.class);
        corpus = context.getBean(CorpusRepository.class);
        transactions = context.getBean(TransactionTemplate.class);
        entityManager = context.getBean(EntityManagerFactory.class);
        meters = context.getBean(io.micrometer.core.instrument.MeterRegistry.class);
        jdbc.sql("truncate books, subjects, terms, llm_cache restart identity cascade").update();
        corpus.documentsChanged();
    }

    @Test
    void searchApiPaginatesAndEnforcesAdminAccess() throws Exception {
        assertEquals(400, request("GET", "/api/terms/search?term=%20", false).statusCode());
        assertEquals(400, request("GET", "/api/terms/search?term=tensor&size=101", false).statusCode());
        assertEquals(401, request("POST", "/api/moderation/approve/1", false).statusCode());
        assertEquals(401, request("GET", "/api/indexing-jobs", false).statusCode());
        assertEquals(404, request("GET", "/api/indexing-jobs/999", true).statusCode());
        assertEquals(404, request("POST", "/api/book-requests/999/approve", true).statusCode());
        assertEquals(200, request("GET", "/actuator/health/readiness", false).statusCode());
        assertEquals(200, request("GET", "/v3/api-docs", false).statusCode());

        addPages();
        var first = request("GET", "/api/terms/search?term=tensor&size=1", false);
        assertEquals(200, first.statusCode(), first.body());
        var firstJson = json.readTree(first.body());
        assertEquals(2, firstJson.path("found").asInt());
        assertTrue(firstJson.path("hasNext").asBoolean());
        long firstId = firstJson.path("results").get(0).path("id").asLong();
        var second = json.readTree(request("GET", "/api/terms/search?term=tensor&size=1&page=1", false).body());
        long secondId = second.path("results").get(0).path("id").asLong();
        assertNotEquals(firstId, secondId);
        assertFalse(second.path("hasNext").asBoolean());
        assertEquals(200, request("POST", "/api/moderation/approve/" + secondId, true).statusCode());

        var refreshed = json.readTree(request("GET", "/api/terms/search?term=tensor&size=1", false).body());
        assertEquals(secondId, refreshed.path("results").get(0).path("id").asLong());
        assertTrue(refreshed.path("results").get(0).path("approved").asBoolean());
    }

    @Test
    void documentPublicationInvalidatesNegativeSearchAndLlmCache() {
        assertEquals(0, search.search("tensor", 0, 20).found());
        AtomicInteger calls = new AtomicInteger();
        llm.resolve("fake-model", "test", "prompt", () -> "answer-" + calls.incrementAndGet());
        assertTrue(llm.resolve("fake-model", "test", "prompt", () -> "answer-" + calls.incrementAndGet()).hit());
        addPages();
        assertEquals(2, search.search("tensor", 0, 20).found());
        assertEquals("answer-2", llm.resolve("fake-model", "test", "prompt",
                () -> "answer-" + calls.incrementAndGet()).value());
    }

    @Test
    void apiLoadsBookAndTermWithoutNPlusOne() {
        addPages();
        search.search("tensor", 0, 20);
        var statistics = entityManager.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        assertEquals(2, search.search("tensor", 0, 1).found());
        assertEquals(0, statistics.getEntityFetchCount());
        assertEquals(2, statistics.getPrepareStatementCount());
    }

    @Test
    void concurrentRequestsProduceOneBookJobAndPage() throws Exception {
        long subject = subject();
        Path pdf = pdf();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { start.await(); return books.createRequest(1, subject, pdf, "physics.pdf"); });
            var b = pool.submit(() -> { start.await(); return books.createRequest(2, subject, pdf, "physics.pdf"); });
            start.countDown();
            var first = a.get();
            var second = b.get();
            assertNotEquals(first.ok(), second.ok());
            long request = (first.ok() ? first : second).request().getId();
            var accepted = request("POST", "/api/book-requests/" + request + "/approve", true);
            assertEquals(202, accepted.statusCode(), accepted.body());
            assertEquals(409, request("POST", "/api/book-requests/" + request + "/approve", true).statusCode());

            var workerA = pool.submit(worker::runOnce);
            var workerB = pool.submit(worker::runOnce);
            workerA.get();
            workerB.get();
            assertEquals(1L, count("books"));
            assertEquals(1L, count("indexing_jobs"));
            assertEquals(1L, count("pages"));
            assertEquals("COMPLETED", jobs.recent(1, 0).getFirst().status());
        }
    }

    @Test
    void concurrentColdSearchesMaterializeOnlyOneOccurrencePerPage() throws Exception {
        addPages();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { start.await(); return search.search("tensor", 0, 1); });
            var b = pool.submit(() -> { start.await(); return search.search("tensor", 0, 2); });
            start.countDown();
            assertEquals(2, a.get().found());
            assertEquals(2, b.get().found());
        }
        assertEquals(1L, count("terms"));
        assertEquals(2L, count("entries"));
    }

    @Test
    void adminCanUploadAndRejectPdfThroughHttp() throws Exception {
        long subject = subject();
        String boundary = "termfind-integration-boundary";
        var body = HttpRequest.BodyPublishers.concat(
                HttpRequest.BodyPublishers.ofString("--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"file\"; filename=\"physics.pdf\"\r\n"
                        + "Content-Type: application/pdf\r\n\r\n"),
                HttpRequest.BodyPublishers.ofFile(pdf()),
                HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"));
        var upload = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/book-requests?subjectId=" + subject))
                .header("Authorization", "Bearer integration-only")
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(body).build();
        var result = http.send(upload, HttpResponse.BodyHandlers.ofString());
        assertEquals(201, result.statusCode(), result.body());
        long id = json.readTree(result.body()).path("id").asLong();
        assertTrue(id > 0);
        assertEquals(200, request("GET", "/api/book-requests", true).statusCode());
        assertEquals(204, request("POST", "/api/book-requests/" + id + "/reject", true).statusCode());
        assertEquals(409, request("POST", "/api/book-requests/" + id + "/approve", true).statusCode());
        assertEquals(0, count("books"));
    }

    @Test
    void flywayAdoptsLegacySchemaAndRepairsDuplicateOccurrences() throws Exception {
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("create schema legacy_test");
            statement.execute("set search_path to legacy_test");
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/migration/V1__original_schema.sql"));
            statement.execute("alter table entries alter column llm_score type real");
            statement.execute("insert into books (title, pdf_path, total_pages) values ('Legacy', 'books/old.pdf', 2)");
            statement.execute("insert into terms (display_form, normalized_form) values ('field', 'field')");
            statement.execute("""
                    insert into entries (term_id, book_id, page_number, text, entry_type, approved)
                    values (1, 1, 1, 'The same description', 'MENTION', false),
                           (1, 1, 1, 'The same description', 'MENTION', true)
                    """);

            Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                    .schemas("legacy_test").baselineOnMigrate(true).load().migrate();
            try (var rows = statement.executeQuery("select approved from entries")) {
                assertTrue(rows.next());
                assertTrue(rows.getBoolean(1));
                assertFalse(rows.next());
            }
            try (var rows = statement.executeQuery("select status from indexing_jobs where book_id = 1")) {
                assertTrue(rows.next());
                assertEquals("PENDING", rows.getString(1));
            }
        }
    }

    @Test
    void expiredLeaseCanBeReclaimedAndStaleWorkerCannotPublish() {
        long book = book();
        jobs.enqueue(book);
        var stale = jobs.claim().orElseThrow();
        jdbc.sql("update indexing_jobs set lease_until = now() - interval '1 second'").update();
        var current = jobs.claim().orElseThrow();
        assertNotEquals(stale.token(), current.token());
        var text = new PdfTextExtractor.BookText(1,
                List.of(new PdfTextExtractor.PageText(1, "A tensor measures material properties.")));
        assertFalse(publisher.publish(stale, text, null, List.of()));
        assertTrue(publisher.publish(current, text, null, List.of()));
        assertFalse(publisher.publish(current, text, null, List.of()));
        assertEquals(1, count("pages"));
    }

    @Test
    void failedJobStopsAfterThreeAttemptsAndCanBeRetried() {
        long job = jobs.enqueue(book());
        for (int attempt = 1; attempt <= 3; attempt++) {
            worker.runOnce();
            var state = jobs.find(job).orElseThrow();
            assertEquals(attempt, state.attempts());
            assertEquals(attempt == 3 ? "FAILED" : "PENDING", state.status());
            jdbc.sql("update indexing_jobs set available_at = now()").update();
        }
        assertTrue(jobs.claim().isEmpty());
        assertTrue(jobs.retry(job));
        assertEquals(0, jobs.find(job).orElseThrow().attempts());
    }

    @Test
    void concurrentCacheMissInvokesLoaderOnce() throws Exception {
        var calls = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(8)) {
            var start = new CountDownLatch(1);
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < 16; i++) {
                tasks.add(pool.submit(() -> {
                    start.await();
                    return cache.getOrLoad("test", "same-key", String.class, Duration.ofMinutes(1),
                            () -> "load-" + calls.incrementAndGet()).value();
                }));
            }
            start.countDown();
            for (var task : tasks) assertEquals("load-1", task.get());
            assertEquals(1, calls.get());
        }
    }

    @Test
    void cacheFallsBackWhenRedisIsUnavailable() {
        var configuration = LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(100)).build();
        var factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", 1), configuration);
        factory.afterPropertiesSet();
        try {
            var offline = new RedisCache(new StringRedisTemplate(factory), json, meters);
            assertEquals("backend response", offline.getOrLoad("test", "offline", String.class, Duration.ofMinutes(1),
                    () -> "backend response").value());
        } finally {
            factory.destroy();
        }
    }

    @Test
    @Tag("benchmark")
    void benchmark() throws Exception {
        new SearchBenchmark(jdbc, context.getBean(StringRedisTemplate.class), corpus,
                transactions, port).run();
    }

    private HttpResponse<String> request(String method, String path, boolean admin) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody()).timeout(Duration.ofSeconds(15));
        if (admin) builder.header("Authorization", "Bearer integration-only");
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private long book() {
        return jdbc.sql("insert into books (title, total_pages) values ('Physics', 0) returning id")
                .query(Long.class).single();
    }

    private long subject() {
        return jdbc.sql("insert into subjects (name) values ('Physics') returning id").query(Long.class).single();
    }

    private void addPages() {
        transactions.executeWithoutResult(status -> {
            long book = book();
            jdbc.sql("""
                    insert into pages (book_id, page_number, cleaned_text) values
                    (:book, 1, 'The elastic tensor describes the relation between stress and strain in this material.'),
                    (:book, 2, 'The inertia tensor relates the angular momentum of a body to its angular velocity.')
                    """).param("book", book).update();
            corpus.documentsChanged();
        });
    }

    private long count(String table) {
        return jdbc.sql("select count(*) from " + table).query(Long.class).single();
    }

    private Path pdf() throws Exception {
        Path file = temp.resolve("physics.pdf");
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (var stream = new PDPageContentStream(document, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 10);
                stream.newLineAtOffset(25, 700);
                stream.showText("A quasiparticle describes a collective excitation in a crystal.");
                stream.newLineAtOffset(0, -20);
                stream.showText("It carries momentum and energy like an ordinary free particle in the material.");
                stream.endText();
            }
            document.save(file.toFile());
        }
        return file;
    }
}
