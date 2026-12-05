.PHONY: up down test trace trace-strict lint-api check format web-check

GRADLE ?= $(shell test -x backend/gradlew && echo ./gradlew || echo gradle)

# The override is optional and local-only. It exists so the stack can run beside another project that
# already holds 5432/6379; without it the tracked file's ports are used as-is.
COMPOSE_OVERRIDE := $(wildcard infra/docker-compose.override.yml)
COMPOSE_FILES := -f infra/docker-compose.yml $(if $(COMPOSE_OVERRIDE),-f $(COMPOSE_OVERRIDE))

up:
	docker compose $(COMPOSE_FILES) up -d

down:
	docker compose $(COMPOSE_FILES) down

test:
	cd backend && $(GRADLE) test

trace:
	python3 tools/check_traceability.py

trace-strict:
	python3 tools/check_traceability.py --strict

lint-api:
	npx --yes @stoplight/spectral-cli lint specs/api/openapi.yaml --ruleset specs/api/.spectral.yaml

format:
	cd backend && $(GRADLE) spotlessApply

check: trace lint-api
	cd backend && $(GRADLE) spotlessCheck check

web-check:
	cd web && npm run build
