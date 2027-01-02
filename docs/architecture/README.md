# COOKie architecture

Каноническое, версионируемое и пригодное для LLM описание целевой архитектуры.

[Интерактивный атлас](explorer/index.html) показывает реализованные сервисы,
все активные HTTP-операции, события, пути запросов и таймауты со ссылками на
код. HTML открывается локально без backend. Обновление и добавление сервисов:
[руководство атласа](explorer/README.md), `make architecture-build`.

[Рецепты, готовка впрок и дневник](recipe-meal-plan.md) — целевые контракты, сквозные примеры и задачи на ревью.

## Authority

1. Accepted ADR определяют долгоживущие технические решения.
2. YAML в `model/` определяет сервисы, события и синхронные зависимости.
3. Markdown в этом каталоге объясняет семантику и инварианты.
4. [Miro board](https://miro.com/app/board/uXjVGuhJKXc=/) — визуальное зеркало и
   источник исходной декомпозиции, но не канонический текстовый контракт.
5. Код и deploy-конфигурация должны соответствовать пунктам 1–3.

Если Miro и Git расходятся, нельзя молча выбирать одну версию: создаётся ADR или
атомарное изменение модели и доски. Пользовательские решения, зафиксированные в
ADR 0003–0022, имеют приоритет над более старым содержимым доски.

## Reading order for an LLM

1. `overview.md` — границы системы и общая топология.
2. `model/services.yaml` — владельцы данных и назначение сервисов.
3. `model/events.yaml` — event envelope и каталог сообщений.
4. `model/sync-calls.yaml` — разрешённые синхронные зависимости.
5. `http-contracts.md` — OpenAPI ownership и генерация transport-кода.
6. `mobile-auth.md` — coordinator, secure storage и auth retry lifecycle.
7. `service-access-control.md` — clients, workload identity и caller policies.
8. `messaging.md` — точная семантика outbox/inbox.
9. `observability.md` — правила наблюдаемости.
10. `notification.md` — reminder rules, contracts and delivery guarantees.
11. `service-platform.md` — стандартная оболочка и lifecycle Kotlin-сервиса.
12. [ADR 0031](../adr/0031-health-goals.md) — профиль в User, расчёт, подтверждение целей и первый вес в Health, передача данных в Planner и Progress.
13. `miro-snapshot.md` — происхождение модели и найденные расхождения.
14. `../adr/` — причины принятых решений.

## Non-negotiable invariants

- Backend и Mobile BFF: Kotlin/JVM; edge gateway: Caddy.
- Каждый stateful domain service владеет собственной PostgreSQL БД/схемой.
- Чужие таблицы нельзя читать или изменять напрямую.
- Межсервисные события идут через NATS JetStream.
- Каждый event publisher использует transactional outbox; каждый event consumer
  использует idempotent inbox. Неиспользуемый messaging role заранее не
  создаётся.
- Доставка at-least-once, поэтому consumers идемпотентны.
- Синхронный вызов разрешён только если записан в `sync-calls.yaml`.
- Internal operation доступна только authenticated workload из callee-owned
  caller allowlist; network location и caller-controlled headers не являются
  identity.
- Redis хранит только ephemeral state, перечисленный в `services.yaml`.
- Grafana — единая точка просмотра telemetry; конкретные data sources пока TBD.
- Внешний клиент входит через Caddy; агрегированные mobile screens обслуживает
  Mobile BFF.
- OpenAPI является источником generated server transport interfaces/models и
  HTTP clients; generated code вручную не изменяется.
- Internal client создаётся один раз на callee в отдельном Gradle module; единый
  aggregate clients artifact и per-caller реализации запрещены.
- Kotlin-сервисы создаются через общий template и используют проверяемые build,
  runtime, observability, persistence, messaging и testing conventions.
- Общая service platform не содержит business models или business services.
- Health Data Service владеет доменными данными здоровья, но никогда не владеет
  `/healthz` или `/readyz` других компонентов.
- JDK/framework и Identity publisher profile зафиксированы ADR 0008 и
  `messaging.md`. Начальный single-VM production topology зафиксирован ADR 0012;
  Notification consumer/delivery policy and production expansion are fixed in
  ADR 0013. Target HA topology and telemetry backends remain `TBD`.

[ADR 0032](../adr/0032-cheat-days-and-travel.md) описывает синхронизацию IANA-зоны телефона,
заморозку серии и возврат места в лимите User при полностью пропущенной дате.

[ADR 0033](../adr/0033-diary-streak.md) разделяет закрытие суток и окончательный
зачёт за дневник после двух следующих открытий.

## Updating the model

Изменение границы сервиса требует одновременно проверить OpenAPI, события,
синхронные вызовы, DBML, deploy и ADR. Новое событие добавляется в
`model/events.yaml` в том же PR, где добавляются producer и consumers.

## Autonomous Nutrition

[ADR 0014](../adr/0014-autonomous-nutrition-service.md) records the implemented
Nutrition boundary, aggregate snapshots and Notification-compatible events.
Recipe import remains planned. [Media](../adr/0018-media-service.md) supports private photos and optional Nutrition integration. Notification #20 is now in main. The atlas includes current contracts, handwritten Nutrition flows/facts and
topology, with local implementation distinguished from production wiring. A separate test now runs real Nutrition HTTP,
PostgreSQL/outbox, JetStream and the Notification JAR consumer through persisted
projections. This ingestion E2E does not establish scheduler/provider delivery.

[Food Catalog и перенос снимков в дневник](food-catalog.md) · ADR 0022

## [Recipe Service](recipe-service.md)

[Recipe](../../backend/services/recipe/README.md) consumes account deletion through recipe-lifecycle-v1.
Run make recipe-test for local checks. See [ADR 0021](../../docs/adr/0021-recipe-service.md).
