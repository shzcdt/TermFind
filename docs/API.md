# REST API TermFind

Запустите локальный Compose и откройте Swagger UI на `http://localhost:8081/swagger-ui.html`. Полная машиночитаемая схема доступна по `GET /v3/api-docs`.

## Поиск и каталог

```bash
BASE=http://localhost:8081
curl -fsSG "$BASE/api/terms/search" \
  --data-urlencode 'term=лазерный импульс' --data 'page=0&size=20'
curl -fsS "$BASE/api/books?page=0&size=20"
curl -fsS "$BASE/api/subjects"
```

`term` обязателен, его длина ограничена 200 символами. Нумерация страниц выдачи начинается с 0. Размер страницы от 1 до 100, индекс страницы до 10 000. `found` показывает общее количество доступных вхождений после фильтрации, `filteredOut` показывает число отброшенных фрагментов, `hasNext` показывает наличие следующей страницы в текущей выдаче. Поле `results[].page` содержит физический номер страницы PDF, который начинается с 1. Поиск по словарю и фрагментам общего корпуса доступен без авторизации.

## Заявка и задача

Команды предполагают, что переменная `TERMFIND_ADMIN_TOKEN` в вашей оболочке совпадает с настройкой запущенного приложения. Числовые идентификаторы возьмите из предыдущих ответов.

```bash
curl -fsS -H "Authorization: Bearer $TERMFIND_ADMIN_TOKEN" \
  -F 'file=@textbook.pdf;type=application/pdf' "$BASE/api/book-requests?subjectId=1"

curl -fsS -H "Authorization: Bearer $TERMFIND_ADMIN_TOKEN" \
  "$BASE/api/book-requests?page=0&size=20"

curl -i -X POST -H "Authorization: Bearer $TERMFIND_ADMIN_TOKEN" \
  "$BASE/api/book-requests/1/approve"

curl -fsS -H "Authorization: Bearer $TERMFIND_ADMIN_TOKEN" "$BASE/api/indexing-jobs/1"
```

Одобрение возвращает `202 Accepted` и `Location: /api/indexing-jobs/{id}`. PDF появляется в полнотекстовом поиске после `COMPLETED`. Ошибку последней попытки видно в поле `error`. Для ручного повтора отправьте `POST /api/indexing-jobs/{id}/retry` для задачи в `FAILED`. Для отклонения заявки используйте `POST /api/book-requests/{id}/reject` с необязательным JSON `{"comment":"Причина"}`.

Состояния задачи включают `PENDING` (включая ожидание автоматического повтора), `RUNNING`, `COMPLETED` и `FAILED`. Telegram передаёт администратору номер выполненной задачи. REST возвращает время её последнего изменения, количество попыток и идентификатор книги.

| Статус | Когда возвращается |
|---|---|
| `400` | Невалидный запрос, например пустой термин, идентификатор меньше 1 или неправильный multipart |
| `401` | Отсутствует действующий токен администратора на защищённом маршруте |
| `404` | Книга, предмет, заявка, вхождение или задача отсутствуют |
| `409` | Дубликат PDF, заявка обработана, термин финализирован или задача не подлежит повтору |
| `413` | Превышен допустимый размер multipart или PDF |
| `422` | PDF не читается, превышает лимит страниц или похож на скан без текстового слоя |
| `503` | Не осталось слотов предварительной проверки или истёк таймаут запроса |

Ошибки MVC возвращаются в формате Problem Details. Защищённые маршруты отвечают на отсутствующий токен заголовком `WWW-Authenticate: Bearer`. REST-токен даёт административный доступ приложению, а Telegram проверяет отправителя команд и callback по `BOT_ADMIN_ID`.

## Наблюдаемость

Readiness включает состояние приложения и PostgreSQL. Доступность Redis измеряется ошибками кеша. Секрет администратора нужен для чтения Prometheus.

```bash
curl -fsS -H "Authorization: Bearer $TERMFIND_ADMIN_TOKEN" "$BASE/actuator/prometheus"
```

- `termfind_search_seconds` измеряет время запроса REST, включая чтение ревизии и работу кеша.
- `termfind_cache_total` считает `hit`, `miss` и `error` по областям `search` и `llm`.
- `termfind_indexing_jobs` показывает число задач по состояниям.
- `termfind_indexing_errors_total` считает неудачные попытки обработки PDF.
