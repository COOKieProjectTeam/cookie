# Architecture Decision Records

ADR фиксируют долгоживущие технические решения. Имя файла:
`NNNN-short-title.md`. Статусы: `proposed`, `accepted`, `superseded`.

## Index

### Веб-приложения

- [0026 — Веб-приложения Ritoma](0026-frontend-architecture.md)

### Платформа, сервисы и мобильный клиент

- `0001-repository-boundaries.md` — границы code/product/labs repositories.
- `0002-kotlin-multiplatform-client.md` — общий Android/iOS client.
- `0003-kotlin-backend.md` — Kotlin/JVM backend services.
- `0004-transactional-messaging.md` — NATS JetStream, outbox и inbox.
- `0005-openapi-code-generation.md` — contract-first handlers and clients.
- `0006-kotlin-service-platform.md` — единый production-ready путь для Kotlin-сервисов.
- `0007-synchronous-service-access.md` — per-callee clients и service-to-service access control.
- `0008-identity-service-pilot.md` — JVM/framework/toolchain и первый production vertical slice.
- `0009-identity-security.md` — email/password policy, tokens, keys and encrypted email events.
- `0010-per-service-public-openapi.md` — service-owned public contracts and generated active bundle.
- `0011-account-deletion-lifecycle.md` — asynchronous account deletion, immediate access closure and staged distributed cleanup.
- `0012-yandex-single-environment-deployment.md` — local dev, один минимальный Yandex production и per-service image delivery.
- `0013-notification-service.md` — Notification, durable inbox/delivery, Redis scheduling and expanded production.

- [0014 — Autonomous Nutrition](0014-autonomous-nutrition-service.md): independent
  diary/water service, snapshots, transactional events and deferred integrations.

- `0015-user-service.md` — User profile/goals, lifecycle and Health-owned calculation dependency.

- [0016 — Health data, nutrition assessment and goal acceptance](0016-health-data-service.md)
- [0017 — Progress day boundaries and achievements](0017-progress-day-boundaries.md)

- [0018 — Прямой обмен фотографиями с S3](0018-media-service.md)
- [0019 — Ошибки Media API](0019-media-errors.md)
- [0020 — Восстановление пропущенных заявок на удаление](0020-deletion-reconciliation.md)
- [0021 — Recipe Service](0021-recipe-service.md)
- [0022 — Open Food Facts и подтверждение группы дневника](0022-food-catalog-off-and-diary-confirmation.md)
- [0023 — Месячный лимит и время фиксации CHEAT_DAY](0023-calendar-override-commit.md)
- [0024 — Delegated planning access](0024-delegated-planning-access.md)
- [0025 — Meal Planner service](0025-meal-planner-service.md)
- [0026 — Веб-приложения Ritoma](0026-frontend-architecture.md)
- [0027 — Регистрация, управление доступом и завершение удаления](0027-identity-account-flows.md) (на ревью)
- [0028 — Браузерные сессии Ritoma](0028-web-bff.md)
- [0029 — Вход двух владельцев через Identity](0029-owner-authentication.md) (на ревью)
- [0030 — Синхронное подтверждение целей и фоновая запись первого веса](0030-synchronous-goal-acceptance.md)
- [0031 — Профиль в User, подтверждение целей и первый вес в Health](0031-health-goals.md) (на ревью)
- [0032 — Читдэй сохраняет серию и возврат при пропущенной дате](0032-cheat-days-and-travel.md) (на ревью)
- [0033 — Серия за ведение дневника](0033-diary-streak.md) (на ревью)
