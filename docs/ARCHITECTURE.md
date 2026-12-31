# Архитектура TermFind

## Аудит исходной версии

Аудит выполнен на `main` в коммите [2bdfb12](https://github.com/shzcdt/TermFind/commit/2bdfb12). Исходный пакет прошёл 74 теста. Проверка проводилась с Java 21 без подключения к рабочей базе и внешним API.

| Область | Наблюдение в исходном коде | Изменение |
|---|---|---|
| Поиск | Новый термин обходил `bookRepository.findAll()`, затем загружал страницы отдельным запросом на каждую книгу. При отсутствии снимка HTTP-поток читал PDF | FTS возвращает кандидатов одним запросом. Фоновая очередь строит снимки. Ревизия позволяет обновить ранее материализованный термин |
| Выдача | REST повторно читал вхождения для форматирования. Компаратор ставил `approved=false` первым, а дедуп мог отбрасывать подтверждённый фрагмент | DTO, повторное использование списка, стабильный порядок, пагинация и приоритет подтверждённых вхождений |
| Схема | `ddl-auto=update` управлял реальной схемой, справочный SQL отставал от JPA-моделей | Flyway, PostgreSQL-ограничения и Hibernate `validate` |
| PDF | Загрузка выполняла полный парсинг для проверки первых трёх страниц. Одобрение и запуск через пул не были атомарными | Ограниченный preflight. Одобрение и постановка задачи в одной транзакции. Worker восстанавливает задачи по истечении аренды |
| Конкурентность | Проверки `find → insert` допускали гонки заявок и терминов. Экземпляр Snowball был общим для потоков | Блокировка по хешу, блокировки строк, `ON CONFLICT` и Snowball на поток |
| Кеш | Ключ PostgreSQL зависел от множества книг, хотя текст, порядок и модель могли меняться. Основное объяснение читалось из `terms.summary` | Redis cache-aside с ревизией и коротким TTL. Ключ LLM строится по модели и промпту. PostgreSQL служит вторым уровнем для LLM |
| API | Маршруты модерации были доступны анонимно, ошибки часто возвращались с `200` | Роль администратора, Bearer-токен, Bean Validation и HTTP-статусы |

В исходном запросе вхождений уже использовался `JOIN FETCH` для `Term` и `Book`. Этот способ сохранён. Интеграционный тест проверяет, что после материализации REST-промах кеша делает два подготовленных SQL-запроса Hibernate и не вызывает дополнительных догрузок сущностей. Проверка ревизии напрямую через JDBC в этот счётчик Hibernate не входит.

## Потоки данных

```mermaid
flowchart LR
    Client["REST и Swagger"] --> Guard["Spring Security и validation"]
    Bot["Telegram"] --> Search["Поиск и ранжирование"]
    Guard --> Query["SearchQueryService"]
    Query --> Cache["Redis cache-aside"]
    Query --> Search
    Search --> PG[("PostgreSQL / FTS + GIN")]
    Guard --> Books["BookService"]
    Bot --> Books
    Books --> Files[("Постоянный том PDF")]
    Books --> PG
    Worker["IndexingWorker"] --> PG
    Worker --> Files
    Worker --> Parser["PDFBox и извлечение TOC"]
    Parser --> Publisher["IndexingPublisher"]
    Publisher --> PG
    Bot --> AI["SummaryService и Vision"]
    AI --> Cache
    AI --> LLM["Опциональный LLM API"]
    Bot --> Word["WordService и формулы"]
```

Контроллеры переводят запросы и ответы в DTO. Сервисы оркестрируют сценарии. JPA загружает связанные модели, JDBC выполняет SQL с блокировками и пакетными вставками. Flyway отвечает за схему и миграции. Версии закреплены в [Gradle](../build.gradle.kts) и [Gradle Wrapper](../gradle/wrapper/gradle-wrapper.properties).

## ER-диаграмма

```mermaid
erDiagram
    BOOKS ||--o{ PAGES : contains
    BOOKS ||--o{ ENTRIES : sources
    TERMS ||--o{ ENTRIES : matches
    BOOKS ||--o{ BOOK_SUBJECTS : tagged
    SUBJECTS ||--o{ BOOK_SUBJECTS : groups
    SUBJECTS ||--o{ BOOK_REQUESTS : categorizes
    BOOKS ||--o| INDEXING_JOBS : indexes
    BOOKS ||--o{ IMAGES : illustrates
    TERMS ||--o{ FEEDBACK : receives
    TERMS ||--o{ ANSWER_FEEDBACK : receives
    BOOKS {
        bigint id PK
        varchar file_hash UK
        varchar pdf_path
        jsonb toc
    }
    PAGES {
        bigint id PK
        bigint book_id FK
        int page_number
        text cleaned_text
        tsvector search_vector
    }
    TERMS {
        bigint id PK
        varchar normalized_form UK
        boolean finalized
        bigint indexed_revision
    }
    ENTRIES {
        bigint id PK
        bigint term_id FK
        bigint book_id FK
        int page_number
        varchar entry_type
        boolean approved
    }
    BOOK_SUBJECTS {
        bigint book_id PK, FK
        bigint subject_id PK, FK
    }
    BOOK_REQUESTS {
        bigint id PK
        bigint subject_id FK
        varchar file_hash
        varchar status
    }
    INDEXING_JOBS {
        bigint id PK
        bigint book_id FK, UK
        varchar status
        int attempts
        timestamptz lease_until
        uuid token
    }
    CORPUS_REVISION {
        boolean singleton PK
        bigint documents
        bigint presentation
    }
    LLM_CACHE {
        varchar key PK
        text value
        timestamp expires_at
    }
    USERS {
        bigint id PK
        bigint telegram_id UK
    }
```

`users.telegram_id`, идентификаторы голосующих и автора заявки относятся к одной внешней системе Telegram. В модели голосующих и авторов нет внешних ключей на `users`. Составные ограничения защищают страницы, голоса и связи с предметами. Индекс заявок позволяет иметь исторические отклонённые заявки на один файл и максимум одну ожидающую заявку. Точные дубликаты вхождений защищены составным индексом с отпечатком текста, который удерживает размер b-tree ключа компактным.

## Гарантии и границы

- Одобрение, создание книги, связь с предметом и постановка задачи коммитятся вместе. Захват задачи короткий, PDF читается вне транзакции, публикация страниц, определений, оглавления и смена ревизии атомарны.
- Обработка выполняется с семантикой at-least-once. Аренда живёт пять минут. После истечения задача захватывается повторно с новым токеном. Токен проверяется под блокировкой строки непосредственно перед публикацией. Попытки ограничены тремя, задержки между неудачными попытками равны 5 и 20 секундам.
- Один экземпляр приложения обрабатывает один PDF за раз. Предварительную проверку одновременно проходят до двух PDF. Ограничения составляют 20 МиБ, 1 000 страниц, 100 000 символов на страницу и 4 млн символов на книгу. Дедлайн извлечения текста проверяется между страницами. Контейнер ограничивает память и размер временного хранилища. Жёсткого прерывания PDFBox внутри одной страницы нет.
- Публичный поиск материализует вхождения для дальнейшей модерации и Telegram-карточек. Один холодный запрос обрабатывает до 300 страниц-кандидатов. Пагинация REST применяется после Java-фильтрации и дедупликации, с подсчётом выдачи из материализованного набора.
- PostgreSQL задаёт ревизии. Коммит корпуса меняет обе ревизии, коммит модерации меняет ревизию выдачи. Ключи Redis предыдущей ревизии больше не читаются и исчезают по TTL.
- Compose предполагает постоянные тома PostgreSQL и PDF. При работе нескольких экземпляров каждому worker нужен доступ к одному и тому же каталогу PDF. Защита от одновременных загрузчиков Redis-кеша действует в пределах JVM. Очередь и блокировки PostgreSQL разделяются между экземплярами.
- Уведомления Telegram о готовности отправляются после публикации и не являются частью транзакции. Статус задачи остаётся доступен через REST независимо от доставки сообщения.
