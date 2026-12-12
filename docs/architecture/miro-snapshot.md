# Miro extraction snapshot

- Board: [COOKie architecture](https://miro.com/app/board/uXjVGuhJKXc=/)
- Extracted: 2026-08-19
- Purpose: provenance, not a second source of truth

## Extracted structure

The board contains a common architecture diagram, per-service runtime diagrams,
per-service database diagrams and four architecture tables. The structured
extraction found:

- 13 listed components: Caddy, Mobile BFF and 11 domain services;
- 18 catalogued domain events;
- 16 catalogued synchronous/external calls;
- 3 explicit Redis use cases;
- repeated PostgreSQL, Publisher Worker, Consumer Worker, Processor Worker and
  NATS JetStream patterns around stateful services;
- separate database models for Identity, User, Food Catalog, Nutrition, Recipe,
  Shopping, Health, Progress, Notification, Media and Meal Planner.

Relevant board items:

- [Common architecture](https://miro.com/app/board/uXjVGuhJKXc=/?moveToWidget=3458764681060769350)
- [Event catalog](https://miro.com/app/board/uXjVGuhJKXc=/?moveToWidget=3458764681060769453)
- [Synchronous calls](https://miro.com/app/board/uXjVGuhJKXc=/?moveToWidget=3458764681060769454)
- [Service catalog](https://miro.com/app/board/uXjVGuhJKXc=/?moveToWidget=3458764681060769481)
- [Redis usage](https://miro.com/app/board/uXjVGuhJKXc=/?moveToWidget=3458764681060769515)

## Decisions applied after the board

These user decisions supersede missing or older board details:

- backend and Mobile BFF use Kotlin/JVM;
- every event publisher uses transactional outbox and every event consumer uses
  idempotent inbox;
- PostgreSQL, NATS JetStream, Redis and Grafana are accepted infrastructure;
- Git architecture files are canonical and Miro becomes the visual mirror.

## Known discrepancies and unresolved items

- Recipe's service diagram mentions `recipe.feedback.changed` and
  `recipe.version.published`, but neither appears in the 18-row event catalog.
  They are therefore not accepted events in `model/events.yaml` yet.
- Grafana was not present in the extracted board objects; it was added from the
  explicit 2026-08-19 decision.
- The board mixes labels `NATS` and `NATS JetStream`; the durable event transport
  is normalized to NATS JetStream.
- The board label `Health Service` is normalized to `Health Data Service` to
  distinguish domain weight/activity data from per-component operational probes.
- ADR 0008 resolved the Identity pilot toolchain: JDK 25, Spring Boot MVC,
  Spring JDBC, PostgreSQL, NATS `jnats` and OpenAPI Generator. ADR 0009 resolved
  its email/password, token, key and encrypted-notification profile.
- ADR 0011 added `account.deletion.requested` v1 and its target data-owner
  consumers after this extraction. Their inbox handlers and acknowledgement
  events are not implemented, and the board snapshot has not yet been updated;
  the accepted ADR and Git architecture model are authoritative meanwhile.
- The Identity publisher subject mapping, `COOKIE_EVENTS` stream and retry range
  are fixed in `messaging.md` and `model/events.yaml`. Process/container
  topology, consumer retry/dead-letter policy, retention/cleanup durations and
  Grafana data sources remain TBD.
- The Miro-generated board overview could not be retrieved because the Miro AI
  credit quota was exhausted. Tables and raw board objects were still read
  directly, so this model does not depend on that overview.

## Notification implementation update (2026-09-17)

ADR 0013 implements Notification with PostgreSQL inbox/delivery, Redis deadline
index, public settings/devices and SMTP/APNs/FCM. Future event snapshots were
clarified, and effective goals now come only through Progress. The live board
could not be read due to authentication; these accepted Git changes supersede
its older target depiction and await visual mirroring.

## Push provider update (2026-10-20)

The user selected FCM for both Android and iOS. ADR 0013 and the Git model now
show Notification → FCM, with APNs only as Firebase's downstream iOS delivery.
The live board has not been changed; its direct Notification → APNs edge is
superseded. Both mobile platforms register opaque FCM tokens.

The Health frame still contains the labels “Progress API” and
`account.deletion.completed`. The Health API belongs to Health under ADR 0016.
The only deletion lifecycle message remains the request defined by ADR 0011.

The [Progress frame](https://miro.com/app/board/uXjVGuhJKXc=/?moveToWidget=3458764681044183056)
also shows an outgoing `account.deletion.completed`. Progress consumes the
request and erases its own data under ADR 0011. Boundaries and evidence for
Progress are specified in [ADR 0017](../adr/0017-progress-day-boundaries.md).

## Media implementation update (2026-12-12)

The [Media frame](https://miro.com/app/board/uXjVGuhJKXc=/?moveToWidget=3458764681084188822)
and [ADR 0018](../adr/0018-media-service.md) describe direct signed transfers
between Mobile and object storage. The Git model now records the processing
and cleanup jobs, provisional Nutrition checks, committed attachment event
and account erasure. Recipe photo access remains planned. This update changes
the Git snapshot only. The live Miro board has not been edited.
