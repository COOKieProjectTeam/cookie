# Agent instructions — cookie

## Repository purpose

This repository is the executable COOKie product monorepo. Keep Kotlin/JVM
backend services, the Kotlin Multiplatform client, the Ritoma web apps and UI kit, API/event contracts,
deployment files, Terraform and technical ADRs here. Product interviews and
product requirements belong in the separate private `cookie-product`
repository. Disposable integrations belong in `cookie-labs`.

## Working rules

- Read the nearest nested `AGENTS.md` before changing a scoped directory.
- Read `docs/architecture/README.md` and its YAML model before changing service
  boundaries, events, synchronous dependencies or infrastructure usage.
- Use the repository [architecture-map skill](.agents/skills/architecture-map/SKILL.md)
  when changing the architecture atlas or services, contracts, events,
  dependencies and timeouts represented in it; regenerate and verify the atlas.
- Use the repository [service-review skill](.agents/skills/service-review/SKILL.md)
  when implementing a new service, changing its behavioral guarantees or
  reviewing a service PR. Record important invariants before implementation,
  and revisit them when architecture, providers or ownership boundaries change.
  Review the complete affected flow, including unchanged contracts, database
  constraints, locks, retry scopes and permissions. Report evidence and
  unverified areas for the reviewed revision; passing CI alone is not a review.
- Keep changes atomic across API implementation, OpenAPI contract and consumers.
- Every public service owns `contracts/openapi/public/<service-id>.yaml`, which
  is the source for its generated Kotlin server transport interfaces/models.
  The mobile/gateway public bundle is generated from active service contracts;
  `planned.yaml` is roadmap only and must never feed code generation. Never
  hand-edit generated sources or duplicate their DTOs.
- Generate one internal Kotlin/JVM client module per callee under
  `backend/clients/<callee>`. A caller may depend on it only when the edge is
  declared in `docs/architecture/model/sync-calls.yaml`.
- Internal operations require authenticated workload identity and a callee-owned
  operation allowlist; IP, DNS and caller-controlled headers never prove identity.
- Keep business handlers handwritten behind generated transport interfaces.
- Every deployable backend component owns its own liveness/readiness endpoints;
  the domain Health Data Service does not own operational probes.
- New backend implementation is Kotlin/JVM. Do not extend the legacy Go
  bootstrap with product behavior; its removal requires a separate migration.
- Every service that publishes durable events uses a PostgreSQL transactional
  outbox. Every service that consumes events uses a PostgreSQL idempotent inbox;
  producer-only services do not add an inbox pre-emptively.
- Redis is not a system of record and may only be used for an explicitly
  documented ephemeral use case.
- Do not add secrets, `.env` files, state files, signing material or production
  identifiers.
- Record durable technical choices in `docs/adr/`.
- Do not revive Next.js or ASP.NET conventions from the legacy repositories.
- Do not copy interview transcripts or respondent data into this repository.

## Frontend

- Read [the frontend guide](docs/frontend/README.md) and the closest application
  or UI kit instructions. Use the root pnpm workspace and its single lockfile.
- Apply [frontend-contract](.agents/skills/frontend-contract/SKILL.md) before
  integrating or changing a browser API. Keep mobile outside this workflow.
- Use [ritoma-figma](.agents/skills/ritoma-figma/SKILL.md) for a supplied design.
  Keep visual decisions grounded in the designer's library.
- Apply [frontend-review](.agents/skills/frontend-review/SKILL.md) after changes.
  Use the full review for a PR. Record results for the reviewed revision.
- Run `pnpm check`, `pnpm build` and `pnpm test:e2e` for frontend changes.
  For public contract or generator changes also run
  `./gradlew generateTypeScriptPublicClient` and `pnpm check:client`.

## Verification

Run checks relevant to the changed area:

```bash
make test
GOCACHE="$PWD/.cache/go-build" GOENV="$PWD/.cache/go-env/goenv" go vet ./apps/api/...
terraform fmt -check -recursive infra/terraform
terraform -chdir=infra/terraform/environments/dev validate
docker-compose -f deploy/docker/compose.yaml config
```

Identity and platform Kotlin checks are mandatory. Go checks remain temporary
while the legacy bootstrap exists. The KMP client generation smoke task is
`./gradlew generateKmpPublicClient`.

For service changes, link applicable invariants to behavioral tests and include
the evidence required by the service-review skill in the PR. Every confirmed
behavioral defect fixed after review needs a regression that fails before the
fix and passes after it; explicitly report any inability to demonstrate that.
After further changes, repeat the affected checks and review before claiming
the latest revision is ready. Repository instructions do not configure GitHub
branch protection: verify the required status checks separately.

## Repository hygiene

- Keep `main` releasable; make changes through focused branches and pull requests
  once a remote exists.
- Use the configured human Git identity. Do not add tool/AI attribution or
  automated co-author trailers to commit metadata.
- Update README and ADRs when repository boundaries or commands change.
- Generated code must identify its source and regeneration command.
- Avoid cross-application shared packages until at least two real consumers exist.
