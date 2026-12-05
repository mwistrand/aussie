COMPOSE=docker compose

.PHONY: up down restart api api-down demo demo-down otel otel-down migrate storage storage-down test coverage config-contract docs-contract deployment-contract deployment-qualification qualification-contract workflow-contract container-contract release-contract release-workflow-contract vulnerability-contract reset demo-deps e2e e2e-soak e2e-logs

SOAK_RUNS ?= 3

up:
	# The API owns Cassandra migrations and runs them before serving traffic.
	$(MAKE) storage
	$(COMPOSE) up -d --build

down:
	$(COMPOSE) down

restart: down up

otel:
	$(COMPOSE) up -d --build jaeger prometheus grafana alertmanager
otel-down:
	$(COMPOSE) stop jaeger prometheus grafana alertmanager || true

storage:
	$(COMPOSE) up -d --build cassandra redis
storage-down:
	$(COMPOSE) stop cassandra redis || true

# Start everything except the demo app
api:
	$(MAKE) otel
	$(MAKE) storage
	$(COMPOSE) up -d --build api

# Stop everything except the demo app
api-down:
	$(MAKE) otel-down || true
	$(MAKE) storage-down || true
	$(COMPOSE) stop api || true

# Start only the demo app
demo:
	$(COMPOSE) up -d demo

# Stop only the demo app
demo-down:
	$(COMPOSE) stop demo || true

# Run tests: api (Gradle) and cli (Go)
test:
	@echo "Running API tests..."
	cd api && ./gradlew test
	@echo "Running CLI tests..."
	cd cli && go test ./...

config-contract:
	python3 tools/config_contract_test.py
	python3 tools/config_contract.py

docs-contract:
	python3 tools/docs_contract_test.py
	python3 tools/docs_contract.py

deployment-contract:
	python3 tools/kubernetes_contract_test.py
	python3 tools/kubernetes_contract.py

workflow-contract:
	python3 tools/workflow_contract_test.py
	python3 tools/workflow_contract.py

container-contract:
	python3 tools/container_contract_test.py
	python3 tools/container_contract.py

release-contract:
	python3 tools/release_contract_test.py

release-workflow-contract:
	python3 tools/release_workflow_contract_test.py
	python3 tools/release_workflow_contract.py

vulnerability-contract:
	python3 tools/vulnerability_exceptions_test.py
	python3 tools/vulnerability_exceptions.py \
		--source-ignorefile /tmp/aussie-source.ignore \
		--image-ignorefile /tmp/aussie-image.ignore

# Disposable kind qualification. Release mode requires AUSSIE_QUALIFICATION_IMAGE;
# pre-release testing may opt into the explicitly experimental local image mode.
deployment-qualification:
	bash tools/kubernetes_qualification.sh

qualification-contract:
	python3 tools/qualification_report_contract_test.py

# Generate coverage reports for API (JaCoCo) and CLI (Go)
coverage:
	@echo "Running API tests with coverage..."
	cd api && ./gradlew test jacocoTestReport
	@echo "Running CLI tests with coverage..."
	cd cli && go test -coverprofile=coverage.out ./... && go tool cover -html=coverage.out -o coverage.html
	@echo ""
	@echo "Coverage reports:"
	@echo "  API: api/build/reports/jacoco/test/html/index.html"
	@echo "  CLI: cli/coverage.html"

migrate:
	@echo "Migrations run by the API's checked, checksummed migration runner..."
	$(COMPOSE) up -d --build --force-recreate api
	@for attempt in $$(seq 1 120); do \
		if curl -fsS http://localhost:1234/q/health/ready > /dev/null; then \
			echo "Migrations complete"; \
			exit 0; \
		fi; \
		sleep 1; \
	done; \
	$(COMPOSE) logs api; \
	exit 1

# Install demo dependencies. Prefer `npm ci` when a lockfile is present so
# repeated runs match the committed lockfile exactly; fall back to `npm install`
# for first-time setup on a fresh clone without one.
demo-deps:
	@if [ -d demo/node_modules ]; then \
		exit 0; \
	fi; \
	if [ -f demo/package-lock.json ]; then \
		echo "Installing demo deps via npm ci..."; \
		cd demo && npm ci; \
	else \
		echo "demo/package-lock.json absent - falling back to npm install..."; \
		cd demo && npm install; \
	fi

# Run the e2e suite (Aussie + demo + Cassandra + Redis in Testcontainers).
# Requires Docker. Standalone from :check; this is intentionally opt-in because
# container boot is slow. See docs/platform/e2e-tests.md.
e2e e2e-soak: demo-deps

e2e:
	cd api && ./gradlew e2eTest

# Repeat the packaged-artifact resilience suite so restart and dependency
# lifecycle regressions are visible in the scheduled gate.
e2e-soak:
	@status=0; i=1; while [ "$$i" -le "$(SOAK_RUNS)" ]; do \
		echo "Packaged resilience run $$i/$(SOAK_RUNS)"; \
		if (cd api && ./gradlew e2eTest --rerun-tasks); then \
			:; \
		else \
			run_status=$$?; \
			if [ "$$status" -eq 0 ]; then status="$$run_status"; fi; \
		fi; \
		i=$$((i + 1)); \
	done; \
	exit "$$status"

# Print the most recent e2e run's container logs.
e2e-logs:
	@latest=$$(ls -1dt api/build/e2e-logs/* 2>/dev/null | head -n1); \
	if [ -z "$$latest" ]; then \
		echo "No e2e logs found under api/build/e2e-logs/"; \
		exit 1; \
	fi; \
	echo "Logs from $$latest:"; \
	for f in api.log demo.log redis.log cassandra.log; do \
		echo; echo "===== $$f ====="; \
		cat "$$latest/$$f" 2>/dev/null || echo "(missing)"; \
	done

reset:
	@echo "Checking Redis and Cassandra are running..."
	@docker exec -i aussie-redis redis-cli ping > /dev/null 2>&1 || (echo "Error: Redis is not running. Start it with 'make api' first." && exit 1)
	@docker exec -i aussie-cassandra cqlsh -e "describe keyspaces" > /dev/null 2>&1 || (echo "Error: Cassandra is not running. Start it with 'make api' first." && exit 1)
	@echo "Flushing Redis data..."
	@docker exec -i aussie-redis redis-cli FLUSHALL || true
	@echo "Dropping Cassandra keyspace 'aussie'..."
	@docker exec -i aussie-cassandra cqlsh -e "DROP KEYSPACE IF EXISTS aussie;" || true
	@echo "Recreating Cassandra schema..."
	@$(MAKE) migrate
	@echo "Cassandra and Redis reset complete."
