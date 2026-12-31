# Вопросы и ответы для технического собеседования

### Зачем Flyway при наличии JPA-моделей?

Flyway применяет версионированный SQL, включая GIN, частичные индексы и миграции данных. Hibernate `validate` сверяет модели с уже созданной схемой. Старую схему можно базировать на V1 после сверки структуры на копии. [Миграции](../src/main/resources/db/migration/)

### Что делает GIN в TermFind?

Он сопоставляет лексемы ссылкам на страницы и помогает вычислить `@@`. Приложение ранжирует до 300 кандидатов на дальнейшую проверку. Для слова, которое встречается почти везде, PostgreSQL может выбрать последовательное чтение. [SQL-кандидаты](../src/main/java/org/idubinov/termfind/repositories/PageRepository.java)

### Что измерять кроме времени запроса?

Смотрите число кандидатов, precision и recall, p50 и p95, чтения и буферы в плане. Изменение нормализации или отбор первых 300 могут ускорить поиск ценой пропущенных страниц. Нагрузочный тест отдельно показывает влияние HTTP, конкурентности и кеша. [SearchBenchmark.run](../src/test/java/org/idubinov/termfind/integration/SearchBenchmark.java)

### Почему PostgreSQL, если Lucene тоже быстр?

Встроенный FTS поддерживает атомарную публикацию страниц и индекса в одной БД. Lucene потребовал бы отдельного жизненного цикла файлов индекса, восстановления и доставки изменений после коммита PostgreSQL. Сравнение задержек и качества приведено в отчёте. [Выбор технологии](BENCHMARK.md)

### Где возникает N+1 и как его проверить?

При обходе списка вхождений ленивая книга может дать дополнительный SELECT на каждую загруженную книгу. `JOIN FETCH` для `Entry.book` и `Entry.term` загружает их одним запросом. Тест смотрит число догрузок через Hibernate Statistics. [Запрос](../src/main/java/org/idubinov/termfind/repositories/EntryRepository.java) · [Тест](../src/test/java/org/idubinov/termfind/integration/BackendIntegrationTest.java)

### Как избежать двух задач при одновременном одобрении?

Оба запроса пытаются взять `FOR UPDATE` на заявке. Второй после ожидания видит новый статус и получает конфликт. Книга и задача связаны уникальным `book_id`, а вставки и статус заявки входят в одну транзакцию. [BookService.approve](../src/main/java/org/idubinov/termfind/service/BookService.java)

### Что произойдёт при падении worker после захвата?

Сохранённый `RUNNING` остаётся до истечения аренды. Следующий захват выдаёт новый токен и увеличивает счётчик попыток. Публикация старого worker отвергается проверкой токена. По исчерпании попыток задача переходит в `FAILED`. [IndexingJobRepository.claim и ownsLease](../src/main/java/org/idubinov/termfind/repositories/IndexingJobRepository.java)

### Что гарантия at-least-once означает для результатов?

Чтение PDF может выполниться повторно. Уникальные ограничения и `ON CONFLICT` защищают строки. Транзакция делает видимыми страницы, ревизию и статус задачи одним коммитом. Уведомление бота отправляется после коммита, а статус остаётся в БД. [IndexingPublisher.publish](../src/main/java/org/idubinov/termfind/service/IndexingPublisher.java)

### Как инвалидировать Redis при параллельном чтении?

Публикация меняет числовую ревизию в той же транзакции, что страницы. Ключ содержит эту ревизию. Ответ, рассчитанный по старому снимку, может попасть только в пространство старых ключей. TTL постепенно удаляет вытесненные ревизии. [CorpusRepository.documentsChanged](../src/main/java/org/idubinov/termfind/repositories/CorpusRepository.java) · [SearchQueryService.search](../src/main/java/org/idubinov/termfind/service/SearchQueryService.java)

### Что произойдёт при недоступности Redis?

Ошибка Redis приводит к чтению источника. Для поиска источник — PostgreSQL с материализацией при необходимости. Для LLM сначала проверяется кеш PostgreSQL. Защита от stampede использует повторное чтение ключа под блокировкой в JVM. [RedisCache.getOrLoad](../src/main/java/org/idubinov/termfind/service/RedisCache.java) · [LlmAnswerCache.resolve](../src/main/java/org/idubinov/termfind/service/LlmAnswerCache.java)

### Какие данные входят в ключ LLM?

Ревизия, провайдер и модель, промпт с фактическими фрагментами и системная инструкция. При смене модели или порядка фрагментов ответ может измениться при том же списке книг. [LlmAnswerCache.resolve](../src/main/java/org/idubinov/termfind/service/LlmAnswerCache.java)

### Почему сетевой запрос LLM выполняется вне транзакции записи?

Сетевая задержка удерживала бы соединение и потенциальные блокировки, снижая пропускную способность. TermFind собирает контекст, вызывает LLM за границей транзакции и открывает короткую транзакцию для записи. [SummaryService.explain и classifyTerm](../src/main/java/org/idubinov/termfind/ai/SummaryService.java)

### Зачем ограничивать PDF по нескольким параметрам?

Небольшой файл может содержать много страниц, распакованных данных или текста. Поток загрузки ограничен байтами, PDFBox пишет временные буферы на диск, отдельно ограничены страницы и извлечённый текст. Дедлайн проверяется на границе страниц. [UploadStorage.copy](../src/main/java/org/idubinov/termfind/service/UploadStorage.java) · [PdfTextExtractor.extract](../src/main/java/org/idubinov/termfind/util/PdfTextExtractor.java)

### Как написать тест на гонку?

Дайте потокам общий барьер и общий набор данных, дождитесь результата каждого потока. Проверьте конечный инвариант в PostgreSQL. Для сценария восстановления установите истёкший срок аренды через SQL, чтобы тест не ждал пять минут. [BackendIntegrationTest](../src/test/java/org/idubinov/termfind/integration/BackendIntegrationTest.java)

### Что дают PostgreSQL и Redis в Testcontainers поверх Mockito?

Они проверяют SQL-диалект, фактическое поведение блокировок, миграций, сериализации и сети. Mockito помогает быстро проверить ветвления. HTTP-тест дополнительно проверяет маршруты, Bean Validation, токен, пагинацию и инвалидацию. [Интеграционные тесты](../src/test/java/org/idubinov/termfind/integration/)
