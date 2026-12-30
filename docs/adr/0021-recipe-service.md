# 0021. Recipe Service

Accepted 2026-12-12. First installation starts empty.

Recipe owns its culinary dictionary, independent of Food Catalog. Fixed-origin
Identity JWKS enables access without synchronous account reads. Deletion uses
one durable pull consumer. The local account lock precedes both tombstone and
receipt checks. ACK follows commit. Invalid envelopes retain metadata only.

Editors will prepare drafts separately from immutable publications. Each
version freezes its local groups, variants, five nutrient values per line and
calculation version. Purchases use whole servings and exact ratios. A historical
session keeps the composition after entitlement expiry. New uses recheck rights.
Recipe does not use cross-service SQL, expose production ingress or write the diary.

### Amendment 2026-12-30 — linked cooking

The Recipe side of the reservation protocol is retired. Only a new link reads the current
assignment under delegated authority. That read fixes which planned cook the session refers to.
Subsequent menu edits leave the pinned session usable. The account write lock and unique
account/cook constraint serialize competing starts. A saved key resolves before a new link.

Recipe publishes `recipe.cooking_session.changed.v1` for linked starts, terminal changes and yield
corrections through the transactional outbox in [ADR 0004](0004-transactional-messaging.md).
The event carries full state. The highest session version wins even when completion arrives
before start. Steps remain local. The owner of a replacement assignment never inherits the
earlier cook's state. [Cutover](../../backend/services/recipe/ops/recovery.md#transition-to-linked-cooking-events)
requires draining the legacy decisions and upgrading the Planner reader and inbox.
See [invariants](../../backend/services/recipe/README.md).

## Operator transport

The operator contract generates a separate server interface. It is excluded from the public bundle,
KMP and internal JVM clients. Each request requires a client certificate validated by the isolated
HTTPS listener and a personal password over Basic. Bind the verified public key to the enabled
principal. Check the Argon2id password before opening the editorial transaction. Recheck identity,
key and credential epoch under the shared principal lock. Offline revocation takes the exclusive
lock. Forwarded certificate headers and end-user JWTs carry no operator authority.

## 2026-12-12 · provider_ready

[ADR 0007](0007-synchronous-service-access.md) governs early client delivery. The generated client
and real HTTP tests let Nutrition verify exact quantities, yield and delegated user identity before
the diary adapter exists. Only resolveRecipeForNutrition is available to that workload.

## 2026-12-13 · Purchase and cooking

Authenticated users can inspect exact author purchase inputs on every tier. The server checks
protected execution per operation. The public contract removes the capability flags. A session pins
its filtered steps, allows progress updates and keeps measured yield nullable. Explicit measurements
supersede expected yield only for future calculations. [Access and retention](../architecture/recipe-service.md#catalog-access)
describe the user and operator boundaries.

## 2026-12-12 · Recipe errors and client messages

Before the first release, all three Recipe APIs adopt one `RecipeError`. The public
schema owns `code`, UUID `requestId` and optional nonempty `details`. The response
header carries the same identifier. This replaces the required `message` field.
Regenerate clients together with the service. This decision applies to Recipe
and follows the localization approach of [ADR 0019](0019-media-errors.md).

Clients select text and permitted actions by HTTP status, code and validated details.
A malformed response cannot authorize an action. A conflicting recipe version calls
for reading the current revision. An active session offers its own resume or cancel
actions. Neither conflict automatically repeats a command.

HTTP 413 describes oversized input. A stored composition which cannot be represented
within the 512 KiB snapshot budget is a server failure, `500 SNAPSHOT_TOO_LARGE`.
The caller cannot repair it by submitting a smaller session ID. An operator lock with
a known expiry returns a retry delay. A busy password verifier has no known expiry.
