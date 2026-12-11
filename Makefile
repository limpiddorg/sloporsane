.PHONY: help daemon chart up down sos web

help:
	@printf '%s\n' \
		'Available commands:' \
		'  make web up       Build and start the web app with the shared local daemon.' \
		'  make web down     Stop the web app started by Make.' \
		'  make help         List project commands.' \
		'  make daemon up    Start the Docker Compose daemon and show its connection details.' \
		'  make daemon down  Stop Docker Compose without deleting its data.' \
		'  make daemon sos   Open the SOS TUI with the Docker Compose certificate.' \
		'  make daemon web   Start the local web app with trust for the Docker Compose daemon.' \
		'  make chart up     Install the chart in a local kind test cluster.' \
		'  make chart down   Delete the local kind test cluster and its data.' \
		'  make chart sos    Open the SOS TUI with the local chart certificate.' \
		'  make chart web    Start the local web app with trust for the kind chart daemons.'

ifeq ($(words $(filter daemon chart,$(MAKECMDGOALS))),2)
$(error Choose either daemon or chart)
endif

daemon chart:
	@:
ifeq ($(filter up down sos web,$(MAKECMDGOALS)),)
daemon chart: help
endif

ifneq ($(filter chart,$(MAKECMDGOALS)),)
web:
	python3 integrations/web/dev.py up chart

up:
	PATH="$$PATH:$(CURDIR)/build-ai/k8s/bin" bash deployment/k8s/local/up.sh

down:
	PATH="$$PATH:$(CURDIR)/build-ai/k8s/bin" kind delete cluster --name sos-deployment-test --kubeconfig build-ai/k8s/kubeconfig

sos:
	@set -eu; \
	cert="$$PWD/build-ai/k8s/tls.crt"; \
	if [ ! -f "$$cert" ] || [ ! -r "$$cert" ]; then \
		printf 'Cannot read the chart TLS certificate at %s. Run make chart up first.\n' "$$cert" >&2; exit 1; \
	fi; \
	SSL_CERT_FILE="$$cert" exec sos
else ifneq ($(filter daemon,$(MAKECMDGOALS)),)
web:
	python3 integrations/web/dev.py up daemon

up:
	@set -eu; cd dev; \
	mkdir -p "$${SOS_DEV_WORKSPACES:-./workspaces}"; \
	tls_dir="$${SOS_DEV_TLS_DIR:-./.local/tls}"; \
	if [ ! -f "$$tls_dir/cert.pem" ] && [ ! -f "$$tls_dir/key.pem" ] && [ -z "$${SOS_DEV_TLS_DIR:-}" ]; then \
		mkdir -p "$$tls_dir"; \
		(umask 077; openssl req -x509 -newkey rsa:2048 -nodes -days 30 \
			-subj /CN=localhost -addext 'subjectAltName=DNS:localhost' \
			-keyout "$$tls_dir/key.pem" -out "$$tls_dir/cert.pem"); \
	fi; \
	if [ ! -f "$$tls_dir/cert.pem" ] || [ ! -f "$$tls_dir/key.pem" ]; then \
		printf 'Expected cert.pem and key.pem in %s\n' "$$tls_dir" >&2; exit 1; \
	fi; \
	DOCKER_BUILDKIT=1 docker compose build sosd; \
	docker compose run -T --rm --no-deps --entrypoint bash sosd -euo pipefail -c '\
		store="$$HOME/.local/share/sos/daemon-token-digests"; \
		cache="$$HOME/.local/share/sos-dev"; \
		if [ ! -e "$$cache/bearer" ]; then \
			umask 077; \
			mkdir -p "$$cache"; \
			token=$$(openssl rand -hex 32); \
			digest=$$(printf "%s" "$$token" | openssl dgst -sha256 -r | cut -d " " -f 1); \
			printf "%s\n" "$$digest" >> "$$store"; \
			(set -C; printf "%s\n" "$$token" > "$$cache/bearer"); \
		fi'; \
	docker compose up -d --no-build; \
	published=$$(docker compose port sosd 8443); \
	token=$$(docker compose exec -T sosd bash -ec '\
		read -r token < "$$HOME/.local/share/sos-dev/bearer"; \
		printf "%s\n" "$$token"'); \
	printf '\nDaemon URL: wss://%s:%s/sos\nBearer token: %s\n' \
		"$${SOS_DEV_HOST:-localhost}" "$${published##*:}" "$$token"

down:
	cd dev && docker compose down

sos:
	@set -eu; \
	tls_dir="$${SOS_DEV_TLS_DIR:-./.local/tls}"; \
	case "$$tls_dir" in /*) ;; *) tls_dir="$$PWD/dev/$$tls_dir" ;; esac; \
	cert="$$tls_dir/cert.pem"; \
	if [ ! -f "$$cert" ] || [ ! -r "$$cert" ]; then \
		printf 'Cannot read the dev TLS certificate at %s. Run make daemon up first.\n' "$$cert" >&2; exit 1; \
	fi; \
	SSL_CERT_FILE="$$cert" exec sos
else ifneq ($(filter web,$(MAKECMDGOALS)),)
ifeq ($(filter up down,$(MAKECMDGOALS)),)
web: help
else
web:
	@:
endif

up:
	python3 integrations/web/dev.py up local

down:
	python3 integrations/web/dev.py down
else ifneq ($(filter up down sos,$(MAKECMDGOALS)),)
$(error Use make web up/down, make daemon up/down/sos/web or make chart up/down/sos/web)
endif
