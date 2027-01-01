#!/usr/bin/env bash

set -Eeuo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
detector="${script_dir}/detect-ci-scope.sh"
python3 "${script_dir}/test-service-ci-scope.py"

case_output=""

classify() {
  case_output="$(
    printf '%s\0' "$@" |
      env -u GITHUB_OUTPUT -u GITHUB_STEP_SUMMARY bash "$detector" --paths-from-stdin
  )"
}

expect_flag() {
  local flag="$1"
  local expected="$2"
  local actual
  actual="$(printf '%s\n' "$case_output" | awk -F= -v key="$flag" '$1 == key { print $2 }')"
  if [[ "$actual" != "$expected" ]]; then
    echo "expected ${flag}=${expected}, got ${actual:-<missing>}" >&2
    echo "$case_output" >&2
    exit 1
  fi
}

for path in apps/web/src/app/root.tsx apps/admin/index.html packages/ui/src/styles.css \
  tools/frontend/smoke.spec.ts eslint.config.mjs steiger.config.js tsconfig.base.json; do
  classify "$path"
  expect_flag frontend true
  expect_flag typescript_client false
  expect_flag mobile false
  expect_flag public_client false
  expect_flag identity false
done
for path in pnpm-lock.yaml pnpm-workspace.yaml package.json tools/frontend/tsconfig.client.json \
  tools/frontend/tsconfig.browser-client.json tools/frontend/browser/sessions.ts .github/workflows/ci.yml; do
  classify "$path"
  expect_flag frontend true
  expect_flag typescript_client true
done
for path in contracts/openapi/public/identity.yaml contracts/openapi/generation.yaml build.gradle.kts; do
  classify "$path"
  expect_flag typescript_client true
  expect_flag frontend false
done
for path in contracts/openapi/planned.yaml apps/admin/AGENTS.md docs/frontend/README.md; do
  classify "$path"
  expect_flag typescript_client false
  expect_flag frontend false
done

classify backend/services/identity/application/src/main/kotlin/example.kt
expect_flag identity true
expect_flag notification_sink false
expect_flag platform false
expect_flag public_client false
expect_flag mobile false
expect_flag identity_image true
expect_flag identity_container true

classify backend/services/identity/application/src/test/kotlin/example.kt
expect_flag identity true
expect_flag identity_image false

classify backend/platform/starter-messaging/src/main/kotlin/example.kt
expect_flag platform true
expect_flag platform_messaging true
expect_flag platform_web false
expect_flag identity true
expect_flag notification_sink true
expect_flag public_client false
expect_flag mobile false
expect_flag identity_image true

classify backend/platform/starter-testing/src/main/kotlin/example.kt
expect_flag platform true
expect_flag platform_web true
expect_flag platform_postgres false
expect_flag platform_messaging true
expect_flag platform_testing true
expect_flag identity true
expect_flag notification_sink true
expect_flag identity_image false

classify \
  backend/platform/starter-messaging/src/test/kotlin/example.kt \
  backend/platform/starter-web/README.md
expect_flag platform true
expect_flag platform_web false
expect_flag platform_messaging true
expect_flag identity false
expect_flag notification_sink false
expect_flag identity_image false

classify backend/platform/starter-testing/src/test/kotlin/example.kt
expect_flag platform true
expect_flag platform_web false
expect_flag platform_messaging false
expect_flag platform_testing true
expect_flag identity false
expect_flag notification_sink false

classify contracts/openapi/public/identity.yaml
expect_flag service_contracts true
expect_flag identity true
expect_flag public_client true
expect_flag mobile false
expect_flag planned_openapi false
expect_flag identity_image true

classify contracts/openapi/planned.yaml
expect_flag service_contracts true
expect_flag recipe false
expect_flag identity false
expect_flag public_client false
expect_flag mobile false
expect_flag planned_openapi true

classify contracts/openapi/generation.yaml
expect_flag service_contracts true
expect_flag identity true
expect_flag public_client true
expect_flag identity_image true
expect_flag identity_container true
expect_flag mobile false
expect_flag planned_openapi false

for source_set in commonMain commonTest jvmMain jvmTest; do
  classify "apps/mobile/shared/src/${source_set}/kotlin/example.kt"
  expect_flag mobile true
  expect_flag public_client false
  expect_flag identity false
  case "$source_set" in
    commonMain | jvmMain) expect_flag media true ;;
    commonTest | jvmTest) expect_flag media false ;;
  esac
done

classify apps/mobile/README.md
expect_flag mobile false

# The Identity erasure suite loads every owner schema and checks the event
# model against the complete descriptor inventory. These are test-only inputs.
for owner in food_catalog health meal_planner media notification nutrition progress recipe user; do
  for input in service.yaml src/main/resources/db/migration/V999__change.sql; do
    classify "backend/services/${owner}/${input}"
    expect_flag identity true
    expect_flag identity_image false
  done
done
classify docs/architecture/model/events.yaml
expect_flag identity true
expect_flag identity_image false
expect_flag service_contracts true
classify backend/services/media/src/main/kotlin/Example.kt
expect_flag identity false

classify backend/services/identity/README.md
expect_flag identity false

classify backend/services/identity/src/main/resources/template.md
expect_flag identity true
expect_flag identity_image true

for resource_name in README.md AGENTS.md CLAUDE.md; do
  classify "backend/services/identity/src/main/resources/${resource_name}"
  expect_flag identity true
  expect_flag identity_image true
  expect_flag identity_container true
done

classify deploy/production/README.md
expect_flag compose false

classify infra/terraform/environments/production/main.tf
expect_flag terraform true
expect_flag compose false
expect_flag identity false

classify deploy/docker/identity.Dockerfile
expect_flag compose true
expect_flag identity_image true
expect_flag identity_container true

classify .dockerignore
expect_flag compose true
expect_flag identity_image true

classify docs/adr/README.md
for flag in \
  go_api platform identity notification_sink service_contracts planned_openapi \
  public_client mobile compose terraform identity_image identity_container; do
  expect_flag "$flag" false
done

classify .github/workflows/ci.yml
for flag in \
  go_api platform identity notification_sink service_contracts planned_openapi \
  public_client mobile compose terraform; do
  expect_flag "$flag" true
done
expect_flag identity_image false
expect_flag identity_container true

if printf '%s\0' backend/services/new-service/src/main/kotlin/example.kt |
  env -u GITHUB_OUTPUT -u GITHUB_STEP_SUMMARY bash "$detector" --paths-from-stdin >/dev/null 2>&1; then
  echo "an unmapped backend service unexpectedly passed change detection" >&2
  exit 1
fi

for unmapped_path in \
  packages/unregistered/index.ts \
  apps/unregistered/index.ts \
  apps/mobile/shared/src/androidMain/kotlin/example.kt \
  apps/mobile/shared/src/androidUnitTest/kotlin/example.kt \
  apps/mobile/shared/src/androidDebug/kotlin/example.kt \
  apps/mobile/shared/src/iosMain/kotlin/example.kt \
  apps/mobile/shared/src/iosTest/kotlin/example.kt \
  apps/mobile/shared/src/iosArm64Main/kotlin/example.kt \
  apps/mobile/shared/src/iosSimulatorArm64Main/kotlin/example.kt \
  apps/mobile/shared/src/newTargetMain/kotlin/example.kt \
  apps/mobile/shared/src/iosMain/resources/README.md \
  apps/mobile/androidApp/src/main/kotlin/example.kt \
  apps/mobile/iosApp/example.swift \
  backend/clients/new-service/src/main/kotlin/example.kt \
  contracts/openapi/internal/new-service.yaml \
  contracts/openapi/browser/new-service.yaml \
  contracts/openapi/openapi.yaml \
  deploy/new-environment/compose.yaml \
  infra/terraform/environments/new-environment/main.tf \
  infra/terraform/root.tf; do
  if printf '%s\0' "$unmapped_path" |
    env -u GITHUB_OUTPUT -u GITHUB_STEP_SUMMARY bash "$detector" --paths-from-stdin >/dev/null 2>&1; then
    echo "an unmapped path unexpectedly passed change detection: ${unmapped_path}" >&2
    exit 1
  fi
done

classify deploy/docker/new-service.Dockerfile
expect_flag compose true
expect_flag identity_image false

unsafe_path=$'apps/unmapped/\n::warning::unexpected'
if case_output="$(printf '%s\0' "$unsafe_path" | env -u GITHUB_OUTPUT -u GITHUB_STEP_SUMMARY \
  bash "$detector" --paths-from-stdin 2>&1)"; then
  echo "an unmapped path with a newline unexpectedly passed change detection" >&2
  exit 1
fi
[[ "$case_output" == *"Unmapped CI path: "* ]]
[[ "$case_output" != *$'\n::warning::unexpected'* ]]

fixture_dir="$(mktemp -d)"
trap 'rm -rf -- "$fixture_dir"' EXIT
git init --quiet "$fixture_dir"

fixture_git() {
  git -C "$fixture_dir" -c core.hooksPath=/dev/null "$@"
}

commit_fixture() {
  fixture_git add --all
  fixture_git -c user.name=Fixture -c user.email=fixture@example.invalid \
    commit --quiet --allow-empty --no-gpg-sign -m "$1"
  fixture_git rev-parse HEAD
}

classify_git() {
  case_output="$(cd "$fixture_dir" && env -u GITHUB_OUTPUT -u GITHUB_STEP_SUMMARY \
    bash "$detector" "$1" "$2" "$3" 2>&1)"
}

expect_git_rejected() {
  local base="$1"
  local head="$2"
  local event="$3"
  local path="$4"
  if classify_git "$base" "$head" "$event"; then
    printf 'an unmapped Git path unexpectedly passed change detection: %s\n' "$path" >&2
    exit 1
  fi
  [[ "$case_output" == *"Unmapped CI path: ${path}"* ]]
}

empty_head="$(commit_fixture empty)"
mkdir -p "$fixture_dir/contracts/openapi"
printf 'legacy contract\n' > "$fixture_dir/contracts/openapi/openapi.yaml"
legacy_head="$(commit_fixture legacy)"
expect_git_rejected "$empty_head" "$legacy_head" push contracts/openapi/openapi.yaml

printf 'modified legacy contract\n' > "$fixture_dir/contracts/openapi/openapi.yaml"
modified_head="$(commit_fixture modify-legacy)"
rm "$fixture_dir/contracts/openapi/openapi.yaml"
expect_git_rejected "$legacy_head" "$modified_head" pull_request contracts/openapi/openapi.yaml
deleted_head="$(commit_fixture delete-legacy)"
classify_git "$modified_head" "$deleted_head" push
expect_flag service_contracts true
expect_flag planned_openapi true
expect_flag public_client true

fixture_git checkout "$legacy_head" -- contracts/openapi/openapi.yaml
restored_head="$(commit_fixture restore-legacy)"
mv "$fixture_dir/contracts/openapi/openapi.yaml" "$fixture_dir/contracts/openapi/planned.yaml"
renamed_head="$(commit_fixture rename-legacy)"
classify_git "$restored_head" "$renamed_head" pull_request
expect_flag service_contracts true
expect_flag planned_openapi true
expect_flag public_client true

printf 'unknown contract\n' > "$fixture_dir/contracts/openapi/unknown.yaml"
unknown_head="$(commit_fixture unknown-contract)"
expect_git_rejected "$renamed_head" "$unknown_head" push contracts/openapi/unknown.yaml
rm "$fixture_dir/contracts/openapi/unknown.yaml"
unknown_deleted_head="$(commit_fixture delete-unknown)"
expect_git_rejected "$unknown_head" "$unknown_deleted_head" pull_request contracts/openapi/unknown.yaml


classify backend/services/notification/application/src/main/kotlin/example.kt
expect_flag notification true
expect_flag notification_image true
expect_flag notification_container true
expect_flag identity false
expect_flag public_client false
classify backend/services/notification/src/test/kotlin/example.kt
expect_flag notification true
expect_flag notification_image false
expect_flag identity false
classify backend/services/notification/service.yaml
expect_flag service_contracts true
expect_flag compose true
classify contracts/openapi/public/notification.yaml
expect_flag notification true
expect_flag notification_image true
expect_flag public_client true
expect_flag service_contracts true
expect_flag identity false
classify backend/platform/starter-postgres/src/main/kotlin/example.kt
expect_flag notification true
expect_flag notification_image true
classify backend/platform/starter-testing/src/main/kotlin/example.kt
expect_flag notification true
expect_flag notification_image false
classify backend/clients/identity/src/main/kotlin/JwksClient.kt
expect_flag notification true
expect_flag notification_image true
expect_flag identity true
expect_flag identity_image false
classify deploy/docker/notification.Dockerfile
expect_flag notification_image true
expect_flag notification_container true
expect_flag identity_image false
classify backend/tools/service-template/create-service.py
expect_flag identity true
expect_flag notification true
classify .github/workflows/publish-service-image.yml
expect_flag identity_image true
expect_flag notification_image true
classify docs/adr/README.md
expect_flag notification false
expect_flag notification_image false
expect_flag notification_container false

classify backend/services/identity/src/main/kotlin/security/KeyMaterial.kt
expect_flag identity true
expect_flag notification true
expect_flag identity_image true
expect_flag notification_image false
classify backend/services/identity/src/test/kotlin/IdentityTest.kt
expect_flag notification false
classify contracts/openapi/public/identity.yaml
expect_flag notification true
expect_flag notification_image false

classify backend/services/user/src/main/kotlin/example.kt
expect_flag user true
expect_flag identity false
classify contracts/openapi/public/user.yaml
expect_flag user true
expect_flag public_client true
expect_flag service_contracts true
for path in settings.gradle.kts backend/platform/starter-web/src/main/kotlin/example.kt backend/platform/starter-messaging/src/main/kotlin/example.kt backend/platform/starter-testing/src/main/kotlin/example.kt; do
  classify "$path"
  expect_flag user true
done

classify contracts/openapi/internal/progress.yaml
expect_flag food_catalog true
classify backend/services/health/src/test/kotlin/Fixture.kt
expect_flag health true
expect_flag food_catalog false
classify apps/mobile/shared/src/commonTest/kotlin/ClientTest.kt
expect_flag food_catalog false
classify backend/services/food_catalog/src/main/kotlin/Example.kt
expect_flag food_catalog true
classify backend/services/food_catalog/service.yaml
expect_flag food_catalog true
expect_flag service_contracts true
expect_flag compose true
classify contracts/openapi/public/food_catalog.yaml
expect_flag food_catalog true
expect_flag public_client true
classify backend/tools/process-fixtures/src/Fixture.kt
expect_flag progress true
expect_flag food_catalog true
classify backend/services/nutrition/src/main/kotlin/Example.kt
expect_flag food_catalog true
expect_flag nutrition true
expect_flag media true
expect_flag identity false
classify contracts/openapi/public/nutrition.yaml
expect_flag nutrition true
expect_flag public_client true
classify backend/platform/starter-messaging/src/main/kotlin/Example.kt
expect_flag nutrition true
classify .github/workflows/ci.yml
expect_flag nutrition true

for plugin in CookieSpringServicePlugin CookieKotlinLibraryPlugin CookieKotlinMultiplatformPlugin; do
  classify "build-logic/src/main/kotlin/${plugin}.kt"
  expect_flag nutrition true
done

for dependency in contracts/openapi/public/notification.yaml contracts/openapi/public/identity.yaml backend/services/notification/application/src/main/kotlin/Handler.kt backend/services/notification/domain/src/main/kotlin/Projection.kt backend/services/notification/application/build.gradle.kts backend/services/notification/src/main/kotlin/Consumer.kt backend/services/notification/build.gradle.kts apps/mobile/shared/src/commonMain/kotlin/Transport.kt; do
  classify "$dependency"
  expect_flag nutrition true
done

classify backend/services/health/src/main/kotlin/example.kt
expect_flag health true

classify backend/services/media/src/main/kotlin/Example.kt
expect_flag media true
expect_flag public_client false
expect_flag nutrition false
classify contracts/openapi/public/media.yaml
expect_flag media true
expect_flag public_client true
expect_flag service_contracts true
expect_flag nutrition true
classify contracts/openapi/internal/media.yaml
expect_flag food_catalog true
expect_flag media true
expect_flag nutrition true
expect_flag service_contracts true
expect_flag public_client false
classify backend/clients/media/src/main/kotlin/Example.kt
expect_flag food_catalog true
expect_flag media true
expect_flag nutrition true
expect_flag public_client false
for path in .github/workflows/ci.yml settings.gradle.kts apps/mobile/shared/build.gradle.kts contracts/openapi/public/identity.yaml backend/platform/starter-postgres/src/main/kotlin/Example.kt backend/platform/starter-messaging/src/main/kotlin/Example.kt backend/platform/starter-testing/src/main/kotlin/Example.kt; do
  classify "$path"
  expect_flag media true
done

classify backend/tools/planning-fixture/src/main/kotlin/com/cookie/planning/fixture/Main.kt
expect_flag meal_planner true
for path in backend/services/meal_planner/domain/src/main/kotlin/Solver.kt \
  backend/services/meal_planner/application/src/main/kotlin/PlanningPorts.kt; do
  classify "$path"
  expect_flag meal_planner true
  expect_flag recipe true
done
for path in deploy/docker/meal_planner.Dockerfile deploy/docker/planning-user.init.sql \
  contracts/tests/shopping-import.sql contracts/dbml/shopping.dbml contracts/openapi/public/notification.yaml; do
  classify "$path"
  expect_flag meal_planner true
done
classify contracts/openapi/internal/meal_planner.yaml
expect_flag meal_planner true
expect_flag recipe true
classify contracts/openapi/internal/user.yaml
expect_flag meal_planner true
expect_flag recipe true
expect_flag user true
classify contracts/dbml/meal-planner.dbml
expect_flag meal_planner true
expect_flag recipe true

classify backend/services/recipe/domain/src/main/kotlin/Ingredient.kt
expect_flag recipe true
expect_flag public_client false
classify contracts/openapi/public/recipe.yaml
expect_flag planned_openapi true
expect_flag recipe true
expect_flag public_client true
classify backend/services/progress/src/main/kotlin/Example.kt
expect_flag progress true
classify contracts/openapi/public/progress.yaml
expect_flag progress true
expect_flag public_client true
classify contracts/openapi/operator/recipe.yaml
expect_flag recipe true
expect_flag public_client false
expect_flag service_contracts true
classify contracts/openapi/internal/recipe.yaml
expect_flag recipe true
expect_flag public_client false
expect_flag service_contracts true
classify contracts/openapi/internal/progress.yaml
expect_flag progress true
expect_flag service_contracts true
expect_flag public_client false
classify backend/clients/progress/src/main/kotlin/Example.kt
expect_flag progress true
expect_flag food_catalog false
classify contracts/openapi/internal/identity.yaml
expect_flag identity true
expect_flag service_contracts true
expect_flag public_client false
classify docs/architecture/model/sync-calls.yaml
expect_flag identity true
expect_flag progress true
expect_flag service_contracts true
classify backend/services/user/src/main/kotlin/Example.kt
expect_flag progress true
expect_flag user true
classify contracts/openapi/public/health.yaml
expect_flag health true
expect_flag service_contracts true
expect_flag public_client true

classify backend/contracts/health-assessment/src/main/kotlin/example.kt
expect_flag health true
expect_flag user true
expect_flag progress true
expect_flag identity false

for config in user-consumer user-nats-permissions; do
  classify "deploy/production/config/${config}.json"
  expect_flag health true
  expect_flag user true
done
classify apps/mobile/shared/src/commonMain/kotlin/Transport.kt
expect_flag health true

classify contracts/openapi/browser/web_bff.yaml
expect_flag frontend true
expect_flag web_bff true
expect_flag typescript_client true
expect_flag service_contracts true
expect_flag public_client false
expect_flag mobile false
expect_flag identity false
classify backend/services/web_bff/src/main/kotlin/Example.kt
expect_flag web_bff true
expect_flag typescript_client false
expect_flag public_client false
for path in settings.gradle.kts .github/workflows/ci.yml contracts/openapi/runtime.yaml \
  backend/platform/starter-web/src/main/kotlin/Example.kt backend/platform/starter-postgres/src/main/kotlin/Example.kt \
  backend/platform/starter-testing/src/main/kotlin/Example.kt deploy/docker/web-bff.Caddyfile \
  deploy/docker/web-bff.live.compose.yaml deploy/docker/web-bff.owners.compose.yaml \
  backend/clients/identity/build.gradle.kts contracts/openapi/internal/identity.yaml \
  deploy/docker/web-bff.compose.yaml deploy/docker/web_bff.Dockerfile \
  tools/frontend/browser/session.ts tools/frontend/browser/tabs.mjs .github/actions/setup-frontend/action.yml; do
  classify "$path"
  expect_flag web_bff true
done
classify backend/platform/starter-messaging/src/main/kotlin/Example.kt
expect_flag web_bff true
classify frontend/apps/admin/src/pages/example.tsx
expect_flag web_bff false
for path in apps/web/src/app/root.tsx apps/web/package.json packages/ui/src/styles.css \
  apps/admin/src/app/main.tsx apps/admin/package.json tools/frontend/browser/admin-auth-live.mjs \
  tools/frontend/generate-browser.mjs tools/frontend/tsconfig.browser-types.json; do
  classify "$path"
  expect_flag frontend true
  expect_flag web_bff true
done
classify apps/web/README.md
expect_flag web_bff false
classify apps/admin/AGENTS.md
expect_flag web_bff false

echo "CI scope mapping tests passed."
