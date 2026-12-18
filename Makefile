.PHONY: dev dev-full docs-stack down clean logs test guide docs docs-check docs-serve docs-all

# make dev starts the compose files .env names in COMPOSE_FILE, by default the product with the example tenants.
DEV_FILES = $(or $(shell sed -n 's/^COMPOSE_FILE=//p' .env 2>/dev/null),compose.yml:it/compose.yml)
DEV_COMPOSE = COMPOSE_FILE=$(DEV_FILES) docker compose
FULL_STACK = -f compose.yml -f it/compose.yml -f it/compose.keycloak.yml -f it/compose.ci.yml
DOCS_STACK = $(FULL_STACK) -f it/compose.docs.yml

dev:
	./it/scripts/seed-local-repos.sh
	$(DEV_COMPOSE) --profile images build opencode-dev
	$(DEV_COMPOSE) up -d --build
	@echo "Agent Platform: http://localhost:8080"

dev-full:
	./it/scripts/seed-local-repos.sh
	docker compose $(FULL_STACK) --profile images build opencode-dev
	docker compose $(FULL_STACK) up -d --build
	@echo "Agent Platform with Keycloak, Gerrit and Jenkins: http://localhost:8080"

# BUILD=no starts the images there are, for hosts where compose can't build them (then build each by hand first,
# e.g. docker build --network host --build-context edd-core=../edd-core -t opencode-manager-manager .).
docs-stack: clean
	SEED_VARIANT=docs ./it/scripts/seed-local-repos.sh
ifeq ($(BUILD),no)
	docker compose $(DOCS_STACK) up -d --no-build
else
	docker compose $(DOCS_STACK) --profile images build opencode-dev
	docker compose $(DOCS_STACK) up -d --build
endif
	./it/scripts/wait-for-stack.sh
	@echo "Documentation stack with the scripted LLM: http://localhost:8080 (back to a real LLM: make clean && make dev-full)"

down:
	docker compose $(DOCS_STACK) down --remove-orphans

clean:
	docker ps -aq --filter "label=opencode-manager/session" | xargs -r docker rm -f
	docker compose $(DOCS_STACK) down --volumes --remove-orphans
	docker ps -aq --filter "label=opencode-manager/session" | xargs -r docker rm -f

logs:
	$(DEV_COMPOSE) logs -f manager

test:
	cd service && clojure -M:test:unit
	cd web && clojure -M:shadow-cljs compile test

guide:
	@./it/scripts/stack-llm.sh
	cd web && clojure -M:guide

.venv-docs: docs/requirements.txt
	python3 -m venv .venv-docs
	.venv-docs/bin/pip install -q -r docs/requirements.txt

docs-check: .venv-docs
	.venv-docs/bin/python scripts/check-docs.py

docs: docs-check
	.venv-docs/bin/mkdocs build --strict

docs-serve: .venv-docs
	.venv-docs/bin/mkdocs serve

docs-all: docs-stack guide docs
