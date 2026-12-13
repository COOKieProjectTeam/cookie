# Recipe Service implementation review · 2026-12-13

## Third review of PR #63

[Review 6321622909](https://github.com/COOKieProjectTeam/cookie/pull/63#pullrequestreview-6321622909) covers six comments
and three product questions on `4d988fe1243672f68da3cd38849ff453ddbf365c`. Base
`90a2cadf565fc85c2536f4657801c1efad5861a9`. Food Catalog #61 was open at
`50633f66a555c8963a6e82be44a9e4402c4751fa`. The two follow-up commits preserve the reviewed history.
The CI change is `f1196c8d14f492001e2a16b19e98b4da1c09848a`. The next commit includes the service
changes tested below. The PR description links the resulting HEAD and Linux checks.
Earlier review sections describe earlier revisions.

### Reproductions and fixes

The regression tests ran first against an isolated archive of the reviewed commit. The process,
domain, targeted integration and scope checks each exited 1 before the corresponding fix.
The table reports observations from those runs and assertions verified on the updated tree.

| Thread | Observation on 4d988fe | Fixed behavior and regression |
| --- | --- | --- |
| [Restored PUT](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4905707831) · R02, R20 | A conditional PUT kept edit version 9, RESTORED and the old approval. | `draft_acceptance.direct` verifies 909 kcal on restore, 933 after explicit live rebinding, rejection of the old approval and 909 on the immutable first publication. |
| [Stale A](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4905707834) · R15, R20 | Changing B left A CONFIRMED at version 2. A stale conditional write returned 200. | `draft_acceptance.stale_neighbor` checks STALE_MAPPING, 412, fresh confirmation and one version and audit change per requirement. A second case covers a reviewed card sharing only A. It must lose approval in the same transaction. |
| [Disabled choices](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4905707836) · R04, R05 | Fifteen disabled additions passed but sixteen exhausted the search budget. | `disabledChoiceAdditionsOnlyUseTheirCapacity` covers one group and separate groups at 15, 16 and 99 additions. It rejects 101 simultaneous lines. `constraintsStillApplyToDisabledGroups` rejects unreachable options and missing steps. Rule-linked choices retain bounded search. |
| [Progress receipts](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4905707839) · R07, R11–R13, R22 | A step receipt repeated composition, title, start time and prompt. | `RecipeHttpScenarios.accessAndHistory` inspects stored keys and replays earlier progress after movement, completion and cancellation. The pinned session supplies immutable fields. Cancelled responses hide composition. `deletionRaces` covers eleven paths including step replay. |
| [PUT query count](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4905707843) · R04, R15 | Binding 1 and 100 lines used 2 and 200 profile reads plus 1 and 100 inserts. | `atomicPublicationAndRestore` counts zero standalone profile reads and one set-based binding insert at both sizes. It checks every distinct line and rollback on an invalid final profile. The process suite checks aliases. Counts refer to binding SQL only. |
| [Roadmap CI](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4905707848) | A planned.yaml-only diff skipped service contracts. | `test-detect-ci-scope.sh` selects planned OpenAPI and service contracts while keeping Recipe and public-client builds off for that single file. Replacing the general Amount units with SERVING/PIECE in the isolated copy caused three expected failures in `test_bundle_and_generated_client` (exit 1). |

A separate review of the proposed fixes exposed the asymmetric A-only case. Before the follow-up
change the second card stayed REVIEWED. Rechecking all cards sharing the stale batch requirement
fixed it without replacing overrides. No migrations or wire field changes were needed.

### Product questions

- R21 keeps author shopping quantities available after sign-in. Free cooking of ordinary STANDARD
  and changing a BUILDER ingredient remain restricted. Demo and verified Pro unlock these actions.
  The service has no store checkout.
- R23 uses **any** requested ingredient. Each addition must fit independently. A one-slot group can
  match two alternatives in search but rejects selecting both. The contract now states this explicitly.
- The launch brief mentions 150 g of Greek yogurt in overnight oats. The 73 and 76 kcal profiles
  are synthetic. Whether two profiles for one state and fat percentage are needed at launch remains
  unverified without two measured labels.

### Verification on Windows 11

JDK 25, Gradle 9.8.1, Docker Desktop, PostgreSQL 18, NATS 2.14. The following invocation returned
0 with 89 tasks executed and 357 tests, zero skipped and zero failed. Recipe contributed 24 unit,
44 integration and one process test. Identity contributed 262, platform starters 18 and mobile JVM 8.
The process test uses the packaged Recipe API and TLS operator, Identity, Notification and Mailpit.

```powershell
.\gradlew.bat --offline --console=plain --max-workers=2 --no-parallel --continue validatePlannedOpenApi validateServiceDescriptors validateOpenApiGenerationConfig validateInternalAccessPolicies validateBundledPublicOpenApi compileKmpPublicClient :apps:mobile:shared:jvmTest :backend:services:recipe:check :backend:services:recipe:integrationTest :backend:services:recipe:bootJar validateOperatorAccessPolicies :backend:clients:recipe:check :backend:services:recipe:validateInternalOpenApi :backend:services:recipe:processE2e :backend:services:recipe:domain:check :backend:services:recipe:application:check :backend:services:recipe:validateEditorialSchema :backend:services:recipe:openApiValidate :backend:services:recipe:validateRuntimeOpenApi :backend:services:recipe:validateOperatorOpenApi --rerun-tasks --no-build-cache :backend:platform:starter-web:check :backend:platform:starter-postgres:check :backend:platform:starter-messaging:check :backend:platform:starter-testing:check :backend:services:identity:check :backend:services:identity:integrationTest
```

Git Bash `bash .github/scripts/test-detect-ci-scope.sh` (including 13 Python selector tests),
`python .github/scripts/test-openapi-build.py` (three tests) and
`make architecture-build architecture-check` (15 Python and 145 Node tests) each returned 0.
Evidence is local to these checks. Production subscriptions, checkout and real ingredient labels
are outside this verification.

## Second review of PR #63

[Review 6315789431](https://github.com/COOKieProjectTeam/cookie/pull/63#pullrequestreview-6315789431)
covers 19 inline comments and one overview on `e6251f0b03e58efb990b2ffa79b6a1d7c16e9893`.
Base `90a2cadf565fc85c2536f4657801c1efad5861a9`. Ten commits. Food Catalog #61 remained open
at `50633f66a555c8963a6e82be44a9e4402c4751fa` during final local verification. The PR description
records the resulting HEAD and Linux checks. Reports below this section are historical.

### Changes and regression evidence

| Review | Behavior | Test or assertion |
| --- | --- | --- |
| [1](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898216) | Requirement ETag and replay after competing edits | `draft_acceptance.etag` |
| [2](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898220) | Historical reports hide replaced draft tokens | `draft_acceptance.replaced` |
| [3](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898224) | Override updates requirement and batch audit, identifies stale overrides | `draft_acceptance.override` |
| [4](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898228) | Revalidation preserves unchanged review and digest | `draft_acceptance.revalidate` |
| [5](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898232) | Contradictory creation and selection fields fail atomically | `draft_acceptance.resolution` |
| [6](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898235) | Ingredient G/ML/PIECE, yield SERVING/PIECE, string diary basis | `test-openapi-build.py / check_amount_examples` |
| [7](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898237) | Positive-minimum choices with capacity include legal additions | `extrasRespectFreeSlotsRatherThanGroupMinimum, yogurtLifecycle` |
| [8](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898239) | Independent optional lines bypass combinatorial enumeration | `independentOptionalsHaveLinearValidationCost` |
| [9](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898242) | CLI reports all saved, partial failure and full rejection | `test_import_status_preserves_report, editorialAndAccountLifecycle` |
| [10](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898244) | Reject invalid nested text before persistence | `dictionary_acceptance.run` |
| [11](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898245) | Qualify projection tables, pin search_path, forbid import history updates | `operatorMayImportButCannotRewriteItemsOrCreateObjectsInPublic` |
| [12](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898247) | Fail closed on unknown status or mismatched provider operations | `test_internal_grants_and_dependencies` |
| [13](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898251) | One query per history page, bounded editorial pages | `atomicPublicationAndRestore, dictionaryAndAuditPagesUseStableOrderAndApplyFiltersBeforeTheLimit` |
| [14](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898252) | Batch-load profiles and allergens per card and retain per-serving totals | `atomicPublicationAndRestore` |
| [15](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898254) | Single relational dictionary, targeted deferred primary checks | `dictionary_acceptance.run` |
| [16](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898256) | Explicit metric first, seek keys aligned, label search | `verifyCatalogPages, accessAndHistory` |
| [17](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898259) | Purchase projection for signed-in Free, Demo and Pro | `RecipeHttpScenarios.accessAndHistory` |
| [18](https://github.com/COOKieProjectTeam/cookie/pull/63#pullrequestreview-6315789431) | Direct and batch workflows, controlled selections, separated adapters | `draft_acceptance.direct, RecipeProcessE2eTest.yogurtLifecycle` |
| [19](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898261) | Session-owned progress, earlier step, conflicts and ownership | `RecipeHttpScenarios.accessAndHistory, yogurtLifecycle` |
| [20](https://github.com/COOKieProjectTeam/cookie/pull/63#discussion_r4900898263) | Optional measurement, expected yield fallback, 27 to 24 correction | `RecipeHttpScenarios.accessAndHistory` |

R20 covers reports, concurrency and direct bindings. R21 covers purchase access. R22 covers
continuation and nullable yield. R23 covers catalog ordering. The existing R01–R19 checks still run.
The HTTP scenarios execute inside `AccountDeletionIntegrationTest.atomicPublicationAndRestore`.
The operator Python scenarios run through `RecipeProcessE2eTest` against two real TLS clients.

On a separate archive of e6251f0, the ETag returned for requirement B produced 412 without
intervening changes and allowed a stale write with 200 after editor B had changed the selection.
The old report lacked the current marker. The stale batch precondition, stale group write and
both ambiguous creation payloads were accepted. An invalid direct profile key returned 201.
A NUL in an ingredient alias returned 503. The operator role could update an import result.
The extra and independent optional-line regressions both failed, as did both CLI error cases.
An isolated Gradle build failed ten contract checks across Amount, diary basis, workload grants
and selection schemas. The duplicate security regression failed with the earlier base bundler.
The reviewed e6251f0 already retained the security requirement.

A fresh independent review found a same-JSON transition from an imported light profile to
explicit standard. The new PostgreSQL regression failed on the intermediate implementation
because the previous digest and batch survived. It now checks 333 → 1050 kcal. A second
regression checks an unchanged published document, a changed dictionary profile and the
frozen prior edition at 909 kcal versus 933 kcal after re-review. The latter was found by
inspection and tested after correction. The reviewer rechecked the changes. No old-version
failure is claimed for feature additions or for every query-count assertion.

### Query measurements

On PostgreSQL 18.6, `verifyCatalogPages` analyzed 300 generated cards plus the original.
The real bound queries used sequential scans on the analyzed projection in the three sampled
plans. The candidate scores require a sort. Substring tokens, calculated JSON membership
and separate nutrient indexes did not avoid it. The status index on recipes remains available
for selective current-edition joins as archives grow. Unique constraints were preserved.
Import status and command time have no filtering query in this release. Their primary keys
cover batch and command lookups. No timed cleanup task depends on a time index.

| Local sample | Original secondary indexes | Reduced set |
| --- | ---: | ---: |
| Projection indexes including primary and unique, bytes | 376832 | 81920 |
| WAL bytes for a projection copy into an empty equivalent table | 612846 | 227204 |
| Projection copy, ms | 5.202 | 1.892 |
| Protein / relevance / time EXPLAIN ANALYZE, ms | 9.360 / 9.475 / 10.092 | 11.046 / 9.693 / 10.328 |

These single local runs show lower write cost in this fixture. They do not establish a read
speedup or a production latency bound. The test emits the plans with BUFFERS and write WAL.
JDBC call counters check one page query for 1 and 100 history rows, a tied timestamp page
boundary, and one profile/allergen query per review or publication for 1 and 100 lines.

### Local verification

Windows 11, JDK 25, Gradle 9.8.1. The clean run executed 89 tasks in 5m15s, exit 0.
The XML reports contain 355 tests with zero failures and zero skips. Recipe accounts for 14
domain, 8 server, 44 integration and 1 process test. KMP accounts for 8, Identity for 262
and the platform for 18. The internal client has no separate unit test source. Its real HTTP
checks execute in the Recipe suite. The process run includes PostgreSQL 18, NATS 2.14,
Identity, Notification, Mailpit and the separate API and operator JVMs.

```powershell
.\gradlew.bat validatePlannedOpenApi validateServiceDescriptors validateOpenApiGenerationConfig validateInternalAccessPolicies validateBundledPublicOpenApi compileKmpPublicClient :apps:mobile:shared:jvmTest :backend:services:recipe:check :backend:services:recipe:integrationTest :backend:services:recipe:bootJar validateOperatorAccessPolicies :backend:clients:recipe:check :backend:services:recipe:validateInternalOpenApi :backend:services:recipe:processE2e :backend:services:recipe:domain:check :backend:services:recipe:application:check :backend:services:recipe:validateEditorialSchema :backend:services:recipe:openApiValidate :backend:services:recipe:validateRuntimeOpenApi :backend:services:recipe:validateOperatorOpenApi --rerun-tasks --no-build-cache --continue --no-parallel --max-workers=2 :backend:platform:starter-web:check :backend:platform:starter-postgres:check :backend:platform:starter-messaging:check :backend:platform:starter-testing:check :backend:services:identity:check :backend:services:identity:integrationTest --offline
py -3.13 .github/scripts/test-openapi-build.py
py -3.13 .github/scripts/test-service-ci-scope.py
bash .github/scripts/test-detect-ci-scope.sh
make recipe-dbml-test
make architecture-build architecture-check
docker compose -f deploy/docker/compose.yaml -f deploy/docker/recipe.compose.yaml config --quiet
docker buildx build --check -f deploy/docker/recipe.Dockerfile .
git diff --check
```

All commands above returned 0. Three Gradle regression groups, thirteen CI selector tests,
five CLI tests and 15 Python plus 145 Node atlas tests passed. The linked SQL fixture also
ran after widening both Planner quantities. It passes actual allocated cook selections between
two disposable databases. Its synthetic purchase lines exercise the cart-only group deduction.
A live Planner, Shopping worker, partner checkout, diary import and production subscriptions
remain outside this PR. No live upgrade of a previous development volume is claimed.
Revised migrations target the first installation. Preserve any old disposable volume and use
a fresh one when checksums differ.

The first Docker context read collided with a Windows Gradle lock. After the JVM build
finished, `docker build -f deploy/docker/recipe.Dockerfile -t cookie-recipe:review63-r2 .`
returned 0 without publishing. `GET /repos/COOKieProjectTeam/cookie/rules/branches/main`
returned no required status check contexts. Workflow execution and merge enforcement are
separate. Repository settings were left untouched.

## HTTP error review for PR #63

[Review 6314887371](https://github.com/COOKieProjectTeam/cookie/pull/63#pullrequestreview-6314887371)
covered the published head `f5ca5c4954651cd4afcf40061295728ed9f905e1` on
`5786486bcc53f1e16dda6cac9af40088e78310eb`. The ten commits were replayed on
`90a2cadf565fc85c2536f4657801c1efad5861a9` after Notification #62 and User #67.
The Recipe server, JVM client and three Recipe OpenAPI specifications matched the
reviewed head before the fixes. The PR description tracks the resulting commit and CI.

R19 spans the three application APIs, early body rejection, generated clients and CLI.
The following regressions ran in a temporary Git archive of the reviewed head and
then in the isolated Recipe checkout. The old MockMvc suite failed all eight new
assertions. The expected 500 and 503 statuses for internal and database faults were
already correct, their response bodies failed the new shape check. Separate runs
reproduced both PostgreSQL/HTTP failures, all four JVM error cases and the four
malformed CLI responses. The initial typed client assertion checked the exception
class by name so it compiled on the old revision.

| Severity and trigger | Observed on f5ca5c4 | Correction and regression |
|---|---|---|
| P1 malformed path UUID, numeric query or command key | Binding error became 500 | `transport/Errors.kt` maps argument mismatch to 400 INVALID_REQUEST. `RecipeErrorsTest` checks all three plus 500 and 503 controls |
| P1 unsupported method and missing credentials | Missing Allow and Bearer challenge | `Errors.kt` preserves Spring headers. `RecipeErrorsTest`, `RecipeInternalHttp` and `editorial_acceptance.py` verify Allow, Bearer and the operator Basic realm over mTLS |
| P2 conflicting commands and early size rejection | Generic server text and extra fields in the payload | `RecipeConfiguration.bodyLimit` uses the same generated error as MVC. `RecipeCallTest` validates distinct local actions and messages. Real fixed-length and chunked 413 responses carry the same request ID as the header |
| P2 Nutrition 409 responses | Both surfaced as Spring Conflict | `RecipeSnapshotClient` decodes bounded errors. `SnapshotBoundariesTest` covers both conflicts and empty or HTML 502. `RecipeHttpScenarios.accessAndHistory` exercises the generated client against both real conflicts |
| P2 oversized stored snapshot | 413 for a small input | `RecipeInternalController` returns 500 SNAPSHOT_TOO_LARGE. `atomicPublicationAndRestore` checks the response from an inflated database fixture |
| P2 timed operator lock | No delay despite a known expiry | `Authentication` uses the database clock. `operatorRetryAfterOnlyForTimedBlock` checks 60.01 seconds rounds up to 61 and occupied slots have no hint. The process test checks a real timed block and continued access for the other operator |
| P2 malformed CLI response | Decoder traceback instead of status | `recipe-operator.py` returns a nonzero exit with status and available request ID on stderr. `operator_cli_test.py` checks stdout remains valid JSON on application errors |

A second reader checked the working diff, including the newly added mobile and CLI
tests. Additional regressions reproduced truncated CLI reads, non-standard NaN,
duplicate or invalid JVM request IDs and a misleading KMP sign-in prompt for an
unknown 401. The final client tests retain cancellation, correlation and no-retry
checks. A first local clean build failed in the new KMP integration assertion due
to Kotlin inferring Unit. The test now invokes the generated operation in its
existing coroutine and catches the typed failure.

On Windows 11 with Temurin 25 and Gradle 9.8.1 the clean run on the amended
tenth commit's code executed 70 tasks in 5m 21s, exit 0. XML counts were
12 Recipe domain tests, 8 server unit tests, 40 integration tests, 1 process
test and 8 shared KMP JVM tests, with no failures or skips. The process test
included three CLI unittest cases and live mTLS against a separate operator JVM.
It also exercised Identity, Notification, Mailpit, PostgreSQL and JetStream.
No new migration, grants or broker permissions were needed.

```powershell
.\gradlew.bat --console=plain validatePlannedOpenApi validateServiceDescriptors validateOpenApiGenerationConfig validateInternalAccessPolicies validateBundledPublicOpenApi compileKmpPublicClient :apps:mobile:shared:jvmTest :backend:services:recipe:check :backend:services:recipe:integrationTest :backend:services:recipe:bootJar validateOperatorAccessPolicies :backend:clients:recipe:check :backend:services:recipe:validateInternalOpenApi :backend:services:recipe:processE2e :backend:services:recipe:domain:check :backend:services:recipe:application:check :backend:services:recipe:validateEditorialSchema :backend:services:recipe:openApiValidate :backend:services:recipe:validateRuntimeOpenApi :backend:services:recipe:validateOperatorOpenApi --rerun-tasks --no-build-cache --continue --no-parallel --max-workers=2 --offline
```

`make architecture-build architecture-check` passed 15 Python and 144 Node tests.
`bash .github/scripts/test-detect-ci-scope.sh` and the 13 Python selector tests
passed. A separate local read of the three OpenAPI documents verified the shared
error schema and the documented authentication and method headers on 12 public,
20 operator and one internal operation.

The service still provides the server side only. No Nutrition writes, Planner or
Shopping runtime, production subscriptions or deployed gateway are tested here.

## Earlier review on the Media base

Historical base 5786486bcc53f1e16dda6cac9af40088e78310eb includes Media #64.
All ten commits were replayed on this base. Media's CI checks, internal client and atlas
flows remain enabled. Recipe to Media is a planned edge. Recipe uses ADR 0021 because
Media occupies 0018 and 0019, and the updated Food Catalog #61 reserves 0020. The PR links the checks for the rebased HEAD.

The first candidate after Media, f909680c934f2658ddc1596517363c95be81ddbe, failed
validateInternalAccessPolicies (P1). The active Nutrition dependency on Media required
an explicit implemented edge. The ninth commit now declares that edge, while the
Recipe provider for Nutrition remains provider_ready. The atlas tests distinguish both
calls and verify that Recipe does not call Media. The post-rebase atlas run covered
15 Python tests and 141 Node tests with no skips. With the new declaration, the ninth
commit 7467f268bf4089765d05baa560eda4d6ca4e8f9a passed validateInternalAccessPolicies,
validateServiceDescriptors, validateOpenApiGenerationConfig, validateBundledPublicOpenApi,
:backend:services:recipe:bootJar and :backend:clients:recipe:check on Windows (exit 0).

The candidate 42c0024a652b4d1e476028488d6103d82dc72135 passed all 44 Recipe tests with no
skips locally and [its Linux job](https://github.com/COOKieProjectTeam/cookie/actions/runs/49004850458/job/150730010067).
It also passed the individual contract, bootJar, check and integration tasks for each of the
first nine commits from temporary git archives. Those checks precede the Notification and User rebase.
The wider local run encountered a registry error during Media integration setup. Two thread
samples showed S3TestServer.kt:38 waiting for RemoteDockerImage. Pulling the same release
from Quay returned 401. The CI job now builds that release from its pinned Go module and
uses the existing test-only MinIO binary option. All original job steps remain. The slow
hosted job provided no live log to confirm its cause. The production rehearsal separately
received a Maven Central 429 fetching the Kotlin plugin. The PR reports the new run.
The retry with the pinned module passed all 38 Media tests on Windows, with zero skipped
(Gradle exit 0). The common CI block matches the independent fix in Food Catalog #61 at
b3fd7942b3e9d6143cf3dff339874b99de90ee32. No Food Catalog service code is included.

Additional checks on 42c0024a used the same Recipe sources and contracts as the pre-review revision.
The Windows clean command below executed 74 tasks in 4m 1s, exit 0. XML counts were
12 domain, 31 integration, one process, zero failed or skipped. The Docker image built from
the Git archive returned ok from readiness on a fresh isolated database and again after
Flyway revalidated all seven migrations on the same volume. A separate local NATS 2.14.6
test passed actual NATS CLI 0.5.1 JSON through observe-retention.py and checked empty,
pending and acknowledged states. The current PR links the CI results for the latest SHA.

Original base c09fb509da9f67abf10d9f905843356c5ef45a14. Independent review of the ten-commit candidate
97d9880b04c4a7232e54cb55417347496f99a68c before amendments to commit ten.
The PR records the resulting full HEAD and CI run. A document tracked in that commit cannot embed its own hash.
Food Catalog #61 remained open at 5fa615be7e720405b17a016475cf588239e90f95.
Windows host, Temurin 25.0.2, Gradle 9.8.1, Docker Desktop Linux containers, PostgreSQL 18.6,
NATS 2.14.6, Mailpit and Redis. JVM processes include Identity, Notification and two instances of Recipe.
First launch, no migration of preexisting end users. No deployment, image publication or settings changes.

## Follow-up service review

Three independent reviewers examined access and internal transport, editorial state and arithmetic,
and delivery and persistence against add283c2a280cc455ac54caa3ab6ad79068bdf57. These reviews preceded the Media rebase.
The current PR description binds the final local results, independent verification and CI URL to the
replacement commit. The earlier runs below are historical. The follow-up touches only Recipe,
its client, contracts, diagrams, operations and architecture documentation.

### Reproductions and corrections

| Priority and invariant | Trigger on the reviewed code | Effect | Correction and regression |
| --- | --- | --- | --- |
| P1 R04 | Cooking.repeat of a completed session without the topping | Summary retained the default selection and portion nutrients | Catalog.details resolves one portion from the same canonical selection. atomicPublicationAndRestore reproduced both mismatches before the fix |
| P1 R16 | Drafts.save replaces A while A and B share a requirement | Stale resolution could mutate B alone | removeDraft advances recipient and batch versions. replacingOneOfTwoSharedDraftsInvalidatesOutstandingResolution initially failed on missing conflict and now verifies B and dictionary remain unchanged |
| P1 R12–R14 | An unprocessed deletion expired, or its durable was replaced | Commands remained enabled. The original outage reproducer reached the write callback | RecipeConsumer and V001 persist the verified prefix and block on a gap. lostDeletionDuringRetentionOutageRequiresReconciliation now keeps the same durable and waits for real broker expiry. expiredObservationRequiresContinuityAndDrainedDurable checks stale observations and generation changes |
| P1 R13 | Changed RLS allows a successful zero-row DELETE | Acknowledgement could leave personal data | V006 checks the owner-visible postcondition. changedErasurePolicyCannotAcknowledgeAFalseDeletion changes the policy, observes rollback, restores it and redelivers |
| P2 R14 | Missing parent DELETE or an extra UPDATE grant | Readiness and migration missed privilege drift | V007 privilege matrix used by both checks. rejectsMissingAndExtraEffectiveGrants failed on the old check and now covers both directions and disabled RLS |
| P2 R14 | A recreated stream reuses the same sequence with different bytes | A later invalid message could be ACKed without retaining its digest | V001 includes subject and digest in the key. quarantineSeparatesDigestsAcrossSequenceReuse and quarantineThenIndependentDeletion also cover a failed quarantine insert and an independent successful delivery |
| P2 R15 | An intermediate lock choice conflicted with provisioning on revocation | Opposite lock order could abort a transaction | Use separate editorial key (91,4), reserve (91,2) for provisioning and switch catalog visibility at commit. revocationWaitsForCurrentTransactionAndRejectsPriorProof enters Editors.run while revocation is waiting |
| P2 R04/R10 | Equal-ranked variants or Pro expiry while queued | List and card could disagree, or a stale grant might authorize a new cook | Prefer the default within ties. RecipeHttpScenarios.accessAndHistory covers this and expiry at a real lock barrier |
| P2 R18 | Oversized fixed-length or chunked response with a stalled tail | Both old client probes timed out while closing the response | Close the input stream before the response. SnapshotBoundariesTest rejects both sizes, redirects and 202. Server over-limit returns 413 |
| P2 R15 | Cyrillic CLI upload escaped to over 8 MiB or query contained Cyrillic | Reproduced large wire representation and encoding failure in reviewer fixture | Compact UTF-8 and URL encoding. editorial_acceptance.utf8_cli imports 100 documents through the real CLI. Process also queries ingredients in Russian |
| P2 R04 | Whitespace padded an ingredient name beyond 160, or valid metadata exceeded public limits | Stored names or descriptions could exceed transport limits | Dictionary.save validates the stored name. Process rejects overlong names. Public storage and reheating limits mirror the editor |
| P3 R18 | Missing delegation and invalid workload presented together | Required header binding initially masked 401 with 403 | Authenticate before argument binding. RecipeInternalHttp covers missing and invalid credentials and verifies workload before delegation |

### Recovery follow-up

A further read-only review of 2f1cc215a3536beb52a3e0a736b7d9b85f13cfd4 identified two restore cases.
A fresh sample of the same stream generation with a lower tail could renew the watermark after a
broker rollback (P1 R13). The guard now blocks that transition without rejecting an older sample
arriving out of order. RLS comparison also encoded database-local role OIDs (P2 R13). A logical
restore can allocate new OIDs, so the signature now uses sorted role names, including PUBLIC.
The focused regressions are rewoundStreamBlocksWritesButOutOfOrderReportsDoNot and
roleRenumberingPreservesPolicySignature. The role case reallocates the principal and rebinds
the four policies inside a rolled-back transaction. It does not claim a full cluster restore.
Both tests failed against the local candidate before the fixes and passed after the changes
with exit 0 and zero skips. They ran under :backend:services:recipe:integrationTest with
the filters *rewoundStream* and *roleRenumbering*.

### Acceptance evidence for this revision

The Windows follow-up command `.\gradlew.bat :backend:services:recipe:domain:test :backend:services:recipe:integrationTest :backend:services:recipe:processE2e --continue --no-parallel --max-workers=2`
exited 0 in 2m 21s. It includes a real 135-second process test. The additional DBML command
`make recipe-dbml-test` executed the independent Planner and Shopping assertions.
The atlas build and check ran 14 Python and 132 Node tests. Both selector suites, Terraform formatting
and dev validation, Recipe and joint Progress Compose config and Buildx checks exited 0.

| Plan cases | Assertions added or retained |
| --- | --- |
| 1–4 | RecipeProcessE2eTest starts from an empty catalog. Its Python mTLS fixture checks 20 documents, shared missing and ambiguous ingredients, overrides, optimistic concurrency, rollback of five, independent v1/v2 and v1 restoration as v3 |
| 5–9 | SelectionCalculatorTest covers dry versus prepared rice, the four-line burrito, mango and berry versions, chicken and beef steps, independent banana layers and the jalapeño counter. 300 generated configurations exercise permutations, repeated ingredients, exact cross multiplication and scale reversal |
| 10–13 | Process rejects fractional commands. Two Shopping tables reject fractions. RecipeHttpScenarios checks 2160 kcal with piece bases 27 and 24, and 1800 kcal with corrected serving bases 6 and 5. planner-scenario.sql checks 1 + 1 + 2 on one cook |
| 14–17 | Terminal races, immediate completion, exact replay after republication, expiry, spoofed Pro, default-only BUILDER, Demo, tenant isolation and cursor binding. verifyCatalogPages checks 15 pages and 48 concurrent reads from six workers |
| 18–19 | Separate operator credentials, shared ETag, revocation, working generated HTTP clients, wrong issuer, type, audience, signature, expiration, duration, unavailable keys, missing delegation and unauthorized resources |
| 20 | RecipeHttpScenarios.deletionRaces waits for two actual PostgreSQL lock waiters on each of ten paths. Process stops a JVM during DELETE. Separate integration tests cover the post-commit ACK gap, durable expiry, RLS drift, quarantine failure and TLS plus restricted ACL on one broker |
| 21 | Domain bounds, nutrient requirements, authoring limits with fixed length and chunked bodies, partial oversized import, internal HTTP server and JVM client response caps |

Earlier failing test setup included an incompatible NATS duplicate window, an incorrect expectation of a key
in the archive fixture and comparing only the numerator on scale reversal. These were corrected before
counting successful runs. The production observer test feeds actual JetStream INFO replies into the Python
collector and reads the resulting bounded report. The external NATS CLI context and file distribution
are operational dependencies. Their production installation is outside this PR.

## Earlier reproduction and observations

The final local Recipe check uses these Gradle arguments from the repository root.

    .\gradlew.bat validatePlannedOpenApi validateServiceDescriptors validateOpenApiGenerationConfig validateInternalAccessPolicies validateBundledPublicOpenApi compileKmpPublicClient :apps:mobile:shared:jvmTest :backend:services:recipe:check :backend:services:recipe:integrationTest :backend:services:recipe:bootJar validateOperatorAccessPolicies :backend:clients:recipe:check :backend:services:recipe:validateInternalOpenApi :backend:services:recipe:processE2e :backend:services:recipe:domain:check :backend:services:recipe:application:check :backend:services:recipe:validateEditorialSchema :backend:services:recipe:openApiValidate :backend:services:recipe:validateRuntimeOpenApi :backend:services:recipe:validateOperatorOpenApi --rerun-tasks --no-build-cache --continue --no-parallel --max-workers=2

The initial clean run on 97d9880b completed 74 tasks with exit 0. The earlier acceptance fixture published
20 cards, verified revocation, cooked a builder and checked deletion using an unexpired access JWT.
The post-review clean run exited 0 after 70 executed tasks in 1m 51s. JUnit XML shows 9 Recipe domain tests, 10 integration tests and 1 process test with 0 skipped and 0 failed.

| Command or suite | Observed outcome |
| --- | --- |
| make test openapi-generate | Exit 0 on Windows, including Go tests and vet |
| make architecture-build architecture-check | Exit 0, 14 Python and 132 Node tests, no skips |
| bash .github/scripts/test-detect-ci-scope.sh | Exit 0 under Git Bash. Python descriptor suite also passed with 13 tests after adding the overlay case |
| make recipe-dbml-test | Exit 0. Converted Recipe, Planner and Shopping DBML with pinned CLI 13.1.1 and executed PostgreSQL checks including fractional rejections |
| terraform fmt -check -recursive infra/terraform and dev validate | Exit 0 after init -backend=false -lockfile=readonly |
| docker buildx build --check, docker build with git archive input | Exit 0 for candidate 97d9880b. The directory-context attempt stalled on Windows. The archive excludes ignored content |
| Compose overlay and Progress combined config | Exit 0. Separate Recipe test project ran the built images on loopback. Restarted API, Flyway rechecked all seven migrations on the same volume. Immediate readiness during restart failed, subsequent readiness returned ok. Stopped the test project, retained its volumes |
| Platform checks, mobile shared check, Identity, Notification, User, Health, Nutrition, Progress checks and integration tests, Progress client and notification sink | Individual tasks passed. First concurrent invocation exited 1 on Docker discovery. Sequential invocation exited 1 on Progress process E2E |
| Progress processE2e | Two failures at ProgressProcessE2eTest.kt:187 on null water.targetMl. Latest run with one worker passed 1 test, 0 skipped. The parent Gradle command exited 1 on a separate Recipe compile error that was subsequently fixed |

Manual browser check used an isolated local atlas on port 8109. Verified Recipe selection, 12 public operations,
the Nutrition snapshot flow, provider readiness and workload plus user-token requirements.
GitHub branch rules API returned no required status-check context for main. No claim of enforced merge protection.

## Evidence by invariant

Test names below resolve under backend/services/recipe/src/test/kotlin/com/cookie/recipe or the domain test tree.
AccountDeletionIntegrationTest.atomicPublicationAndRestore exercises multiple stages using one real database and a
random-port server. RecipeInternalHttp.checkServer runs inside that test. Process denotes
RecipeProcessE2eTest.editorialAndAccountLifecycle. The process fixture uses generated certificates and synthetic data.

| ID | Implementation | Evidence and scope |
| --- | --- | --- |
| R01 | service.yaml, RecipeBroker, Dictionary | Atlas UI test asserts no Food edge. Process imports without Food |
| R02 | Publications, Review, V004 | atomicPublicationAndRestore compares original revision after restore |
| R03 | Review.snapshot, project_version trigger | Process inserts 20 defaults. Partial unique index and insert guard inspected |
| R04 | RecipeResolver | equivalentChoicesAndDependentSteps checks canonical default, altered step and allergens |
| R05 | ExactAmount, RecipeResolver | roundingIsPerLine checks 0.002, 100 rows and the 101st rejection |
| R06 | Variant.base, Cooking.start, Shopping checks | wholeServingLimitAppliesToCountAndSourceOnly, Process fractional start, shopping-import.sql |
| R07 | Commands.execute, Editors.run, Drafts.recordItem | partialBatchAndReplay, draftReportsKeepTheOriginalMappingBatch and atomicPublicationAndRestore cover original binding batch, replay and conflicting keys |
| R08 | Cooking.start and V007 | Barrier races in atomicPublicationAndRestore yield one start and one terminal transition. The winning command replays |
| R09 | Cooking.change, cooking_yield_revisions | Composition equality across yield 6 to 5, generated client sees version 3. Historical diary facts require Nutrition |
| R10 | RecipeAccessPolicy, Catalog.resolve | freeAndPaid, locked HTTP projections, preview/start and cancellation replay checks |
| R11 | Cooking.get and internal controller | Foreign account rejected by session store and internal HTTP |
| R12 | RecipeDatabase.forAccount | deletionSerializesWithWriteAndReplay waits for an actual blocked advisory lock |
| R13 | RecipeDeletion, V006 | Process verifies cascades and retained publications. Direct runtime reinsertion rejected |
| R14 | RecipeConsumer, JetStreamPullConsumer | rollbackAndRedelivery, quarantineThenIndependentDeletion, committedBeforeLostAckIsRedelivered and JVM interruption in Process |
| R15 | Authentication, Editors, V002 | revocationWaitsForCurrentTransactionAndRejectsPriorProof exercises the provisioner lock. Process uses two client identities, disables one and verifies the other. Publication replay leaves 20 correlated audit rows |
| R16 | Publications.publishRecipeDrafts | Invalid second item rolls back the first insert. Process publishes 20 together |
| R17 | recipe_versions, cooking_sessions | Session completion after archive, restore, immutable revision and privilege drift checks |
| R18 | RecipeInternalController, RecipeSnapshotClient | Signed HTTP success, wrong audience, excessive lifetime, wrong caller, invalid or missing delegated identity and ownership denial |

## Independent findings and changes

Three independent read-only reviews covered the base-to-candidate diff. Five failing checks on the candidate
reproduced the amount cap, mutable snapshot privilege drift, stale batch reuse, missing publication audit and
PostgreSQL JSONB rejection. Regression tests share the same test suite as the fixed code.

| Priority | Candidate location and trigger | Effect and change |
| --- | --- | --- |
| High R06 | RecipeResolver.kt:52, 150 ml × 9999 | Valid scale exceeded source limit. Bound source values independently. Widen derived piece yield |
| High R15 | Editors.kt:45 and Publications.kt:40, grouped response | Missing per-card audit. Insert one row per publication in its transaction |
| High R04 | Review.kt:71, unknown diet | A bad enum could poison an entire public page. Use the same diet set during import and review |
| High R16 | Drafts.kt:121, escaped NUL in title | JSONB rejected a whole request. Validate text per item, sanitize the rejected key |
| Medium R07 | Drafts.kt:111, new key with same hash | Stale precondition skipped. Check version first and report UNCHANGED with original mapping batch |
| Medium R10 | Commands.kt:19, replay of cancelled start | Previously returned a full active snapshot. Return the terminal acknowledgement without composition |
| Medium R17 | runtime-grants.sql, extra column update | Detect snapshot update and command and yield-history grant drift before startup |
| Medium R04 | V004, required replacement in a builder | Show only compatible optional additions to the default |
| Medium | public/recipe.yaml, signed catalog cursor longer than 160 | Align cursor schemas to 2048 characters |
| Medium | operator/recipe.yaml, previously unstructured successes | Declare result schemas for pages, mappings, drafts, review, archive and versions. Adapter uses JSON documents |
| Medium R07 | c9d5f3ee Drafts.kt:67,117,168 | A fresh key for an identical PUT created an empty batch. A historical report followed the replacement draft. draftReportsKeepTheOriginalMappingBatch failed three assertions before fixing the immutable origin on each item and keeping the draft batch on unchanged PUT. |
| Medium R15 | 7c38941e Editors.kt:53, Drafts.kt:266 | The requirement version appeared as the previous batch version. After three first-time resolutions the prior versions were 0,1,1,1. Record each requirement independently and derive the previous batch version from its single increment. atomicPublicationAndRestore expects 0,1,2,3. |

## Additional verification after independent follow-up

A further clean run on 7c38941e after telemetry changes completed 70 tasks in 2m 48s with exit 0.
Recipe test XML recorded 9 domain, 18 integration and 1 process test with no failures or skips.
An independent inspection of this revision found the batch audit issue above. The new assertion failed
on that revision before the last amendment. The PR records the rerun on the final SHA.

The second independent inspection compared c09fb509 through c9d5f3eec3f0fd5440155e70a08c651298f6817a.
[Initial Linux run](https://github.com/COOKieProjectTeam/cookie/actions/runs/48996382164) passed the Recipe job.
The platform job failed before tests while Maven Central returned 429. The PR links the latest run separately.

- RecipeBrokerPermissionsTest uses the checked-in subscription and publish permissions on real NATS.
  Its runtime reads and ACKs a real message. Publishing domain events, inspecting streams or other consumers,
  ACKing another durable in either format and subscribing outside the private inbox are denied.
- RecipeNatsTlsTest uses the platform TLS fixture with the Recipe connection options. Both DNS and IP names
  work on connect and reconnect. Incorrect SANs and untrusted certificates fail the handshake.
- Process holds a table lock and waits for the consumer DELETE before forcibly stopping its own API JVM.
  It verifies the inbox and tombstone inserts rolled back and the cooking session survived. A fresh API JVM
  processes the redelivery against the same database and broker. Local clean run completed 74 tasks with
  exit 0 in 2m 41s. Process took 117 seconds including the durable redelivery wait.
- verifyCatalogPages traverses 300 synthetic visible cards in 15 pages, varying ingredient coverage and
  protein ties. The test checks uniqueness, extras, user-specific preference filtering and cursor invalidation.
  One Windows run took 557 ms for all pages including JDBC and response conversion. This is a functional
  sample on a temporary database, not a latency objective.
- RecipeInternalHttp checks HTTP and transaction timers, workload denials and absence of account and
  session IDs from metric labels. The targeted Gradle integration test completed with exit 0.
- Updated DBML passed make recipe-dbml-test against three temporary PostgreSQL databases, exit 0.

## Limits and remaining evidence

The 21 cases share fixtures and are not 21 separate JUnit methods. Integration tests use temporary Linux
containers and synthetic data. The six-reader sample measures local query behavior only. Production
capacity, host failure, subscription verification, credential distribution, monitoring setup and reconciliation
with a live Identity installation remain operational work. Reconciliation requires an independent cutoff
confirmed with the Identity owner. Loss of an unverified prefix can block conservatively even when only
unrelated subjects expired. No production NATS credential is used.

The seven migrations target the first empty installation. This draft changes V001, V006 and V007.
A volume initialized by an earlier draft can fail Flyway checksum validation. Use a separate empty test
volume for this revision and preserve earlier data. Repeated starts are checked on the same revision.
Some orchestration remains in HTTP and JDBC adapters. Intermediate commits were checked incrementally.
The full suite was not rerun at each intermediate revision. Planner and Shopping assertions target the
projected schemas. Live diary writes, subscriptions, Media, Gateway, Planner and the Shopping worker
remain separate integrations.
