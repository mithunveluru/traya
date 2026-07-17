COMPOSE = docker compose -f infrastructure/docker/docker-compose.yml $(if $(wildcard .env),--env-file .env)

.PHONY: up down test build lint hooks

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
