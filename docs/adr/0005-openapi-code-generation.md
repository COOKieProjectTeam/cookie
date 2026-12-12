# ADR 0005: генерация HTTP transport-кода из OpenAPI

- Status: accepted
- Date: 2026-08-19
- Amended: 2026-09-04

Public contract ownership and active bundle generation are clarified by ADR 0010.

## Context

Публичный API обслуживается несколькими Kotlin/JVM-сервисами и используется
Kotlin Multiplatform-клиентом. Ручное дублирование routes, transport DTO и
клиентов приводит к расхождению контракта, backend и mobile.

## Decision

OpenAPI является единственным источником истины для HTTP transport boundary.
Из него генерируются:

- Kotlin/JVM server interfaces, routing contracts и transport models;
- Kotlin Multiplatform HTTP client и transport models для публичного API;
- Kotlin/JVM clients для разрешённых синхронных межсервисных вызовов, когда для
  них будут выделены внутренние OpenAPI-контракты.

Генерация не создаёт бизнес-логику. Handwritten adapters реализуют generated
server interfaces и вызывают domain/application use cases. Generated transport
models не становятся domain models автоматически.

Generated sources размещаются в Gradle build directories и не коммитятся.
Версия генератора и templates фиксируются. CI валидирует contracts, уникальность
`operationId`, ownership tags и проверяет, что regeneration не оставляет diff.

Конкретный generator выбирается вместе с Kotlin backend framework. Для Identity
pilot этот выбор зафиксирован ADR 0008: OpenAPI Generator 7.24.0; его смена
требует отдельного архитектурного решения и regeneration проверки.

Operational endpoints отделены от домена:

- `/healthz` и `/readyz` каждого backend-компонента определены в `runtime.yaml`;
- runtime probes не входят в service-owned public contracts, generated mobile
  client или public Caddy routes; они остаются unauthenticated на application
  layer и ограничиваются orchestrator/operator network;
- Caddy реализует собственные probes на отдельном operator/runtime listener или
  route; gateway probe сообщает только о gateway и не проксирует backend probes;
- Health Data Service обслуживает activity/weight API под tag `health`, но не
  probes других сервисов.

## Consequences

- Ручные routes/DTO, дублирующие OpenAPI, запрещены.
- Breaking contract changes требуют согласованной миграции server и clients.
- Стабильные `operationId` являются именами generated API и меняются только как
  breaking change.
- Event contracts и NATS consumers не генерируются из OpenAPI; это отдельный
  контрактный контур.
- Владение internal contracts, per-callee client modules и caller authorization
  уточнены в ADR 0007.

## 2026-12-12 · Recipe

[ADR 0021](../adr/0021-recipe-service.md) adds an isolated generated operator transport outside the public bundle. Direct TLS client certificates and passwords are mandatory.
