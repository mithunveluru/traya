COMPOSE = docker compose -f infrastructure/docker/docker-compose.yml $(if $(wildcard .env),--env-file .env)

# services read TRAYA_AUTH_SECRET from the environment, .env is the local source
ifneq (,$(wildcard .env))
include .env
export
endif

.PHONY: up down test build lint hooks seed register-schemas secret token chaos eval

up:
	$(COMPOSE) up -d

down:
	$(COMPOSE) down

test:
	./gradlew test

build:
	./gradlew build

lint:
	./gradlew spotlessCheck checkstyleMain checkstyleTest
	pnpm lint

hooks:
	git config core.hooksPath .githooks

secret:
	@test -f .env || cp .env.example .env
	@grep -q '^TRAYA_AUTH_SECRET=.\+' .env \
		|| (sed -i.bak '/^TRAYA_AUTH_SECRET=/d' .env && rm -f .env.bak \
		&& printf 'TRAYA_AUTH_SECRET=%s\n' "$$(head -c 32 /dev/urandom | base64 | tr -d '=+/')" >>.env)
	@echo "local signing key in .env, export it before bootRun:  set -a; . ./.env; set +a"

token:
	@test -n "$$TRAYA_AUTH_SECRET" || (echo "run 'make secret' first" >&2; exit 1)
	@./gradlew -q :services:api-bff:mintToken

chaos:
	bash scripts/chaos/run-all.sh

# SPLIT=ci|development, SPEED, WORKERS, DATASETS, SHARD=I/N; starts and removes its own stack
eval:
	bash eval/run.sh

seed:
	$(COMPOSE) exec -T postgres psql -U "$${POSTGRES_USER:-traya}" -d "$${POSTGRES_DB:-traya}" -c \
		"INSERT INTO tenants (id, name) VALUES ('tnt_local', 'local') ON CONFLICT (id) DO NOTHING"
register-schemas:
	./gradlew :libs:schema:registerSchemas
