# Shortcuts for the usual tasks; each one is a plain Gradle, Docker or npm command underneath.

.PHONY: help build test image demo demo-down e2e helm-check dev clean

help:
	@echo "make build      build the libraries and the service jar (with the UI in it)"
	@echo "make test       run every Java test"
	@echo "make image      build the container image camunda-eval:local"
	@echo "make demo       start the dev + prod demo (docker compose); UIs on :7080 and :7081"
	@echo "make demo-down  stop the demo (its data stays; 'docker compose down -v' removes it)"
	@echo "make e2e        the end-to-end check on a fresh stack beside the demo"
	@echo "make helm-check lint the Kubernetes chart and render it for every tier in helm/values"
	@echo "make dev        the service on :7070 and the UI with hot reload on :5173"
	@echo "make clean      remove build output"

build:
	./gradlew build -x test

test:
	./gradlew test -x installFrontend -x buildFrontend

image:
	docker build -t camunda-eval:local .

demo:
	docker compose up -d --build

demo-down:
	docker compose down

e2e:
	e2e/run.sh

# A setting the chart refuses (a prod author, a missing broker list...) fails the render here.
helm-check:
	@for f in helm/values/*.yaml; do \
	  helm lint --strict --quiet helm/camunda-eval -f $$f && \
	  helm template camunda-eval helm/camunda-eval -f $$f > /dev/null && \
	  echo "ok  $$f" || exit 1; \
	done

# Ctrl+C stops both.
dev:
	@trap 'kill 0' INT TERM; \
	./gradlew :backend:bootRun -x installFrontend -x buildFrontend & \
	(cd frontend && { [ -d node_modules ] || npm ci --no-audit --no-fund; } && npx vite) & \
	wait

clean:
	./gradlew clean
	rm -rf frontend/node_modules e2e/node_modules e2e/out
