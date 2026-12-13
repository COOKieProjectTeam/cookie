# Food Catalog и Nutrition · проверка границ

Текущая база после PR №62 и №67 — `90a2cadf565fc85c2536f4657801c1efad5861a9`.
Предыдущая база после интеграции Media из PR №64 — `5786486bcc53f1e16dda6cac9af40088e78310eb`.
Исходная проверка регрессий проведена на `c09fb509da9f67abf10d9f905843356c5ef45a14`. Для каждого
нового HEAD фиксировать полный SHA и запуск GitHub Actions в описании PR.
Код рассчитан на первый запуск без пользовательских данных. Существующее
техническое состояние, включая позицию репликации, сохраняется.

## Наблюдения на локальном стенде 12 декабря 2026 года

| Гарантия | Участок | Проверка и результат | Предел доказательства |
|---|---|---|---|
| Каталог публикует только поиск и карточку | [food_catalog.yaml:50](../../contracts/openapi/public/food_catalog.yaml#L50) | Bundle содержит 50 путей и 67 операций с учётом Media, пять операций пользовательского каталога остаются в planned | Внешний ingress не менялся |
| Проверка до чтения и после ожидания | [FoodController.kt:39](../../backend/services/food_catalog/src/main/kotlin/com/cookie/food_catalog/api/FoodController.kt#L39) | FoodCatalogAuthenticationTest проверил подпись, поля JWT, ротацию, прекращение доверия на 300-й секунде. AccountDeletionIntegrationTest подтвердил 401 и 403, повтор события и карантин | После последней проверки уже отправленные байты не отзываются |
| Общий снимок | [SearchSnapshotStore.kt:56](../../backend/services/food_catalog/src/main/kotlin/com/cookie/food_catalog/infrastructure/redis/SearchSnapshotStore.kt#L56) | searchSnapshotIntegration, 43 позиции, 20/20/3, один вызов, 400 при подмене, 410 при потере | Не измеряли смещение часов между машинами |
| Общий лимит | [budget.lua:30](../../backend/services/food_catalog/src/main/resources/budget.lua#L30) | Две JVM, одна отправка одинакового поиска, общий 429 и 503 при потере состояния. FoodCatalogRecoveryE2eTest проверяет повторное открытие журнала при недоступном Redis | Нет подтверждения реальной топологии NAT и отказа диска |
| Недавние | [NutritionService.kt:66](../../backend/services/nutrition/src/main/kotlin/com/cookie/nutrition/NutritionService.kt#L66) | [NutritionIntegrationTest.kt:176](../../backend/services/nutrition/src/test/kotlin/com/cookie/nutrition/NutritionIntegrationTest.kt#L176) на базе вернул 150 вместо 100. На исправленной версии вернул 100, переименование не добавило дубль | Стоимость чтения всей истории не измеряли |
| Повтор без новых эффектов | [NutritionService.kt:202](../../backend/services/nutrition/src/main/kotlin/com/cookie/nutrition/NutritionService.kt#L202) | [NutritionIntegrationTest.kt:255](../../backend/services/nutrition/src/test/kotlin/com/cookie/nutrition/NutritionIntegrationTest.kt#L255) на базе вернул второй 201. После V003 вернул 200 и прежний id, число событий не изменилось. Проверены конфликт, удаление и повтор при 50 группах | Клиент сохраняет ключ и состав до получения ответа |
| Реальное тело запроса | [FoodSnapshotMapper.kt:49](../../apps/mobile/shared/src/commonMain/kotlin/com/cookie/mobile/food/FoodSnapshotMapper.kt#L49) | Generated KMP на JVM отправил числа и пропустил неизвестные ключи. Ключ для добавления обязателен только у AddDishToMealInput | Android и iOS targets отсутствуют |
| Потеря ответа и повтор после остановки процесса | [FoodCatalogProcessE2eTest.kt:72](../../backend/services/food_catalog/src/test/kotlin/com/cookie/food_catalog/FoodCatalogProcessE2eTest.kt#L72) | Прокси получил 201 и оборвал соединение. После перезапуска ответ 200. Новая команда с двух JVM вернула 201 и 200. Итог 160 ккал, белки 21,75 г, жиры 5 г, углеводы 7 г. Клетчатка неизвестна | OFF заменён управляемым HTTP-сервером |
| Журнал и проекция | [NutritionService.kt:296](../../backend/services/nutrition/src/main/kotlin/com/cookie/nutrition/NutritionService.kt#L296) | В PostgreSQL latest_seq и captured_seq равны 3. Progress получил 160 ккал. Замена и исчезновение карточки сохранили прежний дневник. Удаление через Identity закрыло обе службы для А и сохранило кэш для Б | Восстановление пропуска за пределами retention требует сверки |
| Перезапуск | [progress-capture.sql:19](../../backend/services/nutrition/ops/progress-capture.sql#L19) | Повтор Flyway и выдачи прав на технических томах. У обеих служб readyz вернул 200. Позиция активного слота продвинулась без сброса | Откат production не выполнялся |

Оба исходных отказа Nutrition воспроизведены добавлением регрессий в
изолированную копию указанной базы. Команда для повторения на текущем коде
`./gradlew :backend:services:nutrition:integrationTest --tests '*lastOffPortion' --tests '*retryDishConfirmation'`.

При одновременном запуске десяти JVM в одном тестовом кластере PostgreSQL
исчерпал подключения. WAL остановился на втором факте из трёх. Увеличили
max_connections только в фикстуре. Отдельный повтор проверил все три факта.
У Health наблюдался таймаут ожидания тестовой почты. Повторный запуск прошёл.
Два пересекающихся запуска Gradle повредили временный отчёт, отдельный запуск
processE2e завершился успешно.

## Повторное ревью

На промежуточной ревизии `313efd43` два независимых статических обзора
выявили пробел в обработке незакрытых резервирований, доверие к сохранённому
durable после длительного разрыва и несовместимость тестового пропуска WAL с
защитой слота. Регрессии unresolvedFileReservationNeverExpiresIntoPermission
и anUncommittedRetryAfterCannotDisappearWithTheWindow падали на старом
лимитере. Если ответ с Retry-After потерян, разрешить новые отправки по таймеру
нельзя. До сохранения результата сериализуем отправки по каждому источнику.
Оператору нужна независимая сверка последнего ACK, времени и retention перед
запуском. Автоматического восстановления пропущенного удаления нет.

При первой полной сборке тест Nutrition воспроизвёл запрет инициализации
слота после записи. Проверяем отказ, затем воспроизводим утерю маркера
только под владельцем тестовой БД. Progress при опросе мог получить
промежуточный снимок с неизвестной целью воды или калорийностью.
На ревизии `4339e196` повторился отказ чтения calories.consumed из null.
Теперь перед приведением полей проверяем их наличие через утверждение
Awaitility и продолжаем ждать тех же целевых значений.
В сквозной проверке доступ закрывается после локального tombstone,
проверяем его до контрольного HTTP-запроса, чтобы этот запрос не попал в
остаточное окно доступности и не исказил число вызовов OFF.

На `090b6922` в Chrome выбор Food Catalog добавлял ложное проектное ребро
к Redis уведомлений. Регрессия Catalog exposes OFF воспроизвела ошибку.
Для каталога теперь выбирается только выделенный Redis. На узком экране
карта прокручивается к выбранному узлу внутри видимой области.

## Совместимость с Media из PR №64

Команда добавления блюда сохраняет упорядоченные mediaIds вместе со снимком.
[Проверка повтора с фотографией](../../backend/services/nutrition/src/test/kotlin/com/cookie/nutrition/NutritionIntegrationTest.kt#L203)
охватывает недоступность проверки перед созданием, единственную привязку,
повтор при недоступности ссылок и конфликт при подмене ID. Тест использует
PostgreSQL и подставной MediaResolver. HTTP-тело KMP проверяет DishConfirmationClientTest.
Результаты прогона для конкретного SHA фиксируются в PR. Локальный порт
Food Catalog перенесён на 8089. Порты 8087 и 8088 остаются за Media.
На промежуточной ревизии 83c080e тест атласа воспроизвёл ошибку в маршруте
Food Catalog. Операции должны показывать локальный Caddy, поскольку в production
публичный маршрут не подключён. Тест KMP также выявил передачу компактного UUID
фото в 32 символа. Клиент приводит ID к форме с дефисами до проверки дубликатов
и сохранения команды. Серверный формат UUID не менялся.

## Ответ на ревью PR №61 · 13 декабря

Проверены оба отзыва и 20 обсуждений на `b3fd7942`. В изолированной копии
этой ревизии новые проверки воспроизвели следующие отказы.

| Инвариант | Регрессия | Наблюдение до исправления |
|---|---|---|
| Одна отправка на резерв | oneGetCannotRetryBelowTheBudget | При обрыве до заголовков JDK отправил два GET |
| Статус до чтения тела и общий срок | errorStatusSurvivesLargeAndTruncatedBodies, firstRetryAfterIncludesTheJournalWindow, redisRetryAfterIncludesTheMinuteWindow | Терялся 429, короткий Retry-After игнорировал местную паузу |
| Бюджет на всю минуту | journalWindowCoversSubmissionAfterReservation, redisWindowCoversSubmissionAfterReservation, journalWaitsForBriefContentionBeforeRecordingOutcome | Время бронирования предшествовало отправке. Краткая конкуренция мешала записи исхода |
| HTTP и readiness | FailureStatusTest, mvcAndFilterShareAnErrorEnvelope, readinessTracksRedisAndLivenessStaysIndependent | Вместо 405 и 500 выдавался 503, отсутствовал Bearer, пауза контейнера Redis оставляла readyz зелёным |
| Форматы OFF, выдача и порции | RussianFoodRankingTest, servingBasisComesFromTheSelectedInputSet | Потеря бренда и порции, запрос в 121 символ принят, бренд вытеснял точное название |
| Количество и идентичность | FoodSnapshotMapperTest, equivalentOffRecent, recentUuidCaseAndLegacyCarbs | Значение 100 переносилось из граммов в PIECE. Эквивалентные коды и варианты регистра UUID дублировались |
| Зависимости и оценка | test_catalog_process_inputs, test_expired_token_resumes_without_replaying_answers | Пропущен внутренний контракт Progress, лишние проверки чужих тестов. Симуляция остановилась на 91-м запросе без возможности продолжить |

Два независимых статических обзора охватили каталог и бюджет, KMP, Nutrition
и удаление. На промежуточном варианте отдельно воспроизведены потеря паузы
503 у соседней реплики, противоречивые поля порции и недопустимый ключ
категории в снимке. Итоговый SHA и прогоны привязаны к описанию PR.

Сравнение с открытым PR №68 на `1d22c771` ограничено потоковым RecentFoods
и декодированием старых углеводов. При объединении сверить оба файла и тесты
снова. Полное сканирование приёмов под блокировкой остаётся. Команда и
V003 остаются в одном PR по согласованному объёму. Отдельный режим журнала
сохранён для выделенной VM, переключения при аварии нет. Персональные блюда
с фотографиями и порции без массы остаются отдельным сценарием Nutrition и Media.

## Повторное ревью PR №61 на 1b581d55

В отдельной копии этой ревизии запущены регрессии из исправленной ветки.
Фикстуры синтетические. В таблице приведены результаты до исправлений.

| Сценарий | Наблюдение | Проверка исправления |
|---|---|---|
| Набор только с unspecified_nutrients | Пригодный сосед не использовался. С реальным Redis дважды вызван загрузчик первого товара, второй получил 503 без вызова | unspecifiedInputDoesNotMaskAnotherSetOrBreakTheEnvelopeCheck и anUnspecifiedProductDoesNotPauseOtherBarcodes проверяют оба порядка, 422 для единственного пустого набора и немедленное чтение другого товара |
| Явная и вычисленная энергия | При наличии value_computed в другой единице карточка вернула 422 | computedEnergyCannotOverrideOrReplaceDeclaredEnergy проверяет преобразование 100 ккал или 418,4 кДж на 50 г в 200 ккал на 100 г. Одной вычисленной энергии недостаточно |
| Старая позиция в PostgreSQL | Недавние вернули null, день и повтор создания вернули 12. У сохранённых блюд также читалось неподтверждённое число | recentDayAndCreateReplayAgreeOnCarbohydrates, recentUuidCaseAndLegacyCarbs и savedDishReadsAlsoRespectTheCarbohydrateMarker проверяют позицию, итоги, смешанный состав и отсутствие новых событий при повторе |
| Ответы KMP | При конфликте create возвращал исходный HTTP-ответ | createAndAddUseTheSameConfirmationContract декодирует 201 и 200 и различает код и статус отказа в обоих POST |

Применён общий путь чтения JSONB из PR №68. При объединении сохранить
обработку часовых поясов из той ветки и очистку подтверждений до удаления
приёмов из этой. Изменений формата JSONB и миграций по замечаниям нет.
Условия выбора бюджета описаны в [README каталога](../../backend/services/food_catalog/README.md#L19).
Результаты на итоговом SHA и ссылка на CI находятся в описании PR.

## Повторное ревью PR №61 на 50633f66

[Карточка с пустым агрегатом](https://github.com/COOKieProjectTeam/cookie/pull/61#discussion_r4901139718).
В копии 50633f66 тест anUnspecifiedProductDoesNotPauseOtherBarcodes с настоящим
Redis и локальным HTTP-сервером воспроизвёл два 503 подряд. До сервера дошёл
только код 751. Без aggregated_set тот же сценарий проходил. После исправления
обе формы дают 422 для 751, затем 200 ккал на 100 г для 752. До сервера доходят
ровно 751 и 752. Повторное чтение 752 обслуживает кэш.
Тест metadataOnlyAggregateFallsBackWithoutMaskingCorruptData проверяет выбор
пригодного input_set и отказ 503 при повреждении структуры.

## До включения трафика

* Владелец разрешил только offline. [Корпус и методика](../../backend/services/food_catalog/quality/method.md) проверяют 100 фраз. Результат нового алгоритма неизвестен, порог 80/100 открыт. Предыдущие 39 и 41 к этому алгоритму не относятся.
* Подтвердить разрешённый режим Search-a-licious, реальные бюджеты IP, контакт и условия лицензирования данных. Коммерческая применимость требует отдельной проверки.
* Проверить production TLS с подменой SAN и CA, отрицательные сценарии ACL, потерю диска, retention и внешние экспортёры трасс. Локальные журналы и счётчики не доказывают поведение всей цепочки мониторинга.
* Выполнить [порядок обновления V003](../../backend/services/nutrition/README.md#порядок-обновления-и-откат-v003). Даже при закрытом POST сохранять обработчик удаления V003. Сохранить подтверждения, слот, том каталога и durable. ACK потребителя не завершает распределённое удаление Identity.
* Зеркало Miro ожидает разрешения. Добавить только публичный GET /v1/auth/jwks из Food Catalog в Identity по TLS без контекста пользователя. Связи с Recipe нет. Настройки защиты main не менялись.
