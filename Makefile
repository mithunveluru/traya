COMPOSE = docker compose -f infrastructure/docker/docker-compose.yml $(if $(wildcard .env),--env-file .env)

# services read TRAYA_AUTH_SECRET from the environment, .env is the local source
ifneq (,$(wildcard .env))
include .env
export
endif

.PHONY: up down dev dev-stop test build lint hooks seed register-schemas secret token chaos

# each pane sources .env itself, the tmux server may predate it
ENV = set -a; . ./.env; set +a;

up:
	$(COMPOSE) up -d

# ponytail: tmux over a process manager, panes are individually restartable
dev:
	@tmux has-session -t traya 2>/dev/null && exec tmux attach -t traya; \
	tmux new-session -d -s traya -c $(CURDIR); \
	tmux send-keys -t traya '$(ENV) ./gradlew :services:telemetry-gateway:bootRun' C-m; \
	for t in :services:stream-processor:bootRun :services:intelligence:app:bootRun :services:api-bff:bootRun; do \
		tmux split-window -t traya -c $(CURDIR); \
		tmux select-layout -t traya tiled; \
		tmux send-keys -t traya "$(ENV) ./gradlew $$t" C-m; \
	done; \
	tmux split-window -t traya -c $(CURDIR); \
		tmux select-layout -t traya tiled; \
	tmux send-keys -t traya 'pnpm --filter @traya/dashboard dev' C-m; \
	tmux select-layout -t traya tiled; \
	tmux attach -t traya

# bootRun apps are children of the gradle daemon, killing the pane leaves them holding ports
dev-stop:
	-tmux kill-session -t traya
	-fuser -k 8082/tcp 8083/tcp 8084/tcp 8085/tcp 5173/tcp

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

seed:
	$(COMPOSE) exec -T postgres psql -U "$${POSTGRES_USER:-traya}" -d "$${POSTGRES_DB:-traya}" -c \
		"INSERT INTO tenants (id, name) VALUES ('tnt_local', 'local') ON CONFLICT (id) DO NOTHING"
register-schemas:
	./gradlew :libs:schema:registerSchemas
