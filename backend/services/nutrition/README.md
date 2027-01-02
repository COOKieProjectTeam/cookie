# Nutrition

Autonomous Kotlin service on the Identity/platform foundation from main. Owns
meals, editable food snapshots, saved dishes and hydration. No Food Catalog read
is needed to record a client-provided snapshot. Media attachments are optional.
Recipe facts use an owned, immutable calculation basis.

## Behavioral invariants (implementation acceptance criteria)

1. Only a verified Identity ES256 access token selects an account; another user's
   object ID always returns 404. A deletion tombstone prevents recreation.
2. A write and all resulting outbox events commit in one PostgreSQL transaction.
   Per-account transaction locks serialize read/modify/write, deduplication and
   deletion; no broker/network request occurs under that lock.
3. Meal/water client IDs are account-scoped. Exact retries return the current
   record, changed requests conflict, and deleted keys cannot resurrect data.
   For addFoodEntry and createSavedDish an optional Idempotency-Key UUID
   identifies one intent per owner and operation. Body and target must match.
   A retry returns the same live object without advancing versions or emitting
   events. A different key deliberately creates another object.
4. Updates/deletes require the current version. Child edits increment the meal
   version. Moving a meal across dates also advances every dish and item
   version. Meal deletion publishes a strictly newer tombstone.
5. Quantities/nutrients are finite, bounded and nonnegative (amounts positive).
   PIECE uses a positive serving base amount, G/ML must match the base unit.
   Changing the base for a piece requires explicit serving and nutritionPer100.
   New Open Food Facts input uses 1–32 ASCII digits, preserving leading zeros.
   Historical provenance remains readable and exact retries stay valid.
   Raw JSON and JSONB reads use exact decimals; trailing zeros do not consume
   the six-place input limit. Totals round half-up to three places. Public
   nutrient values are decimal strings; unknown macros stay null. Source is immutable provenance, not authority.
6. Food localDate follows the verified User calendar. The original instant and
   IANA zone are stored separately. Water retains its local-date check. Moving a record
   emits fresh snapshots for both old and new days. Empty water days publish
   totalMl=0, an explicit null lastConsumedAt and two empty arrays.
   Versions survive empty days. The v1 snapshot adds the sorted distinct first and
   last instants per occupied UTC hour in hourlyConsumptionTimes (at most 120
   instants per local date). hourlyConsumptionMl contains one total per occupied
   UTC hour in order, counting all drinks, even those at identical instants.
   Notification uses them to preserve two-hour reminder windows across future entries.
   Every affected day is capped at 2147483647 ml for Notification compatibility;
   overflow rejects and rolls back the entire mutation.
7. Saved-dish consumption creates independent item/dish IDs and snapshots;
   later template changes never mutate diary history. For a new operation,
   expectedSavedDishVersion must match when supplied. A committed retry wins
   even if the template has since changed or disappeared.
8. Outbox leases fence stale workers. Broker ACK precedes published state;
   recovery may redeliver with the same event ID. Consumers must deduplicate and
   reject older aggregate versions. Independent events continue after failure,
   including errors in release/quarantine/TERM/NAK recovery. Lease expiry or
   broker redelivery retries the failed item; interruption stops traversal.
9. Account deletion commits inbox deduplication, minimal append-only tombstone
   and removal of all owned diary data before broker ACK. It does not invent an
   Identity deletion-completion protocol.
10. HTTP request IDs are passed explicitly into persisted event correlation_id.
    Retries do not replace the original correlation or create additional events.
11. Attaching images requires Media to confirm the caller, delegated owner, purpose
    and readiness for all requested IDs. A failed check cannot commit diary data.
    Nutrition only persists IDs. Read failures leave diary facts available without
    expired links. Media checks occur outside local transactions, with version,
    replay and account checks repeated before writing. A committed attachment
    publishes a single nutrition.media.attached v1 via the same outbox. Failed
    batches, transaction rollbacks and idempotent replays emit no confirmation.

12. Only a confirmed amount adds food. A new clientGeneratedId creates another meal
    and dish. Replaying under the same owner precedes remote checks, even after
    a recipe edit. A different request or deleted result conflicts.
13. A plan link requires the owner's exact assignment and selection. Cooking state
    never changes here. Only explicit completed-session imports depend on a session.
    Portion input uses the recipe measure step, independently of planning bounds.
    Corrections and history use the stored basis. Unknown conversions are rejected.
14. Under the account lock the meal, day revisions, Progress snapshots and link
    event commit together. Planner receives full states by dish version.
    Moves include both dates. Deletion retracts one link. A concurrent plan
    change after a successful read cannot retarget or erase the fact.
15. A planning read authenticates both Meal Planner and the account. The same
    lock covers all food on the actual date, revision, digest and requested
    live links across dates. Missing nutrients never become zero.
16. Deleting the last item removes its ordinary dish. Deleting the last dish,
    directly or through that item, tombstones the meal just like deleteMeal.
    One transaction emits meal.deleted, the resulting day and any plan retraction.
    Otherwise meal.updated preserves the remaining food, including zero-calorie
    entries and recipe facts without items. No second delete is required.
    Day reads and new day events ignore empty meals left by older writers.
    Replaying their creation conflicts. No historical events are rewritten.

17. Food writes require the two most recent actual openings, or the first day
    alone. Both dates of a move must be editable. An empty day counts, a skipped
    date does not, and a repeated local date extends the last opened day.
    A future instant is rejected. Replays precede this check. New writes fail
    closed without User evidence and never hold the account lock over HTTP.

## Food calendar

Deploy the User calendar endpoint and its WAL capture first. Configure
`COOKIE_NUTRITION_USER_ORIGIN` (internal HTTPS) and
`COOKIE_NUTRITION_USER_TOKEN_PATH` (rotated workload JWT for User, subject
nutrition). Only loopback HTTP in dev/test is supported. Without a trusted
calendar the service keeps history readable, omits foodEditing and rejects
new food writes with 503. Configure the external provider for standalone
catalog environments too. In food-catalog.compose.yaml provide the HTTPS
origin and rotate nutrition.jwt in the nutrition-user-token volume. A missing or unconfirmed profile cannot grant access.

Read GET /v1/diary/days/{date} on entry, resume, profile changes and by
foodEditing.refreshAt. FoodCommands.day exposes the actual dates, a read-only
hint, nowSelection() for server time and dateFor(instant) for past meals.
A pre-calendar client still submits its chosen date
and sees 400 or 409 if it disagrees. Use the latest opening at or before the
instant. The first opening begins at the confirmed profile timestamp. An
opening delayed by a westward move extends the last real date. Missing dates
cannot be selected. Keep the actual IANA zone on the record. Never silently
move a meal or change a saved command while retrying.

Every mutation reads User outside JDBC after checking for an existing receipt.
The final local transaction checks replay first, then the source and destination,
then the boundary again after writing the outbox. A Progress cut at or after
the User observation (admission_boundary under the same owner lock) rolls
back the mutation even before the WAL reader confirms the cut. This also
covers a day opening earlier than predicted. After a Media lookup the
calendar is read again. After a recipe lookup during a repeated date the
calendar is also refreshed because a profile change can end the wait early.
Authorization uses the last confirmed User observation. There is no distributed
transaction with a subsequent profile change. History is never reclassified.
Deleting a legacy child checks its stored parent date just like deleting the
parent. Before adding to a mismatched legacy meal, correct its time/date.
Template maintenance, previews and water keep their existing rules.

## Media attachments

See [ADR 0018](../../../docs/adr/0018-media-service.md). Enable by setting
`COOKIE_NUTRITION_MEDIA_ORIGIN` to the internal HTTPS origin and
`COOKIE_NUTRITION_MEDIA_WORKLOAD_TOKEN_PATH` to a mounted rotating workload JWT
file for Nutrition with audience Media. The JWT is read on each batch. Plain
HTTP is restricted to loopback in dev/test. The generated client forwards the
delegated access JWT and traceparent separately. Connect and read timeouts are
two seconds each, without retries or redirects.

The default disabled mode permits all existing diary operations. Adding attachments
while disabled or unreachable returns 503. Foreign, missing, non-ready and
wrong-purpose IDs yield INVALID_MEDIA. Dishes have up to five DISH_PHOTO IDs
in order. Empty arrays detach all. A saved dish accepts one SAVED_DISH_PHOTO
ID. An explicit null or `clearMedia: true` detaches it. Consuming a saved dish continues to copy
its name and items only. Reads resolve fresh links in batches of up to 100 IDs
and omit missing photos. IDs remain available during Media outages.

An attachment check extends provisional Media retention for 24 hours. Successful
writes confirm all IDs in one outbox event (up to 250 distinct IDs). The event
contains userId, purpose and mediaIds only. It never advances the Progress
sequence. Monitor oldest pending confirmation age against the retention window.
If delivery takes longer, a cleaned-up photo may be unavailable. Detaching or
deleting a meal preserves shared images until explicit Media or account deletion.

## Explicit follow-ups

- Full notification delivery/scheduling and Identity HTTP → Nutrition lifecycle
  remain outside the Nutrition → Notification ingestion test. That test now runs
  the actual Notification JAR, migrations and consumer against a separate DB.
- Production rollout is outside this PR; do not deploy or merge automatically.

## Build and verification

```sh
./gradlew :backend:services:nutrition:check :backend:services:nutrition:integrationTest
./gradlew validateServiceDescriptors validateBundledPublicOpenApi compileKmpPublicClient
```

Integration tests require Docker-compatible containers and fail if unavailable.
They migrate a fresh PostgreSQL 18 database, run HTTP/business operations under
`nutrition_runtime`, and publish/consume through NATS JetStream. The E2E test
starts the real Notification JAR with its runtime role and a separate database,
then checks meal versions/deletion, duplicate and stale events, maximum and empty
water snapshots, and consumer inbox/projections. Scheduling and delivery are
disabled; no provider delivery or production readiness is claimed. HTTP replies
also pass through the generated KMP JVM client/serializer. TERM/NAK transport
faults use mocks; release/quarantine faults use real PostgreSQL triggers.
Batch interruption tests use actual persisted leases and JetStream acceptance,
then prove recovery and stable-ID deduplication. The downstream test also proves
that a claimed event published after account deletion cannot recreate state
after Notification commits its tombstone; the deletion envelope is synthetic.

## Runtime and permissions

Set `COOKIE_NUTRITION_DATABASE_URL`, `COOKIE_NUTRITION_DATABASE_USER`,
`COOKIE_NUTRITION_DATABASE_PASSWORD`, `COOKIE_IDENTITY_JWKS_PATH`, and
`COOKIE_NATS_URL`. Production NATS additionally requires the credential file,
truststore and password configured in `application.yaml`; peer names are verified.
The Identity public JWKS mount is read on each verification, so an atomic file
replacement applies key rotation without restart. Keep current and retiring
public keys. Nutrition never accepts token-controlled key URLs or private keys.

The application defaults to Flyway disabled. Apply the versioned migrations as
schema owner, create a separate `nutrition_runtime` login, then apply
`ops/runtime-grants.sql` atomically as owner. It requires a non-owner login
without elevated role flags, memberships or PUBLIC/runtime default grants, and
checks effective table/column privileges (including PUBLIC grants). Unsafe
preexisting grants fail provisioning; inspect and correct them before retrying.
Runtime cannot change schema, Flyway history,
or update/delete account tombstones. The `dev` profile permits automatic
migration and local stream/consumer provisioning; it is not a production profile.

Provision stream `COOKIE_EVENTS` with `cookie.events.>` and durable consumer
`nutrition-account-deletion-v1`, filters
`cookie.events.account.deletion.requested.v1`, `cookie.events.progress.nutrition_cut.requested.v1`,
`cookie.events.progress.nutrition_replay.requested.v1`, explicit ACK, 30-second ACK wait,
and max 20 unacknowledged messages. Production runtime must only publish
the exact subjects `cookie.events.nutrition.media.attached.v1`,
`cookie.events.nutrition.meal.created.v1`,
`cookie.events.nutrition.meal.updated.v1`, `cookie.events.nutrition.meal.deleted.v1`,
`cookie.events.nutrition.day.changed.v3`, `cookie.events.nutrition.water.changed.v1`,
`cookie.events.nutrition.progress_commit.recorded.v1`,
`cookie.events.nutrition.progress_cut.confirmed.v1` and
`cookie.events.nutrition.progress_fact.replayed.v1`. Use its
`_INBOX.cookie.nutrition.>` replies, pull/ACK its own consumer, and bind/read
consumer information. It does not need
stream administration or arbitrary stream-message retrieval. Operator replay
must use separate credentials; metadata-only rejection rows identify originals.

`/healthz` is process liveness; `/readyz` checks PostgreSQL and public verification
keys. Probes are excluded from the public bundle and should stay off public
ingress. Broker outages preserve readiness because writes remain durable in the
outbox; monitor pending rows/age and `cookie.nutrition.outbox.failure`,
`cookie.nutrition.outbox.published`, `cookie.nutrition.consumer.failure`,
`cookie.nutrition.consumer.retry`, `cookie.nutrition.consumer.rejected`,
`cookie.nutrition.outbox.recovery.failure` and `cookie.nutrition.consumer.recovery.failure`.
Prometheus/Grafana deployment remains the platform's separate telemetry decision.

API details and limits are in `contracts/openapi/public/nutrition.yaml`.
See [ADR 0014](../../../docs/adr/0014-autonomous-nutrition-service.md) for storage,
version/date semantics, retry behavior and the explicit integration deferrals.

## Local port after Notification merge

The shared Compose stack exposes Notification on localhost:8082. Run Nutrition
with `PORT=8083` when using that stack. Nutrition is not yet wired into the shared
Compose file: provide its own database and public Identity JWKS mount as above.
No additional domain service is needed for manual diary/water HTTP smoke tests.

## Decimal HTTP compatibility

The unreleased Nutrition contract now returns `Nutrition` fields as exact JSON
strings, for example `"calories":"9000000000000.001"`; nullable macros remain
JSON null. This is a breaking correction to the earlier PR contract. Generated
server/KMP models are regenerated from OpenAPI; clients must explicitly convert
strings to a decimal type for arithmetic. `NutritionInput` stays a bounded JSON
number (maximum 1000000, six fractional places after removing trailing zeros).
Database documents and domain events retain exact numeric values. Saved-dish
consumption documents both first-create 201 and idempotent-replay 200.

## Architecture atlas

The [HTML atlas](../../../docs/architecture/explorer/index.html) includes Nutrition
API flows, source-linked limits, its database, mounted public JWKS and actual
JetStream paths. Local implementation is distinguished from production wiring.
The former handwritten-map deferral is complete.
## Progress commit capture

See [ADR 0017](../../../docs/adr/0017-progress-day-boundaries.md). Before
allowing writes on a fresh Nutrition database, enable `wal_level=logical`,
provision `nutrition_progress_capture` and `nutrition_progress_replication`,
and run `ops/progress-capture.sql` as an operator. Provision replication
access only to the Nutrition database and restrict the credential to the
capture process. PostgreSQL's replication privilege can read WAL beyond a
single publication. Use a dedicated cluster or equivalent operator-enforced
credential and network isolation. Apply `ops/runtime-grants.sql` separately.

Run the same Nutrition JAR in a separate process with the single argument
`--progress-commit-worker`. Set `COOKIE_NUTRITION_DATABASE_URL`,
`COOKIE_NUTRITION_CAPTURE_USER`, `COOKIE_NUTRITION_CAPTURE_PASSWORD`,
`COOKIE_NUTRITION_REPLICATION_USER` and `COOKIE_NUTRITION_REPLICATION_PASSWORD`
for that process. Keep replication and capture credentials out of the HTTP
process. The worker persists evidence and the PostgreSQL position before
acknowledging WAL. The normal Nutrition publisher delivers the evidence.

Extend the operator-managed Nutrition durable filter to the exact deletion,
Nutrition cut and replay subjects in `service.yaml`. Publish grants come from
the descriptor, including the three Nutrition evidence/replay subjects.
Keep the slot and database position together in recovery. Creating a slot
after writes or replacing an invalidated slot cannot prove completeness.

По ADR 0022 недавние возвращают последнюю живую позицию по точному eatenAt,
при равенстве по mealId, внутри приёма с конца обеих коллекций. OFF объединяется
по значащим цифрам кода независимо от названия. Исходная строка последней
порции сохраняется. Для остальных источников важны название и идентификаторы
в каноническом формате UUID. Категория снимка необязательна. Для старых
записей без категории клиент показывает GENERIC. При чтении JSONB без признака
canonicalCarbs позиция и её итоги возвращают null для углеводов. Это правило
совпадает для недавних, дневника за день, точного повтора и сохранённых блюд.
Чтение не изменяет сохранённый документ или версию.
JDBC читает по 16 документов в транзакции и хранит до limit разных позиций.
Полный проход по живым приёмам владельца под блокировкой требует контроля задержки.
Breaking change в addDishToMeal. Клиент хранит UUIDv4 и команду до результата.
Ключ действует в рамках владельца и приёма до удаления аккаунта. При создании
группы 201, при повторе 200 с текущей группой, при расхождении или удалении
результата 409. Нормализация чисел сохраняет порядок позиций. Повтор не меняет
версии, события или факты Progress. Для createMeal вложенный DishInput без ключа.
Команда также принимает до пяти разных mediaIds. Их порядок входит в хэш.
Проверка новых фото проходит вне транзакции. При повторе возможен запрос
ссылок с attach=false. Новых событий привязки и изменений дневника нет.
KMP возвращает успешный ответ 201 или 200 для createMeal и addDishToMeal.
При 409 с кодом VERSION_OR_IDEMPOTENCY_CONFLICT обе команды возвращают
клиенту одну ошибку FoodConfirmationFailure с локальным текстом.

### Порядок обновления и откат V003

1. Закрыть добавление групп на входе. Применить V003 и runtime-grants.sql.
2. Обновить все экземпляры Nutrition, включая обработчики удаления. Оставить
   COOKIE_NUTRITION_DISH_CONFIRMATIONS_ENABLED=false. Это значение по умолчанию
   вне тестов и локальной сборки. Новая команда отвечает 503 до включения.
3. Только после обновления всех серверов выпустить новый KMP. Клиенту нужны
   baseUnit, nutritionPer100 и nutrition в recent-foods. Старый ответ этих
   полей не содержит. Проверить чтение дневника и удаление в тестовой среде.
4. Включить COOKIE_NUTRITION_DISH_CONFIRMATIONS_ENABLED=true на совместимых
   экземплярах и открыть POST для клиентов с clientGeneratedId.

Минимальная совместимая версия при откате — обработчик V003 из этого PR.
Закрыть POST и отключить флаг, сохранить V003, подтверждения и потребителя
удаления. После первой записи возврат обработчика V002 недопустим. Внешний
ключ заблокирует удаление meals и откатит tombstone вместе с inbox.
Обработчик V003 сначала ставит tombstone, удаляет подтверждения под RLS,
затем приёмы. Повтор события безопасен. Проверка — DishConfirmationMigrationTest.

### Повторы записи и обновление V004

Для одного действия сохраните команду KMP (`AddEntry`, `SaveDish` или
`ConsumeDish`) до известного результата. Храните её в пределах аккаунта.
Новое намеренное добавление получает новый UUID. После потери ответа повторите
прежнюю команду. Для `addFoodEntry` и `createSavedDish` ключ идёт в заголовке
`Idempotency-Key`. Тело, включая mediaId, и адресат входят в проверку. Порядок
ключей JSON и незначащие нули числа не влияют на результат. Создание даёт 201,
повтор возвращает актуальную версию того же объекта с 200. Иная команда или
удалённый результат дают 409. Без заголовка каждое добавление независимо.

Для `consumeSavedDish` передайте `expectedSavedDishVersion` из показанного
шаблона вместе с прежним `clientGeneratedId` команды. При конфликте перечитайте
шаблон и предложите пользователю заново проверить состав. Старые клиенты без
версии по-прежнему копируют текущий шаблон. Перенос между датами меняет версии
всех вложенных блюд и позиций для любых клиентов. После 409 перечитайте день.
Операции добавления без версии родителя не проверяют дату открытого экрана.

1. Приостановите запись и обработку удаления на время миграции. Примените V004
   и повторно выполните `ops/runtime-grants.sql` от владельца. Триггер удаления
   по tombstone работает с правами вызывающей роли, в том числе у обработчика V003.
2. Обновите проверку удаления в БД Nutrition по инструкции
   [Identity](../identity/ops/README.md) с `owner-sql --owner nutrition`.
   Для уже установленной функции замените в проверенном SQL только
   `CREATE FUNCTION erasure_evidence_v2.nutrition_check` на
   `CREATE OR REPLACE FUNCTION erasure_evidence_v2.nutrition_check`.
   Выполните всю транзакцию от владельца функции и таблиц.
3. Обновите все экземпляры HTTP до возобновления записи и выпуска клиента.
   Старый сервер игнорирует заголовок. После первого подтверждения при откате
   сохраните V004, права, обработку ключей и проверку версий. Закройте изменённые
   маршруты для старого сервера, пока совместимый обработчик недоступен.

## Съел

[Контракт интеграции с Planner](../../../docs/architecture/nutrition-planning-integration.md)
описывает версию назначения, проверку перед записью и асинхронную доставку.
Для выбора блюда из каталога передавайте selection, для завершённой партии
cookingSessionId и cookingSessionVersion. Начинать или завершать готовку для
записи не нужно. История по historyDishId и historyVersion создаёт независимую
копию с прежним количеством. Для добавки по плану используйте источник плана
и новый ключ. Для шаблона previewSavedDish и consumeSavedDish используют
одинаковые expectedSavedDishVersion и multiplier. По умолчанию множитель равен 1.

Выбор меры ограничен списком из предварительного расчёта. Шаг ввода независим
от сетки подбора. PLAN_FRACTION означает долю назначения, BATCH_FRACTION
относится к выходу всей выбранной партии. Для точного количества из назначения
сохраняется рассчитанная Planner сумма по строкам. Для другого количества
умножаем nutritionTotal на долю выхода и округляем один раз до тысячных.
Нельзя добавлять отдельные продукты внутрь снимка рецепта. Добавляйте их
отдельным блюдом. При переносе меняйте дату и время в исходной зоне.

Для исходящих вызовов укажите COOKIE_NUTRITION_RECIPE_ORIGIN и
COOKIE_NUTRITION_PLANNER_ORIGIN, а также пути к сменяемым файлам JWT
COOKIE_NUTRITION_RECIPE_TOKEN_PATH и COOKIE_NUTRITION_PLANNER_TOKEN_PATH.
Нужны отдельные токены с субъектом nutrition и аудиторией соответствующего
сервиса. HTTPS обязателен, кроме loopback в dev/test. Общий предел каждого
вызова 5 секунд, соединение до 2 секунд, ответ до 512 КиБ. При отсутствии
подключения недоступны только новые записи и расчёты с этим источником.
Ключи для внутреннего чтения задаются через COOKIE_NUTRITION_WORKLOAD_ISSUER
и COOKIE_NUTRITION_WORKLOAD_JWKS_PATH отдельно от ключей Identity.

Для ручного пересчёта используйте общий клиент NutritionClient.day. Внутренний
маршрут закрыт на внешнем ingress. Включите право публикации
`cookie.events.nutrition.plan_item_fact.changed.v1` и проверьте потребителя
Meal Planner. Новые факты хранятся в существующих meals и outbox_events.
После первой записи по рецепту не допускайте старые экземпляры к записи
или пересчёту итогов. Они не поддерживают снимки и отзыв связей. При откате
приостановите запись до запуска совместимой версии.

В совместном тестовом окружении смонтируйте только каталог
`.cache/meal-planner/nutrition-tokens` с файлами `meal_planner` и `recipe`
в Nutrition для чтения. Укажите эти файлы в настройках исходящих токенов.
Для входящих запросов используйте issuer `https://workloads.fixture.test`
и публичные ключи `workers.json` стенда. Подключите доверенный сертификат стенда.
Для взаимных запросов нужны общая сеть, приватные HTTPS-адреса поставщиков
и отдельная настройка адреса Nutrition в Planner. Автономный compose
Food Catalog не включает эти интеграции.
