# Internal service contracts

Каждый файл `contracts/openapi/internal/<service-id>.yaml` принадлежит вызываемому
сервису и является источником generated Kotlin/JVM server transport и отдельного
`backend/clients/<service-id>` module.

Internal operations должны:

- иметь стабильный уникальный `operationId`;
- объявлять workload authentication;
- иметь стабильную `x-cookie-permission`;
- задавать `x-cookie-user-context` как `required`, `optional` или `forbidden`;
- соответствовать caller grants в service descriptor;
- использоваться только зависимостями из `docs/architecture/model/sync-calls.yaml`.

Generated sources не хранятся в этом каталоге и не коммитятся. До реализации
первого синхронного vertical slice здесь нет placeholder OpenAPI specification:
контракт добавляется вместе с server handler, client consumer и contract tests.

## 2026-12-12 · provider_ready (ADR 0021)

A callee may ship a generated per-service client before the caller when a
workload-restricted endpoint, delegated user validation and HTTP contract tests
exist. The callee may use its own client in tests. Production dependencies
require an implemented edge and explicit permission. Recipe resolves catalog
selections and completed sessions for Nutrition. The diary consumer remains
planned. The same distinction applies to Mobile BFF and Progress.
