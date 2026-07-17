COMPOSE = docker compose -f infrastructure/docker/docker-compose.yml $(if $(wildcard .env),--env-file .env)

.PHONY: up down test build lint hooks seed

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

seed:
	$(COMPOSE) exec -T postgres psql -U traya -d traya -c \
		"INSERT INTO tenants (id, name) VALUES ('tnt_local', 'local') ON CONFLICT (id) DO NOTHING"
