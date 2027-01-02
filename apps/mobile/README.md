# Mobile client

Целевой клиент — Kotlin Multiplatform для Android и iOS. Общая бизнес-логика,
модели, сеть и UI должны находиться в Kotlin; iOS сохраняет минимальный Xcode
wrapper, необходимый для подписи и запуска приложения.

Текущий каталог задаёт границы source sets:

```text
shared/src/
├── commonMain/   общий Kotlin-код
├── androidMain/  Android-реализации expect/actual
└── iosMain/      iOS-реализации expect/actual
```

Gradle/Xcode bootstrap намеренно не зафиксирован до выбора application ID,
Apple bundle ID и signing team. После их определения проект следует создать
официальным Kotlin Multiplatform wizard и сохранить эти границы каталогов.

Public HTTP transport client генерируется из активных OpenAPI-контрактов задачей
`compileKmpPublicClient`. Общие сценарии реализованы в `AuthCoordinator` и
`EmailFlow`, тесты запускаются через `./gradlew :apps:mobile:shared:jvmTest`.
Порядок обновления сессии, обработки ссылок и восстановления после сбоя описан в
[архитектуре мобильного входа](../../docs/architecture/mobile-auth.md).

Реализация через Android Keystore и iOS Keychain остаётся заблокирована тем же
незавершённым platform bootstrap. Хранить registration proof или refresh token
в preferences, логах, URL либо синхронизируемом backup запрещено.

Push на обеих платформах использует Firebase Cloud Messaging. После platform
bootstrap нужно подключить Firebase Messaging SDK, запросить разрешение ОС,
отправлять FCM registration token через `POST /v1/notifications/devices` после
входа и при обновлении токена, а также задать timezone в настройках Notification.
Поле `platform` сохраняет значение `IOS` или `ANDROID`; токен на обеих платформах
непрозрачный и регистрозависимый. Сырой APNs device token в API не передаётся.
Для iOS ключ APNs загружается в Firebase. Миграция V006 отключает старые iOS
APNs-привязки: приложение должно зарегистрировать FCM-токен заново.
Native push SDK и coordinator регистрации устройств пока не реализованы.

## Съеденная еда

При открытии дня загрузите `FoodCommands.day(date)`. У
[DiaryScreen](shared/src/commonMain/kotlin/com/cookie/mobile/food/DiaryScreen.kt)
есть подсказка `editingHint`, признак правки выбранной даты `editable` и список
`editableDates`. Обновляйте состояние при возврате на экран, изменении зоны
профиля и при `needsRefresh`. Пока нет подтверждённых границ, показывайте историю
только для просмотра.

Для «Сейчас» берите пару `eatenAt` и `date` из `nowSelection()`. Для выбранного
прошлого момента используйте `dateFor(eatenAt)`. Если результат пуст, проверьте
время или обновите календарь. Передавайте фактическую зону отдельно.
При переносе должны быть доступны и исходная, и целевая даты. При потере
ответа повторите уже сохранённую команду с тем же ключом и временем,
даже если список доступных дат изменился. При конфликте обновите день.

## Ошибки загрузки фото

Для запросов к Media используйте [`mediaCall`](shared/src/commonMain/kotlin/com/cookie/mobile/MediaCall.kt),
например `mediaCall { api.createMediaUpload(key, request) }`. Успешный вызов
возвращает тело ответа. При ошибке `MediaRequestException` содержит причину
`problem`, HTTP-статус при наличии и проверенный UUID запроса `requestId` для
поддержки. Поле `retryAfterSeconds` заполняется, если сервер передал
положительное число секунд в `Retry-After` при 429 или 503. Интерфейс может
отложить повторную попытку на этот срок. Адаптер сам не повторяет запросы
и передаёт отмену корутины вызывающему коду.

[Текст для загрузки фото](shared/src/commonMain/kotlin/com/cookie/mobile/PhotoUploadMessage.kt)
клиент выбирает через `MediaRequestException.photoUploadMessage()` по HTTP-статусу,
коду и причине квоты. При 409 он различает неподтверждённое фото и конфликт
резервирования. Для несовместимых сочетаний статуса и кода, неизвестных
кодов и ответов без корректного JSON предусмотрено общее сообщение.
Прямой обмен с S3 через `PhotoTransfers` обрабатывается отдельно.
