# Running the local editorial process

Generate a seven-day test CA once with make recipe-dev-credentials. Files in .cache/recipe
include a CA key, two client keys and a server key. Keep them private. Start make recipe-up.
From the repository root, build and run the offline provisioner twice. Use an interactive
terminal and distinct passwords of 15 to 128 Unicode code points after NFC normalization.

    docker compose -f deploy/docker/compose.yaml -f deploy/docker/recipe.compose.yaml build recipe-provision
    docker compose -f deploy/docker/compose.yaml -f deploy/docker/recipe.compose.yaml run --rm recipe-provision --cookie.recipe.mode=provision-operator --login=editor-a --certificate=/tls/editor-a.pem
    docker compose -f deploy/docker/compose.yaml -f deploy/docker/recipe.compose.yaml run --rm recipe-provision --cookie.recipe.mode=provision-operator --login=editor-b --certificate=/tls/editor-b.pem
    make recipe-operator-up

On Linux run Make as the owner of the ephemeral key files. Compose uses that non-root UID.
The provisioner has only the public certificates and its role-specific database settings.
Re-run the same provisioning command with a rotated certificate and password to rotate access.
To disable editor-a replace its certificate argument with --revoke. The new epoch applies after commit.
The application has no administrator registration or shared password.

## Variant measures

For each variant of a formatVersion 2 recipe, see [the planning example](../examples/planning-standard.json).
Set `portionPolicy.version` to 1. Choose a primary unit, a default amount for one meal, and
an input step from zero for each available measure. Supply only known equivalents per standard
serving. For example, one PLATE and 350 ML per serving make half a plate equal to 175 ML.
Grams require a separate equivalent. Do not assign a universal weight to a plate.

For a three-piece default, use `serving` of 1 PIECE, `primaryUnit` PIECE, `defaultAmount` "3"
and a PIECE measure with `unitsPerServing` "1" and `inputStep` "0.5". Use `planning` from
"2" through "6" by "1". A person can record 2.5 pieces. A plan uses whole pieces and a
cooked batch still yields whole pieces. Keep the original batch yield when defining a serving.

Each of up to 32 planning points must be exactly representable in half servings and on the
primary input grid. Adjust the serving and equivalents together if validation fails.
Omitting the policy preserves the existing servings and allocation rules. Publish new policies
only after Planner and Nutrition support their measures and allocation keys.

## Import and publication

The CLI uses Python's TLS verifier for localhost. It prompts for a password and prints the
idempotency key on stderr. After a lost response use --key with the same UUID and input.
Use these examples with real identifiers from the preceding response.

    python backend/services/recipe/ops/recipe-operator.py import --profile editor-a --file backend/services/recipe/examples/batch-20.json
    python backend/services/recipe/ops/recipe-operator.py report --profile editor-a --batch-id BATCH_UUID
    python backend/services/recipe/ops/recipe-operator.py request --profile editor-a --method PUT --path imports/BATCH_UUID/requirements/REQUIREMENT_UUID --version 1 --file mapping.json
    python backend/services/recipe/ops/recipe-operator.py request --profile editor-a --path recipes/CARD_KEY/draft
    python backend/services/recipe/ops/recipe-operator.py review --profile editor-a --path CARD_KEY --version CURRENT_VERSION
    python backend/services/recipe/ops/recipe-operator.py publish --profile editor-a --review-file reviews.json

For `import` the CLI writes the report and batch ID to stdout even when the server accepted only
part of the batch. Exit 0 means every item is SAVED or UNCHANGED. Exit 2 means partial failure.
Exit 3 means all items failed. Exit 1 indicates a request, authentication or response failure.
Inspect the saved batch before resubmitting failed items with corrected input and a new command key.
For an ambiguous transport failure, retain the original command key and body.

A requirement PUT returns its own version and ETag. Fetch the batch again to see changes to other
requirements. A historical item keeps its original `draft_version`. Use only items with `current=true`
to initiate review. Revalidate after dictionary changes and inspect `stale_bindings` for individual overrides.
Resolving another requirement can expose a stale mapping. Its version advances once even when several
cards use it. After 412, reload the report and check the profile before issuing a new command.

When each line specifies `ingredientKey` and `profileKey`, use PUT `recipes/CARD_KEY/draft` to bind
directly without an import batch. Supply `If-None-Match: *` on creation. A later conditional PUT can
replace previous batch mappings or update changed nutrient values. A restored draft keeps the original
nutrients until explicitly rebound. A PUT with keys on every line selects live profiles even if the
document itself did not change. If any reference is invalid the restored draft keeps its review.
After successful rebinding, review again and check the new digest
before publishing. For a known ingredient, mapping.json contains {"ingredientKey":"rice-dry","profileKey":"standard"}.
For a missing ingredient wrap the document illustrated in ../examples/rice.json under newIngredient.
Set the correct name, state, unit and measured nutrients. Confirm each shared requirement.
Use the draft binding PUT route for an override. Review each complete card.
Collect editorialKey, editVersion and reviewDigest from review responses as objects in the items array
of reviews.json. Publication checks all digests inside one transaction. Re-read changes on 412.
A single document passed to import is wrapped as one batch item. Supply --version when updating it.

All examples are synthetic. RecipeProcessE2eTest demonstrates the entire flow with a disposable CA,
two administrators, Identity, Mailpit, JetStream and an isolated PostgreSQL server.
