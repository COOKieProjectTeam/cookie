.PHONY: api-run identity-run notification-run test fmt openapi-generate dev-build dev-build-identity dev-build-notification dev-build-notification-sink dev-up dev-down compose-up compose-down terraform-fmt architecture-setup architecture-build architecture-check architecture-serve

GRADLEW = $(if $(filter Windows_NT,$(OS)),gradlew.bat,./gradlew)
ifeq ($(OS),Windows_NT)
export GOCACHE := $(CURDIR)/.cache/go-build
export GOENV := $(CURDIR)/.cache/go-env/goenv
GO_ENV =
else
export RECIPE_OPERATOR_UID ?= $(shell id -u)
GO_ENV = GOCACHE=$(CURDIR)/.cache/go-build GOENV=$(CURDIR)/.cache/go-env/goenv
endif
COMPOSE ?= $(shell if docker compose version >/dev/null 2>&1; then printf '%s' 'docker compose'; else printf '%s' 'docker-compose'; fi)

api-run:
	$(GO_ENV) go run ./apps/api/cmd/api

identity-run:
	COOKIE_DEV_NOTIFICATION_PRIVATE_KEY_OUTPUT_PATH="$${COOKIE_DEV_NOTIFICATION_PRIVATE_KEY_OUTPUT_PATH:-$(CURDIR)/.cache/dev/notification-private.jwk}" ./gradlew :backend:services:identity:bootRun --args='--spring.profiles.active=dev'

notification-run:
	COOKIE_NOTIFICATION_PRIVATE_KEY_PATH="$${COOKIE_NOTIFICATION_PRIVATE_KEY_PATH:-$(CURDIR)/.cache/dev/notification-private.jwk}" ./gradlew :backend:services:notification:bootRun --args='--spring.profiles.active=dev'

test:
	$(GO_ENV) go test ./apps/api/...
	$(GO_ENV) go vet ./apps/api/...
	$(GRADLEW) :backend:services:web_bff:check :backend:services:meal_planner:check :backend:services:food_catalog:check :backend:services:recipe:check validatePlannedOpenApi validateServiceDescriptors :backend:platform:starter-web:check :backend:platform:starter-postgres:check :backend:platform:starter-messaging:check :backend:platform:starter-testing:check :backend:services:identity:check :backend:services:notification:check :backend:services:user:check :backend:services:health:check :backend:services:progress:check :backend:clients:health:check :backend:services:nutrition:check :backend:tools:notification-sink:check compileKmpPublicClient :backend:services:media:check :backend:clients:media:check

fmt:
	gofmt -w $$(find apps/api -name '*.go' -type f)

openapi-generate:
	$(GRADLEW) :backend:services:web_bff:openApiGenerate :backend:services:web_bff:generateRuntimeOpenApi :backend:services:meal_planner:openApiGenerate :backend:services:meal_planner:generateRuntimeOpenApi :backend:services:meal_planner:generateInternalOpenApi :backend:clients:meal_planner:openApiGenerate :backend:clients:user:openApiGenerate :backend:clients:health:openApiGenerate :backend:services:health:openApiGenerate :backend:services:health:generateRuntimeOpenApi :backend:services:health:generateInternalOpenApi :backend:services:user:generateInternalOpenApi :backend:services:food_catalog:openApiGenerate :backend:services:food_catalog:generateRuntimeOpenApi :backend:services:recipe:generateOperatorOpenApi :backend:services:recipe:generateInternalOpenApi :backend:clients:recipe:openApiGenerate :backend:services:recipe:openApiGenerate :backend:services:recipe:generateRuntimeOpenApi :backend:services:identity:openApiGenerate :backend:services:identity:generateRuntimeOpenApi :backend:services:notification:openApiGenerate :backend:services:notification:generateRuntimeOpenApi :backend:services:user:openApiGenerate :backend:services:user:generateRuntimeOpenApi bundlePublicOpenApi validateBundledPublicOpenApi validatePlannedOpenApi validateServiceDescriptors compileKmpPublicClient :backend:services:media:openApiGenerate :backend:services:media:generateRuntimeOpenApi :backend:services:media:generateInternalOpenApi :backend:clients:media:openApiGenerate

dev-build: dev-build-identity dev-build-notification

dev-build-identity:
	$(COMPOSE) -f deploy/docker/compose.yaml build identity

dev-build-notification:
	$(COMPOSE) -f deploy/docker/compose.yaml build notification

dev-build-notification-sink:
	$(COMPOSE) -f deploy/docker/compose.yaml build notification-sink

dev-up:
	$(COMPOSE) -f deploy/docker/compose.yaml up --build

dev-down:
	$(COMPOSE) -f deploy/docker/compose.yaml down

compose-up: dev-up

compose-down: dev-down

terraform-fmt:
	terraform fmt -recursive infra/terraform

PYTHON = $(if $(filter Windows_NT,$(OS)),py -3.13,python3)
ARCHITECTURE_PYTHON = .cache/architecture-explorer-venv/$(if $(filter Windows_NT,$(OS)),Scripts/python.exe,bin/python)
ARCHITECTURE_REQUIREMENTS = docs/architecture/explorer/requirements.txt

.cache/architecture-explorer-venv/.requirements-installed: $(ARCHITECTURE_REQUIREMENTS)
	$(PYTHON) -m venv .cache/architecture-explorer-venv
	$(ARCHITECTURE_PYTHON) -m pip install -r $(ARCHITECTURE_REQUIREMENTS)
	$(PYTHON) -c "from pathlib import Path; Path('$@').touch()"

architecture-setup: .cache/architecture-explorer-venv/.requirements-installed

architecture-build: architecture-setup
	$(ARCHITECTURE_PYTHON) docs/architecture/explorer/build.py

architecture-check: architecture-setup
	$(ARCHITECTURE_PYTHON) docs/architecture/explorer/build.py --check
	$(ARCHITECTURE_PYTHON) -m unittest discover -s docs/architecture/explorer/tests -p 'test_*.py'
	node --check docs/architecture/explorer/app.js
	node --test docs/architecture/explorer/tests/test_ui.cjs

architecture-serve:
	$(PYTHON) -m http.server 8099 --bind 127.0.0.1 --directory docs/architecture/explorer

WEB_BFF_COMPOSE = docker compose -f deploy/docker/web-bff.compose.yaml
.PHONY: web-bff-up web-bff-down web-bff-test web-bff-smoke
web-bff-up:
	$(PYTHON) backend/services/web_bff/ops/dev-credentials.py
	$(WEB_BFF_COMPOSE) config --quiet
	$(WEB_BFF_COMPOSE) build site
	$(WEB_BFF_COMPOSE) up --no-build -d

web-bff-down:
	$(WEB_BFF_COMPOSE) down

web-bff-test:
	$(GRADLEW) :backend:services:web_bff:check :backend:services:web_bff:integrationTest :backend:services:web_bff:bootJar

web-bff-smoke: web-bff-up
	$(PYTHON) backend/services/web_bff/ops/smoke.py

WEB_BFF_LIVE = $(WEB_BFF_COMPOSE) -f deploy/docker/web-bff.live.compose.yaml -f deploy/docker/web-bff.owners.compose.yaml
.PHONY: web-bff-live web-bff-live-down
web-bff-live:
	$(PYTHON) backend/services/web_bff/ops/dev-credentials.py
	node backend/services/web_bff/ops/live.mjs --prepare
	$(GRADLEW) :backend:services:web_bff:bootJar :backend:services:identity:bootJar :backend:services:notification:bootJar :backend:services:user:bootJar generateTypeScriptBrowserClient
	$(WEB_BFF_LIVE) config --quiet
	$(WEB_BFF_LIVE) up -d --force-recreate
	node backend/services/web_bff/ops/live.mjs

web-bff-live-down:
	$(WEB_BFF_LIVE) down

RECIPE_COMPOSE = docker compose -f deploy/docker/compose.yaml -f deploy/docker/recipe.compose.yaml
.PHONY: recipe-build recipe-up recipe-down recipe-test recipe-contracts
recipe-build:
	$(RECIPE_COMPOSE) build recipe-api recipe-migrate
recipe-up: recipe-db-credentials
	$(RECIPE_COMPOSE) up -d --build recipe-api
recipe-down:
	$(RECIPE_COMPOSE) stop recipe-operator recipe-api recipe-migrate recipe-postgres
recipe-test:
	$(GRADLEW) :backend:services:recipe:check :backend:services:recipe:integrationTest
recipe-contracts:
	$(GRADLEW) validateServiceDescriptors validateBundledPublicOpenApi :backend:services:recipe:openApiValidate

.PHONY: recipe-db-credentials recipe-dev-credentials recipe-operator-up recipe-dbml-test recipe-process-test
recipe-db-credentials:
	$(PYTHON) backend/services/recipe/ops/dev-db.py

recipe-dev-credentials: recipe-db-credentials
	$(PYTHON) backend/services/recipe/ops/dev-credentials.py
recipe-operator-up: recipe-db-credentials
	$(RECIPE_COMPOSE) up -d --build recipe-operator

recipe-dbml-test:
	$(PYTHON) backend/services/recipe/ops/dbml-test.py

recipe-process-test:
	$(GRADLEW) :backend:services:recipe:processE2e

.PHONY: food-catalog-up food-catalog-build
food-catalog-build:
	$(COMPOSE) -f deploy/docker/compose.yaml -f deploy/docker/food-catalog.compose.yaml build catalog-migrate nutrition-migrate

food-catalog-up:
	$(COMPOSE) -f deploy/docker/compose.yaml -f deploy/docker/food-catalog.compose.yaml up -d --build food-catalog nutrition

ifneq ($(OS),Windows_NT)
export PLANNER_DEV_UID ?= $(shell id -u)
endif
PLANNER_COMPOSE = docker compose -p cookie-planner -f deploy/docker/compose.yaml -f deploy/docker/recipe.compose.yaml -f deploy/docker/progress.compose.yaml -f deploy/docker/meal-planner.compose.yaml
.PHONY: meal-planner-benchmark meal-planner-dev-credentials meal-planner-process-test meal-planner-up meal-planner-down
meal-planner-dev-credentials: recipe-db-credentials
	$(PYTHON) backend/services/meal_planner/ops/dev-credentials.py
meal-planner-up: meal-planner-dev-credentials
	$(PLANNER_COMPOSE) up --build -d meal-planner-api meal-planner-worker meal-planner-publisher notification progress
meal-planner-down:
	$(PLANNER_COMPOSE) down
meal-planner-process-test:
	$(GRADLEW) :backend:services:meal_planner:processE2e
meal-planner-benchmark:
	$(GRADLEW) :backend:services:meal_planner:solverBenchmark

.PHONY: meal-planner-build meal-planner-test meal-planner-contracts
meal-planner-build:
	$(GRADLEW) :backend:services:meal_planner:bootJar
meal-planner-test:
	$(GRADLEW) :backend:services:meal_planner:check :backend:services:meal_planner:integrationTest
meal-planner-contracts:
	$(GRADLEW) validateBundledPublicOpenApi validateServiceDescriptors validateInternalAccessPolicies compileKmpPublicClient
