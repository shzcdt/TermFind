package org.idubinov.termfind.integration;

import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.LowerCaseFilter;
import org.apache.lucene.analysis.TokenFilter;
import org.apache.lucene.analysis.standard.StandardTokenizer;
import org.tartarus.snowball.ext.russianStemmer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.idubinov.termfind.repositories.CorpusRepository;
import org.idubinov.termfind.repositories.PageRepository;
import org.idubinov.termfind.util.DefinitionDetector;
import org.idubinov.termfind.util.TermNormalizer;
import org.idubinov.termfind.util.TextCleaner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SearchBenchmark {
    private static final int PAGES = 30_000;
    private static final int CANDIDATE_LIMIT = 300;
    private static final int PERIOD = 401;
    private static final int MEASURED_ROUNDS = 6;
    private static final List<String> QUERIES = List.of(
            "тензор инерции", "полупроводник", "лазерный импульс", "термоэлектрический эффект", "tensor", "нейтрино");
    private static final String SCAN = "select id, cleaned_text from pages order by id";
    private final DefinitionDetector detector = new DefinitionDetector();

    private record Body(long id, String text) {}
    private record Timed(Set<Long> hits, long nanos) {}
    private record CacheTiming(long postgres, long redis) {}

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final CorpusRepository corpus;
    private final TransactionTemplate transactions;
    private final int port;
    private final Path output = Path.of("build", "benchmarks");

    SearchBenchmark(JdbcClient jdbc, StringRedisTemplate redis, CorpusRepository corpus,
                    TransactionTemplate transactions, int port) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.corpus = corpus;
        this.transactions = transactions;
        this.port = port;
    }

    void run() throws Exception {
        seed();
        Files.createDirectories(output);
        writePlan("gin-after-bulk-insert", PageRepository.CANDIDATES_SQL
                .replace(":query", "'полупроводник'").replace(":candidateLimit", "300"));
        jdbc.sql("vacuum (analyze) pages").update();
        explain();
        var report = new StringBuilder("engine,samples,p50_ms,p95_ms,precision,recall\n");
        var byEngine = new LinkedHashMap<String, List<Long>>();
        var totals = new LinkedHashMap<String, int[]>();
        for (String engine : List.of("legacy-scan", "postgres-gin", "lucene")) {
            byEngine.put(engine, new ArrayList<>());
            totals.put(engine, new int[3]);
        }

        try (var index = new ByteBuffersDirectory(); var analyzer = new LegacyRussianAnalyzer()) {
            long start = System.nanoTime();
            writeLucene(index, analyzer);
            Files.writeString(output.resolve("lucene-build.txt"),
                    formatMs(System.nanoTime() - start) + " ms (load pages and build in-memory index)\n");
            try (var reader = DirectoryReader.open(index)) {
                var searcher = new IndexSearcher(reader);
                for (int round = -1; round < MEASURED_ROUNDS; round++) {
                    for (int queryIndex = 0; queryIndex < QUERIES.size(); queryIndex++) {
                        String query = QUERIES.get(queryIndex);
                        int remainder = queryIndex;
                        Set<Long> expected = queryIndex == QUERIES.size() - 1 ? Set.of() :
                                java.util.stream.LongStream.rangeClosed(1, PAGES)
                                        .filter(id -> id % PERIOD == remainder).boxed().collect(Collectors.toSet());
                        var full = measure(() -> load(SCAN), query);
                        var gin = measure(() -> loadCandidates(query), query);
                        var lucene = measure(() -> searchLucene(searcher, analyzer, query), query);
                        if (round >= 0) {
                            record("legacy-scan", full, expected, byEngine, totals);
                            record("postgres-gin", gin, expected, byEngine, totals);
                            record("lucene", lucene, expected, byEngine, totals);
                        }
                    }
                }
            }
        }
        byEngine.forEach((engine, values) -> {
            int[] counts = totals.get(engine);
            report.append(stats(engine, values)).append(',')
                    .append(ratio(counts[0], counts[1])).append(',').append(ratio(counts[0], counts[2])).append('\n');
        });
        assertTrue(totals.get("postgres-gin")[0] > 0);
        Files.writeString(output.resolve("search.csv"), report);
        System.out.println(report);

        String caches = compareCaches();
        Files.writeString(output.resolve("cache.csv"), caches);
        System.out.println(caches);
        String http = loadHttp();
        explainEntries();
        Files.writeString(output.resolve("http.csv"), http);
        System.out.println(http);
    }

    private void seed() {
        transactions.executeWithoutResult(status -> {
            jdbc.sql("""
                    insert into books (id, title, total_pages)
                    select book, 'Synthetic physics ' || book, 300 from generate_series(1, 100) book
                    """).update();
            jdbc.sql("""
                    insert into pages (id, book_id, page_number, cleaned_text)
                    select i, 1 + (i - 1) / 300, 1 + (i - 1) % 300,
                        case i % 401
                            when 0 then 'Тензор инерции — это характеристика распределения массы в механической системе. '
                            when 1 then 'Полупроводник изменяет проводимость материала при нагревании. '
                            when 2 then 'Лазерный импульс распространяется вдоль оптической оси резонатора. '
                            when 3 then 'Термоэлектрический эффект проявляется при переносе тепла и электрического заряда. '
                            when 4 then 'The stress tensor describes internal forces in a continuous material. '
                            when 5 then 'Лазерные диоды освещают образец. Измерительный импульс создаёт датчик нагрузки. '
                            else ''
                        end
                        || 'Глава ' || i % 19 || '. Измерение выполнено при температуре ' || i % 200
                        || ' градусов и заданном давлении. Для каждого опыта рассчитаны погрешность и параметры установки. '
                        || 'The table lists the sample numbers, ambient pressure and calibration intervals for the experiment.'
                    from generate_series(1, :pages) i order by i
                    """).param("pages", PAGES).update();
            corpus.documentsChanged();
        });
        jdbc.sql("analyze pages").update();
    }

    private void explain() throws IOException {
        writePlan("scan", SCAN);
        writePlan("legacy-single-book", "select * from pages where book_id = 1 order by page_number");
        writePlan("gin-selective", PageRepository.CANDIDATES_SQL
                .replace(":query", "'полупроводник'").replace(":candidateLimit", "300"));
        writePlan("gin-common", PageRepository.CANDIDATES_SQL
                .replace(":query", "'давление'").replace(":candidateLimit", "300"));
    }

    private void explainEntries() throws IOException {
        jdbc.sql("analyze entries").update();
        jdbc.sql("analyze terms").update();
        writePlan("entries", """
                select e.*, b.title from terms t join entries e on e.term_id = t.id
                join books b on b.id = e.book_id where t.normalized_form = '%s'
                order by e.entry_type, e.page_number, e.id
                """.formatted(TermNormalizer.normalize("тензор инерции")));
    }

    private void writePlan(String name, String query) throws IOException {
        var plan = jdbc.sql("explain (analyze, buffers) " + query).query(String.class).list();
        Files.writeString(output.resolve(name + ".txt"), String.join("\n", plan) + "\n");
    }

    private List<Body> load(String sql) {
        return jdbc.sql(sql).query((row, i) -> new Body(row.getLong("id"), row.getString("cleaned_text"))).list();
    }

    private List<Body> loadCandidates(String query) {
        return jdbc.sql(PageRepository.CANDIDATES_SQL).param("query", query).param("candidateLimit", CANDIDATE_LIMIT)
                .query((row, i) -> new Body(row.getLong("id"), row.getString("cleaned_text"))).list();
    }

    private static final class LegacyRussianAnalyzer extends Analyzer {
        @Override
        protected TokenStreamComponents createComponents(String field) {
            var tokenizer = new StandardTokenizer();
            var normalized = new TokenFilter(new LowerCaseFilter(tokenizer)) {
                private final CharTermAttribute term = addAttribute(CharTermAttribute.class);
                private final russianStemmer stemmer = new russianStemmer();

                @Override
                public boolean incrementToken() throws IOException {
                    if (!input.incrementToken()) return false;
                    stemmer.setCurrent(term.toString());
                    if (stemmer.stem()) term.setEmpty().append(stemmer.getCurrent());
                    return true;
                }
            };
            return new TokenStreamComponents(tokenizer, normalized);
        }
    }

    private Timed measure(Supplier<List<Body>> source, String query) {
        long start = System.nanoTime();
        String normalized = TermNormalizer.normalize(query);
        Set<Long> matches = source.get().stream().filter(page -> relevant(page, normalized))
                .map(Body::id).collect(Collectors.toSet());
        return new Timed(matches, System.nanoTime() - start);
    }

    private boolean relevant(Body page, String query) {
        boolean definition = detector.detect(page.text(), 1).stream()
                .anyMatch(candidate -> TermNormalizer.normalize(candidate.term()).contains(query));
        boolean mention = Arrays.stream(TextCleaner.sentences(page.text()))
                .anyMatch(sentence -> TermNormalizer.normalize(sentence).contains(query));
        return definition || mention;
    }

    private void writeLucene(ByteBuffersDirectory index, Analyzer analyzer) throws IOException {
        try (var writer = new IndexWriter(index, new IndexWriterConfig(analyzer))) {
            for (Body page : load(SCAN)) {
                var doc = new Document();
                doc.add(new TextField("body", page.text(), Field.Store.YES));
                doc.add(new StoredField("id", page.id()));
                writer.addDocument(doc);
            }
        }
    }

    private List<Body> searchLucene(IndexSearcher searcher, Analyzer analyzer, String text) {
        try (var stream = analyzer.tokenStream("body", text)) {
            var builder = new BooleanQuery.Builder();
            var token = stream.addAttribute(CharTermAttribute.class);
            stream.reset();
            while (stream.incrementToken()) {
                builder.add(new TermQuery(new Term("body", token.toString())), BooleanClause.Occur.MUST);
            }
            stream.end();
            var stored = searcher.storedFields();
            List<Body> pages = new ArrayList<>();
            for (var hit : searcher.search(builder.build(), CANDIDATE_LIMIT).scoreDocs) {
                var doc = stored.document(hit.doc);
                pages.add(new Body(doc.getField("id").numericValue().longValue(), doc.get("body")));
            }
            return pages;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private String compareCaches() {
        String payload = "An explanation grounded in physics source fragments. ".repeat(64);
        jdbc.sql("""
                insert into llm_cache (key, value, created_at, expires_at)
                values ('benchmark', :value, now(), now() + interval '1 day')
                """).param("value", payload).update();
        redis.opsForValue().set("benchmark:answer", payload, Duration.ofMinutes(5));
        var pg = new ArrayList<Long>();
        var redisTimes = new ArrayList<Long>();
        for (int i = -100; i < 1000; i++) {
            var timing = cacheReads(payload);
            if (i >= 0) {
                pg.add(timing.postgres());
                redisTimes.add(timing.redis());
            }
        }
        return "storage,samples,p50_ms,p95_ms\n" + stats("postgres", pg) + "\n"
                + stats("redis", redisTimes) + "\n";
    }

    private CacheTiming cacheReads(String expected) {
        long start = System.nanoTime();
        String fromPg = jdbc.sql("select value from llm_cache where key = 'benchmark' and expires_at > now()")
                .query(String.class).single();
        long pg = System.nanoTime() - start;
        start = System.nanoTime();
        String fromRedis = redis.opsForValue().get("benchmark:answer");
        long rd = System.nanoTime() - start;
        assertEquals(expected, fromPg);
        assertEquals(expected, fromRedis);
        return new CacheTiming(pg, rd);
    }

    private String loadHttp() throws Exception {
        try (var client = HttpClient.newHttpClient(); var pool = Executors.newFixedThreadPool(8)) {
            var tasks = new ArrayList<java.util.concurrent.Callable<Long>>();
            for (int i = 0; i < 300; i++) {
                String query = QUERIES.get(i % QUERIES.size());
                int page = i % 2;
                tasks.add(() -> {
                    String target = "http://localhost:" + port + "/api/terms/search?size=20&page=" + page
                            + "&term=" + URLEncoder.encode(query, StandardCharsets.UTF_8);
                    var request = HttpRequest.newBuilder(URI.create(target)).timeout(Duration.ofSeconds(15)).build();
                    long start = System.nanoTime();
                    var result = client.send(request, HttpResponse.BodyHandlers.ofString());
                    long elapsed = System.nanoTime() - start;
                    assertEquals(200, result.statusCode(), result.body());
                    return elapsed;
                });
            }
            long start = System.nanoTime();
            var results = pool.invokeAll(tasks);
            double seconds = (System.nanoTime() - start) / 1e9;
            var latencies = new ArrayList<Long>();
            for (var result : results) latencies.add(result.get());
            return "engine,samples,p50_ms,p95_ms,rps,workers\n" + stats("http-cold-and-warm", latencies)
                    + "," + String.format(Locale.ROOT, "%.1f", results.size() / seconds) + ",8\n";
        }
    }

    private void record(String name, Timed value, Set<Long> expected, LinkedHashMap<String, List<Long>> times,
                        LinkedHashMap<String, int[]> totals) {
        times.get(name).add(value.nanos());
        int[] counts = totals.get(name);
        counts[0] += (int) value.hits().stream().filter(expected::contains).count();
        counts[1] += value.hits().size();
        counts[2] += expected.size();
    }

    private String stats(String name, List<Long> values) {
        var sorted = values.stream().sorted().toList();
        return name + "," + values.size() + "," + formatMs(sorted.get((int) Math.ceil(values.size() * .50) - 1))
                + "," + formatMs(sorted.get((int) Math.ceil(values.size() * .95) - 1));
    }

    private String ratio(int numerator, int denominator) {
        return String.format(Locale.ROOT, "%.3f", (double) numerator / denominator);
    }

    private String formatMs(long nanos) {
        return String.format(Locale.ROOT, "%.3f", nanos / 1e6);
    }
}
