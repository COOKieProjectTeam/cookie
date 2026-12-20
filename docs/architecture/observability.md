# Observability

Grafana is the common operator interface for backend health and event delivery.
All Kotlin services, workers, Caddy, PostgreSQL, Redis and NATS JetStream must be
observable there.

Каждый deployable component предоставляет собственные `/healthz` (liveness) и
`/readyz` (readiness). Они не требуют user/workload credential на уровне
приложения, чтобы проверка живости не зависела от authentication stack. Target
production deployment обязан разрешать доступ только orchestrator/operator
network. Public Caddy не должен проксировать component probes или добавлять их
в product OpenAPI.

Caddy предоставляет собственные liveness/readiness probes на отдельном
operator/runtime listener или route, выбранном deployment. Они показывают
состояние самого gateway, не вызывают backend probes и не предназначены для
mobile client. Эти endpoints также не проксируются в Health Data Service.

## Required signals

Messaging signals применяются по роли: outbox metrics обязательны для event
publishers, inbox/consumer metrics — только для event consumers.

- HTTP request rate, latency and error rate by route and service.
- Worker throughput, failures and execution latency.
- Outbox pending age/count, publish attempts and failures by service/event type.
- Inbox processed/duplicate/failure counts and consumer lag.
- JetStream consumer lag, redeliveries, advisories and dead-letter volume.
- PostgreSQL pool saturation, transaction latency and errors.
- Redis latency, errors, memory pressure and eviction rate.
- Dependency calls with timeout/error metrics.

## Correlation

HTTP request IDs are persisted into emitted events as `correlation_id`.
`trace_id` is populated only when a tracing bridge installs it in MDC;
`causation_id` is populated by event consumers. Identity v1 has no tracing
bridge or consumer yet, so both fields remain null rather than being fabricated.
Logs must include service, environment and operation, but never tokens,
credentials, detailed health data or meal history.

Identity exports Micrometer counters for outbox publish attempts/successes/
failures/stale completions and gauges for pending count and oldest pending age.
The metrics backend, alert rules and distributed tracing remain production
rollout requirements once the observability stack is selected.

## Alerts

At minimum alert on unavailable service, growing outbox age, sustained consumer
lag, dead-letter messages, database saturation and Redis/NATS unavailability.

## Explicit TBD

Grafana is accepted. Metrics, logs and traces storage/export components are not
yet selected; Prometheus, Loki, Tempo and OpenTelemetry must not be treated as
accepted until a separate ADR chooses them.

Первый single-VM production slice из ADR 0012 не делает эти target requirements
выполненными автоматически. До хранения ценных production-данных обязательны
как минимум внешняя проверка HTTPS endpoint, alerts по VM/disk, регулярные
snapshots data disk и проверенный restore. Локальный container healthcheck не
заменяет внешний мониторинг отказа VM или зоны.

Для Food Catalog допустимы только шаблоны маршрутов, классы ошибок, счётчики бюджета, кэша, отсева, lag и задержки. Исключить query, коды продуктов, JWT, тела, данные дневника и идентификаторы пользователей из телеметрии.

## Recipe Service

[Recipe](../../backend/services/recipe/README.md) consumes account deletion through recipe-lifecycle-v1.
Run make recipe-test for local checks. See [ADR 0021](../../docs/adr/0021-recipe-service.md).


Recipe samples JetStream durable information every 30 seconds. The gauges cookie.recipe.consumer.pending,
cookie.recipe.consumer.ack.pending and cookie.recipe.consumer.redeliveries use -1 for unavailable data.
Counters under cookie.recipe.inbox distinguish processed deliveries, duplicates, failed deliveries,
quarantined envelopes and failed recovery. Request IDs are passed through X-Request-Id and MDC.
The consumer last-success age uses seconds since the latest processed message and -1 before first success.
A quiet stream can have a high age. Correlate with pending counts. HTTP request counters and timers use
controller method names and status. Transaction duration includes lock waits and commit. A transaction
failure includes rejected commands that roll back. Recipe also counts authentication failures, JWKS fetch
attempts, import items and unresolved initial mappings, publication errors, command replays and conflicts.
Request logs omit URLs, arguments, message bodies, identities and exception details.
Inspect readiness separately from the durable backlog. [Recovery steps](../../backend/services/recipe/ops/recovery.md).
