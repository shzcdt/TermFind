# TermFind

TermFind ищет определения и упоминания физических и технических терминов в PDF-учебниках. Telegram-бот показывает страницы и источники, принимает PDF на модерацию и формирует выжимки в Word с формулами. REST API поддерживает поиск, каталог книг, модерацию и просмотр задач. LLM-объяснения и описание изображений включаются отдельно.

## Быстрый запуск

Нужны Docker Engine и Docker Compose. Compose публикует HTTP только на `127.0.0.1:8081`. PostgreSQL и Redis доступны внутри сети проекта.

```bash
cp .env.example .env
docker compose up --build -d
curl -fsS http://localhost:8081/actuator/health/readiness
curl --get --data-urlencode 'term=тензор инерции' --data 'page=0&size=20' \
  http://localhost:8081/api/terms/search
```

Корпус изначально пуст, базовые предметы создаёт Flyway. Загрузить первую книгу можно через [Swagger UI](http://localhost:8081/swagger-ui.html) или команду бота `/upload`. Для административных маршрутов задайте `TERMFIND_ADMIN_TOKEN` в `.env` перед запуском. В Swagger используйте кнопку **Authorize**. Для бота задайте `BOT_TOKEN`, `BOT_USERNAME` и числовой `BOT_ADMIN_ID`. При пустых токенах доступны публичные REST-маршруты. `docker compose down` останавливает сервисы, а именованные тома сохраняют книги и БД.

### Запуск из IDE или Gradle

Установите JDK 21 и запустите PostgreSQL 16+ и Redis 7 на доступных адресах. Передайте реквизиты локальной тестовой БД через переменные окружения.

```bash
export DATABASE_URL=jdbc:postgresql://localhost:5432/termfind
export DATABASE_USER=termfind
export DATABASE_PASSWORD=termfind-local
export REDIS_URL=redis://localhost:6379
./gradlew bootRun
```

| Настройка | Назначение |
|---|---|
| `DATABASE_URL`, `DATABASE_USER`, `DATABASE_PASSWORD` | PostgreSQL, обязательное хранилище |
| `REDIS_URL` | Redis, по умолчанию `redis://localhost:6379` |
| `TERMFIND_UPLOAD_DIR` | Каталог PDF, по умолчанию `uploads/`. Используйте постоянный том |
| `TERMFIND_ADMIN_TOKEN` | Секрет заголовка `Authorization: Bearer …` для роли администратора |
| `BOT_USERNAME`, `BOT_TOKEN`, `BOT_ADMIN_ID` | Telegram long polling и идентификатор администратора |
| `LLM_BASE_URL`, `LLM_API_KEY`, `LLM_MODEL` | Настройки OpenAI-совместимого сервиса. Пустой ключ отключает LLM |
| `LLM_VISION_ENABLED`, `LLM_VISION_MODEL` | Опциональное описание схем и изображений |
| `TERMFIND_INDEXING_ENABLED` | Включает опрос очереди, по умолчанию `true` вне тестов |

## Основные маршруты

| Метод и путь | Доступ | Результат |
|---|---|---|
| `GET /api/terms/search?term=…&page=0&size=20` | Публичный | `200`, число отфильтрованных совпадений, страница выдачи и `hasNext` |
| `GET /api/books`, `GET /api/books/{id}`, `GET /api/subjects` | Публичный | Каталог и список предметов |
| `POST /api/book-requests?subjectId=…` | Администратор | Multipart-поле `file`, ответ `201` |
| `GET /api/book-requests` | Администратор | Список заявок на рассмотрении |
| `POST /api/book-requests/{id}/approve` | Администратор | `202` и `Location` задачи |
| `POST /api/book-requests/{id}/reject` | Администратор | `204`, допускается JSON с комментарием |
| `GET /api/indexing-jobs`, `GET /api/indexing-jobs/{id}` | Администратор | Список задач и их состояние |
| `POST /api/indexing-jobs/{id}/retry` | Администратор | `202` при переводе `FAILED` в `PENDING` |
| `GET /api/moderation/pending?term=…`, `POST /api/moderation/approve/{id}` | Администратор | Просмотр и утверждение вхождений |
| `GET /actuator/health/readiness`, `GET /actuator/prometheus` | Публичная готовность, метрики для администратора | Проверка БД и метрики Micrometer |

Спецификация в формате OpenAPI доступна по `/v3/api-docs`. Примеры запросов и статусы описаны в [документации API](docs/API.md).

## Сборка и проверки

```bash
./gradlew build
./gradlew benchmark
```

`build` запускает JUnit 5, Mockito и интеграционный пакет с PostgreSQL и Redis через Testcontainers. Пакет поднимает приложение на случайном порту и проверяет реальные HTTP-маршруты. Telegram и LLM отключены через свойства тестового процесса. В GitHub Actions выполняется сборка, стенд для измерений запускается отдельно. На Colima может потребоваться `DOCKER_HOST` со значением из `docker context inspect` и `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`.

## Миграция существующей базы

На пустой БД Flyway применяет V1 и V2. Для базы Hibernate из версии `2bdfb12` сначала восстановите резервную копию в отдельный экземпляр и проверьте наличие всех таблиц из [V1](src/main/resources/db/migration/V1__original_schema.sql). Старый справочный `schema.sql` содержал только часть таблиц.

На проверенной копии однократно запустите приложение с `SPRING_FLYWAY_BASELINE_ON_MIGRATE=true` и `SPRING_FLYWAY_BASELINE_VERSION=1`. При первом прогоне установите `TERMFIND_INDEXING_ENABLED=false`, чтобы проверить миграции и Hibernate `validate` до запуска задач. V2 строит GIN, сводит точные дубли вхождений с приоритетом подтверждённых и заводит задачи для старых книг с PDF без снимков страниц. Убедитесь, что старые пути PDF доступны приложению. Строительство индекса и изменение схемы на большом корпусе требуют отдельного окна. После успешного прогона уберите переменные baseline. Шаги проверяются на копии, включая откат из резервной копии.

## Материалы проекта

- [Аудит версии 2bdfb12, архитектурная и ER-диаграммы](docs/ARCHITECTURE.md)
- [Выбор поисковой технологии, результаты и воспроизведение измерений](docs/BENCHMARK.md)
- [Учебный гид с привязкой к коду](docs/LEARNING_GUIDE.md)
- [Вопросы и ответы для собеседования](docs/INTERVIEW_QUESTIONS.md)
- [Исходная спецификация продукта](docs/SPEC.md)
