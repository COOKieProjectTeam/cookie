# Media Service

Media управляет личными фото блюд в дневнике (`DISH_PHOTO`) и сохранённых блюд (`SAVED_DISH_PHOTO`). Мобильное приложение передаёт файлы напрямую в закрытый бакет и получает оттуда готовые изображения. Через HTTP API сервиса проходят метаданные и короткоживущие ссылки.

[Решение и гарантии](../../../docs/adr/0018-media-service.md) · [Публичный API](../../../contracts/openapi/public/media.yaml) · [Внутренний API](../../../contracts/openapi/internal/media.yaml) · [Бакет и права](S3.md) · [Отчёт о проверках](../../../docs/reviews/media-service.md)

## Загрузка и чтение

1. Отправьте `POST /v1/media/uploads` с пользовательским Bearer JWT, новым UUID в `Idempotency-Key` и JSON с `purpose`, `contentType` и `sizeBytes`. Размер JSON ограничен 16 КиБ. При потере ответа повторите с тем же ключом и тем же телом. До окончания действия PUT для `PENDING` вернётся тот же `mediaId` с оставшимся сроком. Изменённое тело или завершённый резерв дают 409.
2. Передайте исходные байты на `uploadUrl` методом PUT с заголовками `uploadHeaders`. Используйте [PhotoTransfers](../../../apps/mobile/shared/src/commonMain/kotlin/com/cookie/mobile/PhotoTransfers.kt) с доверенным адресом хранилища из конфигурации приложения. Не передавайте в S3 токен API. Если после потери ответа повторный PUT вернул 412, переходите к подтверждению того же объекта.
3. Вызовите `POST /v1/media/{mediaId}/complete`. На подтверждение есть ещё 15 минут после окончания PUT. До начала обработки сервис допускает шесть вызовов проверки объекта, включая отсутствие файла (409) и таймауты. При исчерпании попыток вернётся 429 с `VERIFICATION_LIMIT_EXCEEDED`. Один вызов может включать сетевые повторы SDK. Для опроса статуса используйте GET.
4. Запрашивайте `GET /v1/media/{mediaId}` с увеличивающимся интервалом до `READY` или `FAILED`. При `READY` поля `url` и `thumbnailUrl` ведут на два JPEG без EXIF. Длинная сторона ограничена 1280 и 320 пикселями. Обновляйте ссылки через GET. Не сохраняйте их в дневнике, аналитике и журналах.
5. Передайте Nutrition до пяти `mediaIds` на блюдо или один `mediaId` на сохранённое блюдо. В дневнике будут свежие ссылки на доступные изображения. Снятие привязки сохраняет файл, который может использоваться в другом месте. `DELETE /v1/media/{mediaId}` закрывает выдачу новых ссылок сразу для всех записей и планирует очистку S3.

## Лимиты по умолчанию

| Ограничение | Значение | Свойство под `cookie.media.limits` |
|---|---|---|
| Один исходник | 10 МиБ, до 25 млн пикселей | `max-file-bytes`, `max-pixels` |
| Резервы и обработка на аккаунт | 3 одновременно | `active-uploads` |
| Новые разрешения на аккаунт | 5 за минуту, 30 за скользящие 24 часа | `per-minute`, `daily-uploads` |
| Сумма заявленных размеров на аккаунт | 100 МиБ за скользящие 24 часа | `daily-bytes` |
| Занятое и зарезервированное место | 1 ГиБ на аккаунт, 50 ГиБ на проект | `stored-bytes`, `project-bytes` |
| Новые разрешения на весь проект | 300 за минуту | `project-per-minute` |
| Срок подписей PUT и GET | 300 секунд | `signed-seconds` |
| Срок для привязки после подтверждения | 24 часа | `orphan-hours` |

Лимит хранения учитывает исходник до успешной очистки и резерв 2 МиБ на обе копии. При публикации резерв заменяется их фактическим размером. Удаление и незавершённый PUT расходуют бюджет попыток и входящих байтов. При исчерпании квоты разрешение на PUT не выдаётся. Окно в 24 часа отсчитывается от каждой выдачи. Слишком большой файл даёт 413. Для защиты от роста стоимости дополнительно установите лимит бакета, оповещения о трафике и расходах, ограничение частоты запросов по IP на доверенном внешнем шлюзе. Выданный GET можно использовать несколько раз до истечения срока.

## Ошибки медиа

[ADR 0019](../../../docs/adr/0019-media-errors.md) описывает общий для публичного и внутреннего API формат. Каждая ошибка приложения содержит `code` и `requestId`. Поле `requestId` совпадает с UUID в заголовке `X-Request-Id`. [Клиент](../../../apps/mobile/README.md#ошибки-загрузки-фото) выбирает текст по статусу, коду и причине. Поля `message` в ответе нет.

Пример ответа на 31-й новый запрос, когда первое разрешение покинет суточное окно через час.

```http
HTTP/1.1 429 Too Many Requests
Content-Type: application/json
X-Request-Id: 550e8400-e29b-41d4-a716-446655440000
Retry-After: 3600

{"code":"MEDIA_QUOTA_EXCEEDED","requestId":"550e8400-e29b-41d4-a716-446655440000","details":{"reason":"DAILY_UPLOAD_COUNT","limit":30}}
```

| Причина `details.reason` | Значение `details.limit` | Когда возможен повтор |
|---|---|---|
| `DAILY_UPLOAD_COUNT` | Число разрешений за 24 часа | После выхода нужного количества резервов из окна |
| `DAILY_UPLOAD_BYTES` | Бюджет входящих байтов за 24 часа | Когда хватит бюджета на новый файл |
| `UPLOAD_RATE` | Число разрешений за минуту | После освобождения места в минутном окне |
| `ACTIVE_UPLOADS` | Число одновременных загрузок и обработок | Когда освободится слот |
| `STORAGE_LIMIT` | Объём хранения на аккаунт в байтах | Когда освободится место |

`details` есть только для `MEDIA_QUOTA_EXCEEDED`. Отказ по квоте проекта возвращает 429 с `MEDIA_CAPACITY_EXCEEDED`, исчерпание попыток проверки возвращает 429 с `VERIFICATION_LIMIT_EXCEEDED`. `Retry-After` в секундах передаётся только для вычислимого ожидания, с учётом всех активных окон. При 409 с `UPLOAD_NOT_VERIFIED` проверьте завершение PUT. При `UPLOAD_CONFLICT` проверьте ключ и параметры исходного резерва.

При миграции со старого локального контракта обновите сгенерированный клиент вместе с сервисом. Старый клиент ожидал обязательное поле `message`.

## Запуск

Нужны JDK 25, выделенная БД PostgreSQL, NATS с JetStream, открытые ключи Identity и отдельный закрытый S3-совместимый бакет. [Подготовьте бакет и задайте MEDIA_S3_*](S3.md). Сборка из корня репозитория выполняется командой `./gradlew :backend:services:media:bootJar`. Для сборки контейнера есть [Dockerfile](../../../deploy/docker/media.Dockerfile).

1. Создайте пустую БД с отдельным владельцем схемы и роль `media_app` с правом входа без административных прав. Передайте одноразовому процессу `SPRING_FLYWAY_URL`, `SPRING_FLYWAY_USER` и `SPRING_FLYWAY_PASSWORD` владельца. Выполните `java -jar backend/services/media/build/libs/media.jar --cookie.media.mode=migrate`. Повторный запуск применяет права и при уже установленной схеме.
2. Для основного процесса задайте `COOKIE_MEDIA_DATABASE_URL`, `COOKIE_MEDIA_DATABASE_USER=media_app` и `COOKIE_MEDIA_DATABASE_PASSWORD`. Исключите из него реквизиты владельца. Смонтируйте публичный JWKS по `COOKIE_IDENTITY_JWKS_PATH`. При необходимости укажите `COOKIE_IDENTITY_ISSUER` и `COOKIE_IDENTITY_AUDIENCE`.
3. Настройте `COOKIE_NATS_URL`. Для локального запуска с `SPRING_PROFILES_ACTIVE=dev` сервис может создать подписку сам. Для защищённого окружения подготовьте [подписку и права](ops/jetstream.json), TLS, `COOKIE_NATS_CREDENTIALS_PATH`, `COOKIE_NATS_TRUSTSTORE_PATH` и `COOKIE_NATS_TRUSTSTORE_PASSWORD`. Публикацию событий удаления разрешите только Identity, подтверждение вложений только Nutrition.
4. Для [интеграции с Nutrition](../nutrition/README.md#media-attachments) задайте Media значения `COOKIE_MEDIA_WORKLOAD_ISSUER` и `COOKIE_MEDIA_WORKLOAD_JWKS_PATH`. На стороне Nutrition нужны `COOKIE_NUTRITION_MEDIA_ORIGIN` и `COOKIE_NUTRITION_MEDIA_WORKLOAD_TOKEN_PATH` с обновляемым JWT для аудитории `media`. По умолчанию интеграция отключена. Ручка `POST /internal/v1/media/resolve` проверяет сервис и пользователя. Не публикуйте её на внешнем шлюзе.
5. Запустите `java -jar backend/services/media/build/libs/media.jar`. По умолчанию порт 8087. Доступны `/healthz` и `/readyz`. Готовность проверяет ключи Identity, подписку и доступ к таблице Media. Доступность S3 и внутреннюю авторизацию проверяйте отдельно. [Пример Caddy](../../../deploy/docker/media.Caddyfile) открывает только публичные пути. Production-маршруты и инфраструктура в эту поставку не входят.

Следите за возрастом неподтверждённых вложений и очередями outbox, JetStream и очистки. При задержке доставки `nutrition.media.attached` дольше срока привязки сборщик может успеть удалить фото. Проверьте рабочий запас времени до включения записи. Для диагностики есть счётчики `cookie.media.inbox.quarantined`, `cookie.media.process.failed`, `cookie.media.cleanup.failure` и `cookie.media.reconcile.failure`.

## Проверка

```sh
./gradlew :backend:services:media:check :backend:services:media:integrationTest \
  :backend:clients:media:check :backend:services:nutrition:check \
  :backend:services:nutrition:integrationTest compileKmpPublicClient
```

Обычно интеграционные тесты используют Testcontainers. Для отдельного запуска `:backend:services:media:integrationTest` без Docker можно указать `MEDIA_TEST_PG_PORT`, `MEDIA_TEST_NATS_PORT` и абсолютный путь `COOKIE_TEST_MINIO_BINARY`. Используйте только пустой одноразовый кластер PostgreSQL на loopback с тестовым администратором `owner` и паролем `test`, а также изолированный JetStream. Тесты создают роли, базы и подписки. Реальные облачные реквизиты не нужны.
