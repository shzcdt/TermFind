# Учебный гид по TermFind

Для экспериментов используйте локальный Compose или Testcontainers. В качестве сквозного примера возьмите загрузку PDF, публикацию его текста, поиск термина и попадание повторного запроса в кеш.

## 1. PostgreSQL и индексы

B-tree хранит ключи в порядке сортировки и помогает с равенством, диапазонами и подходящим `ORDER BY`. Ограничение уникальности на `terms.normalized_form` уже создаёт b-tree. Удаление второго индекса той же колонки сокращает объём хранения и работу при вставке. Пара `(book_id, page_number)` определяет уникальный снимок и помогает читать страницы одной книги по порядку. Частичный индекс `uq_requests_pending_hash` содержит только заявки с `PENDING`, сохраняя историю отклонений. [V1](../src/main/resources/db/migration/V1__original_schema.sql) · [V2](../src/main/resources/db/migration/V2__search_and_indexing.sql)

GIN хранит соответствие лексем ссылкам на строки. Селективный термин ограничивает число прочитанных страниц, а распространённое слово может заставить планировщик предпочесть последовательное чтение. В `EXPLAIN (ANALYZE, BUFFERS)` сравните оценку `rows` с фактической, число `loops`, страницы `shared hit/read` и сортировку. Стоимость в `cost` выражена в единицах планировщика, время в `actual time` измерено в миллисекундах. [PageRepository.findSearchCandidates](../src/main/java/org/idubinov/termfind/repositories/PageRepository.java) · [Документация EXPLAIN](https://www.postgresql.org/docs/16/using-explain.html)

N+1 возникает, когда после запроса списка приложение делает дополнительный запрос на каждый элемент. `EntryRepository.findWithBookByTermNormalizedForm` возвращает вхождения с книгой и термином через to-one `JOIN FETCH`. `BackendIntegrationTest.apiLoadsBookAndTermWithoutNPlusOne` проверяет число запросов и догрузок через Hibernate Statistics. [Репозиторий](../src/main/java/org/idubinov/termfind/repositories/EntryRepository.java) · [Тест](../src/test/java/org/idubinov/termfind/integration/BackendIntegrationTest.java)

**Практика.** Сравните планы селективного и частого термина. Объясните, почему количество прочитанных блоков GIN зависит от состояния pending list после массовой загрузки. [Измерения](BENCHMARK.md)

## 2. Транзакции

В `READ COMMITTED` PostgreSQL формирует снимок на каждый SQL-оператор. Два чтения в одной транзакции могут увидеть разные коммиты. `BookService.approve` блокирует заявку, проверяет `PENDING`, создаёт книгу и задачу. Если завершающий SQL падает, заявка и книга откатываются вместе с задачей. [BookService.approve](../src/main/java/org/idubinov/termfind/service/BookService.java) · [BookRequestRepository.lockById](../src/main/java/org/idubinov/termfind/repositories/BookRequestRepository.java)

`IndexingPublisher.publish` связывает запись страниц, определений, оглавления, смену ревизии и переход в `COMPLETED` одной транзакцией. Отдельный Spring-бин даёт worker возможность вызвать публикацию через транзакционный прокси. Полное извлечение текста PDF и сетевые вызовы текстового LLM выполняются за пределами транзакций записи, чтобы сократить время блокировок и занятых соединений. [IndexingPublisher.publish](../src/main/java/org/idubinov/termfind/service/IndexingPublisher.java) · [IndexingWorker.runOnce](../src/main/java/org/idubinov/termfind/service/IndexingWorker.java) · [SummaryService.explain](../src/main/java/org/idubinov/termfind/ai/SummaryService.java)

**Практика.** Откройте две сессии `psql` на копии. В первой заблокируйте заявку, во второй повторите захват с `FOR UPDATE SKIP LOCKED`. Сравните видимость новой строки до и после коммита. [Изоляция транзакций PostgreSQL](https://www.postgresql.org/docs/16/transaction-iso.html)

## 3. Полнотекстовый поиск

`to_tsvector('pg_catalog.russian', cleaned_text)` преобразует текст в позиции и нормализованные лексемы. `plainto_tsquery` нормализует запрос и соединяет токены условием AND. `ts_rank_cd` ранжирует кандидатов с учётом позиции и близости лексем. Java ищет определения и текст предложения. Уточнение нужно, поскольку лексемы могут встретиться на одной странице в разных предложениях. [Миграция GIN](../src/main/resources/db/migration/V2__search_and_indexing.sql) · [PageRepository.CANDIDATES_SQL](../src/main/java/org/idubinov/termfind/repositories/PageRepository.java) · [SearchService.materialize](../src/main/java/org/idubinov/termfind/service/SearchService.java)

`EntryScorer` проверяет пригодность фрагмента, `EntryService.presentable` устраняет повторы и ставит подтверждённое вхождение выше автоизвлечённого. В REST пагинация применяется к этому списку. Курсорная пагинация в SQL потребовала бы представления с вычисляемым рангом и устойчивым идентификатором вхождения. [EntryService.presentable](../src/main/java/org/idubinov/termfind/service/EntryService.java) · [SearchQueryService.load](../src/main/java/org/idubinov/termfind/service/SearchQueryService.java)

**Практика.** Добавьте в корпус аббревиатуру и дефисный термин. Разметьте эталонные страницы, посчитайте precision и recall с разными кандидатными лимитами. Опишите восстановление Lucene после сбоя между коммитом PostgreSQL и обновлением индекса. [Методика](BENCHMARK.md)

## 4. Redis и cache-aside

`RedisCache.getOrLoad` сначала читает Redis. При промахе берёт одну из 256 блокировок JVM, повторно читает ключ и вызывает поставщик при повторном промахе. TTL ограничивает срок хранения, jitter разносит истечение ключей. Базовые сроки Redis составляют пять минут для поиска и сутки для текстовых ответов LLM. Сетевой таймаут ограничивает дополнительную задержку, ошибки приводят к загрузке из БД или расчёту. [RedisCache.getOrLoad](../src/main/java/org/idubinov/termfind/service/RedisCache.java) · [Настройки](../src/main/resources/application.properties)

Ключ поиска включает ревизию выдачи, запрос и параметры страницы. Ключ LLM учитывает ревизию, провайдера и модель, системный и пользовательский промпты. Изменение документов или модерация повышают ревизию в PostgreSQL. Следующее чтение использует новое пространство ключей. Даже если запрос со старой ревизией закончит вычисления после публикации, новый запрос не прочитает его ключ. Второй уровень LLM в PostgreSQL имеет TTL семь дней и очищается пачками. [CorpusRepository.revision](../src/main/java/org/idubinov/termfind/repositories/CorpusRepository.java) · [LlmAnswerCache.resolve](../src/main/java/org/idubinov/termfind/service/LlmAnswerCache.java) · [CacheService.removeExpired](../src/main/java/org/idubinov/termfind/service/CacheService.java)

**Практика.** Запустите параллельные чтения с холодным кешем, затем отключите Redis на локальном стенде. Сравните время ответа и счётчики `hit`, `miss`, `error`. Для двух JVM предложите вариант распределённого согласования вычислений с ограниченным временем ожидания.

## 5. Асинхронная обработка PDF

Одобрение сохраняет запись в очереди до возврата ответа. `IndexingJobRepository.claim` использует `FOR UPDATE SKIP LOCKED`, чтобы конкуренты выбирали разные строки. Захват создаёт аренду и новый UUID-токен. Истёкшую аренду можно захватить повторно. `IndexingPublisher.publish` проверяет токен в момент записи, поэтому старый worker теряет право публикации после перезахвата. После трёх ошибок задачу можно перезапустить административным запросом. [IndexingJobRepository.claim и fail](../src/main/java/org/idubinov/termfind/repositories/IndexingJobRepository.java) · [IndexingPublisher.publish](../src/main/java/org/idubinov/termfind/service/IndexingPublisher.java)

Идемпотентность даёт одинаковый конечный эффект от повторной попытки. Пара `book_id, page_number` и `ON CONFLICT DO NOTHING` исключают дубли снимков. Объём скачивания, число страниц, накопленный текст и одновременный preflight ограничены. [UploadStorage.copy](../src/main/java/org/idubinov/termfind/service/UploadStorage.java) · [PdfTextExtractor.extract](../src/main/java/org/idubinov/termfind/util/PdfTextExtractor.java)

**Практика.** Изучите тест `expiredLeaseCanBeReclaimedAndStaleWorkerCannotPublish`. Остановите локальное приложение при `RUNNING`, запустите после истечения аренды и проверьте число попыток и количество страниц.

## 6. Конкурентность

Уникальный индекс задаёт последнее условие целостности, а бизнес-переход между несколькими таблицами требует согласованной транзакции. `CorpusRepository.lockUpload` берёт advisory-lock, одинаковый для загрузки файла и одобрения заявки. После захвата загрузка повторно проверяет наличие книги и заявки. Утверждение, финализация и пересчёт голосов блокируют строку термина. [BookService.createRequest](../src/main/java/org/idubinov/termfind/service/BookService.java) · [EntryService.finalizeTerm](../src/main/java/org/idubinov/termfind/service/EntryService.java) · [FeedbackService.vote](../src/main/java/org/idubinov/termfind/service/FeedbackService.java)

Объект Snowball хранит текущее слово как изменяемое состояние. Прежний общий экземпляр мог смешивать запросы между `setCurrent` и `stem`. В `TermNormalizer.normalize` стеммер хранится в `ThreadLocal`, а скомпилированные `Pattern` безопасно переиспользуются. [TermNormalizer.normalize](../src/main/java/org/idubinov/termfind/util/TermNormalizer.java)

**Практика.** Запустите два поиска одного термина с разными ключами страниц Redis. Объясните, какая блокировка гарантирует единственную материализацию и почему локальной блокировки кеша недостаточно.

## 7. Тестирование

JUnit 5 запускает тесты вычислений, форматирования и сценариев. Mockito проверяет отдельные ветки с поддельными репозиториями и LLM-клиентом. Testcontainers проверяет PostgreSQL и Redis, включая GIN, частичные индексы, блокировки, аренду и отказ кеша. Приложение поднимается на случайном порту через `SpringApplicationBuilder`; JUnit 5 управляет жизненным циклом. [BookServiceTest](../src/test/java/org/idubinov/termfind/service/BookServiceTest.java) · [SummaryServiceTest](../src/test/java/org/idubinov/termfind/ai/SummaryServiceTest.java) · [BackendIntegrationTest](../src/test/java/org/idubinov/termfind/integration/BackendIntegrationTest.java)

Отдельный нагрузочный тест генерирует те же страницы при каждом запуске, сравнивает движки с эталонными метками и прогоняет запросы HTTP с восемью клиентами. `SearchBenchmark.run` сохраняет планы и CSV с задержками и качеством. [Исполняемый бенчмарк](../src/test/java/org/idubinov/termfind/integration/SearchBenchmark.java)

**Практика.** Увеличьте корпус и разнообразие запросов. Повторите замеры с холодным процессом и прогретым кешем, зафиксируйте размер индексов, p95 и качество. В тесте на гонку проверяйте конечные инварианты в БД.
