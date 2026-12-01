#!/usr/bin/env bash
set -euo pipefail

root=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
local_files="$root/deployment/k8s/local"
state="$root/build-ai/k8s"
cluster=sos-deployment-test
namespace=sos-deployment

for tool in kind helm kubectl docker python3 openssl htpasswd curl; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        printf 'Required tool not found: %s. Install it or add it to PATH.\n' "$tool" >&2
        exit 1
    fi
done

umask 077
mkdir -p "$state"
export KUBECONFIG="$state/kubeconfig"

if [ ! -s "$KUBECONFIG" ]; then
    kind create cluster --name "$cluster" --config "$local_files/kind.yaml" --kubeconfig "$KUBECONFIG" --wait 120s
fi
if [ "$(kubectl config current-context)" != "kind-$cluster" ]; then
    printf 'Refusing to use a context other than kind-%s\n' "$cluster" >&2
    exit 1
fi

docker build -t sos-remote-portal:dev "$root/deployment/k8s/portal"
docker build -t sos-remote-daemon:dev -f "$root/deployment/k8s/daemon/Dockerfile" "$root"
kind load docker-image sos-remote-portal:dev sos-remote-daemon:dev --name "$cluster"

helm upgrade --install traefik traefik --repo https://traefik.github.io/charts --version 37.4.0 \
    --namespace sos-ingress --create-namespace --set service.type=NodePort \
    --set ports.websecure.nodePort=30443 --set ports.websecure.exposedPort=18443 \
    --set ports.websecure.http.tls.enabled=true --wait --timeout 120s

export SOS_TEST_NAMESPACE="$namespace"
python3 "$local_files/configure.py" "$state"
kubectl -n "$namespace" apply -f "$local_files/identity.yaml"
kubectl -n "$namespace" rollout restart deployment/test-identity
kubectl -n "$namespace" rollout status deployment/test-identity --timeout=120s
helm lint "$root/deployment/k8s/chart" -f "$local_files/values.yaml"
helm upgrade --install sos "$root/deployment/k8s/chart" --namespace "$namespace" \
    -f "$local_files/values.yaml" --wait --timeout 120s
kubectl -n "$namespace" rollout restart deployment/sos-sos-portal
kubectl -n "$namespace" rollout status deployment/sos-sos-portal --timeout=120s

wait_for_ingress() {
    local host=$1 path=$2
    for ((attempt = 0; attempt < 30; attempt++)); do
        if curl --fail --silent --noproxy '*' --cacert "$state/tls.crt" --max-time 3 \
            --resolve "$host:18443:127.0.0.1" "https://$host:18443$path" >/dev/null; then
            return 0
        fi
        sleep 1
    done
    printf 'Ingress did not become ready for %s\n' "$host" >&2
    return 1
}

wait_for_ingress id.sos.test /.well-known/openid-configuration
wait_for_ingress portal.sos.test /login

printf '\nPortal: https://portal.sos.test:18443\nLocal test login: admin / admin\n'
printf 'For browser DNS and certificate setup, see deployment/k8s/README.md.\n'
