# Recipe Service

Recipe owns culinary ingredients and profiles, independent drafts and immutable publications.
The public API and deletion worker run in the same process. A separate HTTPS process exposes editorial
operations only. Migration and principal provisioning use distinct non-web modes of recipe.jar.
[ADR 0021](../adr/0021-recipe-service.md) and the [service guide](../../backend/services/recipe/README.md)
describe the trust boundaries. The [integration design](recipe-meal-plan.md) assigns future consumer work.

## Client error handling

The [HTTP failure contract](../../backend/services/recipe/README.md#http-failures) covers
Spring argument binding, early body rejection and application errors. Recipe returns a
machine code and correlation ID. KMP selects messages locally. The Nutrition JVM client
decodes the same schema inside its existing response size and time limits. It exposes
no upstream body in its exception. Recipe still has no runtime Nutrition consumer.

## Editorial transaction

A client certificate identifies a registered SPKI. Basic auth verifies the individual password using
Argon2id. The process takes a shared principal lock and rechecks the credential epoch before invoking
an operation. A second transaction lock serializes editorial changes. The command receipt and audit
commit with the mutation. Provisioning holds the exclusive principal lock for rotation or revocation.

Each batch item has its own structural check and savepoint. Requirements group normalized names,
state, unit and any explicit editorial keys. The editor confirms profile bindings. An override wins
over a batch decision. Review resolves choices and calculates each version using the selected profiles.
Publication repeats the checks and verifies the digest, inserts a frozen document, builds its projection
in a database trigger and switches the card to the new revision. Restoring a prior revision creates
a draft with frozen profile values. An explicit conditional PUT with ingredient and profile keys on
all lines binds live values in one set-based insert. The operation matches normalized names or aliases,
state, unit and active profiles. It rolls back if any row fails. Rebinding a restored draft advances its
version and clears review, including when its JSON is unchanged. Archive blocks new cooks and keeps
prior sessions readable.

When editing B exposes stale batch binding A, all batch members of A lose confirmation in the same
transaction. A card using only A also loses its obsolete review. Repeated lines share one requirement
version increment and audit entry per command. Explicit revalidation refreshes the candidate list and
records the change once. A line with its own override stays independent.

## Serving and discovery

The domain uses local groups and stable line identifiers, whole requested servings and exact ratios.
The initial card uses a default variant. Catalog search reads current visible projections in PostgreSQL.
Each filter is evaluated on one eligible variant. Standard recipes search all variants. Builders use
the original default. Ingredient suggestions include a legal addition only when a free slot remains
and adding the line preserves all existing choices. Title tokens can also match the variant label.

`ingredientIds` means **any** of the requested ingredients. The UI can show “already included” and
“can be added” separately. With one free fruit slot, apple and banana may both match as alternatives.
Neither result promises both fruits fit together. A preview validates the actual selection and access.

A specified metric comes first. RELEVANCE prioritizes included matches, then available additions.
Without terms or ingredient IDs it orders by publication time, newest first. Title relevance and IDs
break ties. The per-card winner, final ordering and signed seek tuple use the same ranking.
The catalog revision is pinned during reads. Favorite pages also bind the preference revision.

## Catalog access

| Signed-in reader | Purchase quantities | Steps, cooking and catalog diary resolution | Change selection |
| --- | --- | --- | --- |
| Free STANDARD | Author variant | No | No |
| Free BUILDER | Default | Default | No |
| Demo or verified Pro | Allowed selection | Yes | Yes |

Every card shows nutritional totals and allergens. The separate `purchase` projection omits prepared
amounts, profiles, alternatives and instructions. Recipe does not order groceries. Shopping will need
to authenticate the account and verify the revision and selection again before accepting a cart.
The server checks RecipeAccessPolicy for all new protected uses. Prior completed sessions retain
their frozen composition after expiration. Demo is editorial access to one card. Production defaults
to Free pending a trusted entitlement service.

The session owns a zero-based index into the already filtered steps. Resuming leaves the snapshot
intact even if a new edition appears. For start and step, the command stores only the session ID,
original version, status and index. After verifying account ownership and the request hash, a retry
uses the pinned composition and start time, never a later index, measurement or completion time.
Cancellation returns only the cancelled status, ID and version. Deletion removes the session and receipts.

Completion never prompts for a measurement. Public responses suppress legacy COUNT prompts,
including on reads and receipt replay. Catalog and unmeasured completed sessions use expected yield. A correction changes the denominator for future
diary snapshots. Batch nutrients remain pinned. A repeat on the same algorithm and edition reuses
the batch after access checks and calculates a serving separately with line-level rounding.

## Variant measures

A v2 editorial document can specify [measures and planning limits](../../backend/services/recipe/ops/README.md#variant-measures)
per variant. The publication, review digest, planning projection, resolved composition and session
pin the same policy. Recipe returns Nutrition snapshot v2 with that policy, v1 when absent.
Use a verified current selection independently of any session, or the owner's completed batch.
A session in progress or cancelled returns 409 when used as a batch. Neither lookup changes progress.

Convert an amount to yield units as `amount × serving.value / unitsPerServing`. The denominator
for a fraction of a batch is its basis yield. A fraction of a planned assignment uses that
assignment's amount. A different unit needs its own equivalent. Manual servings can be smaller
than the planning minimum. The input step never changes the batch or its ingredient quantities.

## Editorial choices and retention

Roughly 300 cards justify both a direct draft and a batch workflow. The direct PUT validates explicit
keys. A report links only to its own current draft. Unchanged revalidation retains the review. Actual
changes to a selected binding invalidate it. Multiple measured profiles allow a single culinary item
such as ready-to-eat Greek yogurt 2% to have a 73 or 76 kcal per 100 g profile. These are illustrative
values. The launch brief includes overnight oats with 150 g of Greek yogurt. It provides no verified
pair of nutrient labels for that ingredient in the same state and fat percentage. Validate the need
for multiple profiles with a measured pair before treating the example as catalog evidence.
State and base unit must agree. Profiles do not identify retail products. Unknown fiber blocks
publication, while measured zero is valid. REQUIRES and EXCLUDES are the complete rule language.
Independent OPTIONAL lines start enabled. Use a choice with min zero for an initially disabled line.
If no rule refers to the group, every member can be added alone. The empty extension has the fewest
steps and the full extension contributes at most the group maximum. These checks cover independent
additions without enumerating all subsets. Rule-linked choices retain the search budget.

Operators need import results and receipts to trace the source of a draft, review conflicts and replay
a lost response. They are retained for the catalog lifetime, including archived editions. No timed
purge occurs in this release. Yield revisions are a restricted diagnostic record for investigating
changes to a session denominator. They follow the session lifetime and are removed with account data.
The history endpoint reads the current measurement. No public audit endpoint is exposed.

The card owns one preference. FAVORITE and DO_NOT_RECOMMEND replace each other. Manual search
keeps both visible. The catalog supports protein sorting and exposes difficulty as metadata.
Photo uploads and private URL resolution remain deferred to Media. An editor may supply a stable,
public HTTPS image for Planner in v2 metadata. The operator checks its host against
`cookie.recipe.photo-hosts` at save, review and publication. Recipe copies the URL into the
immutable candidate alongside its reviewed timing and makes no network request for the image.
A quick completed session supports “already cooked” in one request. These are server
contracts. A mobile screen, plan start and store checkout remain separate integrations.

## Account transaction

The account UUID comes from a verified Identity token. Under READ COMMITTED, a transaction takes a
shared lock for reads or exclusive lock for writes. A separate statement checks the permanent tombstone
before a replay lookup or mutation. Session queries include the account UUID. A partial unique index
protects one active cook per account and card. Account deletion commits an inbox receipt, tombstone
and aggregate deletion before ACK. See [recovery](../../backend/services/recipe/ops/recovery.md).

Nutrition resolution requires ES256 workload authority for Nutrition and a separate delegated user.
Its generated client has a five-second deadline and a 512 KiB ceiling. The internal call is provider_ready.
No Nutrition runtime dependency, public diary route or automatic diary entry is introduced.


## Concurrency and evidence

A verified entitlement carries its expiry across the local lock wait. A repeated configuration
derives both summary and composition from the same canonical selection. Equal STANDARD ranking
keys prefer the default within a card. New editorial commands serialize on advisory key (91,4).
Provisioning uses (91,2) and the operator login lock. Only the visibility change at commit takes
(91,1) exclusively. Removal of a draft increments affected requirement and batch versions.
A stale mapping fails before remaining drafts can be modified.

Personal writes check delivery safety under the shared (91,3) lock after the account lock.
An independent stream metadata report lets the production API retain its restricted NATS ACL.
The PostgreSQL guard persists a suspected gap across restarts. A security-definer postcondition
verifies the erased parent is absent even if a changed row policy hides it from the caller.
See [operator recovery](../../backend/services/recipe/ops/recovery.md) and
[review evidence](../reviews/recipe-service.md).

## Редакционные профили планирования

Документы v1 остаются читаемыми. Только v2 может содержать planningProfiles. Каждая конфигурация
ссылается на один вариант и явный набор ключей OPTIONAL, CHOICE и шагов. Recipe переводит ключи
в идентификаторы публикации, применяет RecipeResolver и проверяет точное совпадение аллергенов.
Редактор подтверждает ограничения и условия распределения для каждого состава. Доступны исходные
варианты и до четырёх дополнительных конфигураций на публикацию. Метка mealPrep не даёт разрешения
на распределение по разным дням.

При создании или замене учётных данных provisioner явно указывает --confirm-planning
и/или --revoke-versions. Без флага соответствующее полномочие снято. Права проверяются после
блокировки и при повторе команды. Отзыв применяется к конкретной опубликованной версии навсегда.
Команда CLI revoke требует --path с редакционным ключом, --version с редакционной ревизией
и --recipe-version с номером публикации. В каталоге отозванная версия недоступна.
Сессия сохраняет исторические количества, а ответы и повторные квитанции скрывают инструкции.

## Внутренний подбор

У Planner пять операций. Пользовательские candidates, resolve и pins требуют workload и пользовательский
токен с действующим Pro. Фоновые операции требуют workload и отдельное подписанное поручение для Recipe
с конкретной неделей, аккаунтом, циклом, задачей и областью чтения. Смешанные заголовки запрещены.
При отсутствии доверенного источника разрешений доступ закрыт.

Оба POST-запроса подбора только читают каталог. До ограничения страницы Recipe ищет
подстроку titleContains в нормализованном названии с теми же правилами, что и каталог.
В режиме ручного поиска alternativeScope связывает запрос с планом, ревизией, позицией
и контекстом пользователя. Для ручного поиска доступно до 15 конфигураций на страницу,
для остальных запросов до 50. В каждом случае просматривается до 100 конфигураций
и возвращается до 512 КиБ. При наличии nextCursor следует повторить тот же запрос
с cursor даже после пустой страницы. Курсор подписан для фильтров, режима и scope.
При смене каталога, предпочтений или через 15 минут Recipe возвращает 409 CANDIDATE_SET_STALE.
Поиск нужно начать заново. Изменённый курсор или другие фильтры дают 400 INVALID_CURSOR.
Ручной поиск и прямой запрос по explicitRecipeId сохраняют DO_NOT_RECOMMEND с пометкой.
Оба режима запрещены для фонового планирования. При изменении объёма Planner запрашивает
рецепт по ID и сверяет версию, выбранный состав и редакционную проверку до точного расчёта.
Пакет точного расчёта содержит 1–10 приготовлений, максимум 1 МиБ в ответе. Ошибка допуска
одной конфигурации не отменяет остальные результаты. Значения для половин порций получены из
исходных рациональных количеств с округлением каждой строки до трёх знаков.

Редакция ингредиента меняет его версию. Новые применения требуют совпадения всех использованных
версий с подтверждённым составом. После восстановления старой публикации редактор заново
привязывает актуальные профили перед подтверждением для планирования.

## Плановый старт

Поле plannedCookId доступно только для обычного старта. Под блокировкой аккаунта Recipe
сначала сверяет ключ и хеш. Для нового ключа и того же назначения возвращается текущая
сессия владельца, если совпадают версия, вариант, выбор и число порций. Новое обращение
к Planner в этом случае не требуется. Повтор прежнего ключа восстанавливает квитанцию.

При новой привязке Recipe один раз читает назначение через getPlannedCookAssignment с workload
и токеном пользователя. До локальной транзакции проверяются ограничения User и срок подписки.
Для этого нужны plannerOrigin, plannerWorkloadPath, userOrigin, userWorkloadPath, fixtureOrigin
и fixtureCredentialPath. Проверка подписки у отдельного издателя доступна в dev и test.
Замена до чтения даёт конфликт. При замене после чтения сохраняется исходная связь.

Под блокировкой Recipe снова проверяет удаление, ключ, сессию, срок доступа и закреплённый
состав. Сессия, квитанция и [событие](messaging.md#recipe-service) фиксируются вместе.
Подтверждения Planner нет. После сбоя базы исход уточняют тем же ключом. Сохранённый отказ
имеет `plannedStartState=ABORTED`. См. [порядок обновления](../../backend/services/recipe/ops/recovery.md#transition-to-linked-cooking-events).
