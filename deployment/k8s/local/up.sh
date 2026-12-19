#!/usr/bin/env bash
set -euo pipefail

root=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
local_files="$root/deployment/k8s/local"
state="$root/build-ai/k8s"
cluster=sos-deployment-test
namespace=sos-deployment
version=${SOS_TEST_RELEASE_VERSION:-}
chart="$root/deployment/k8s/chart"
values=(-f "$local_files/values.yaml")
portal_image=sos-remote-portal:dev
if [ -n "$version" ]; then
    chart=oci://ghcr.io/limpiddorg/charts/sos-remote
    portal_image="ghcr.io/limpiddorg/sos-remote-portal:$version"
    values+=(--version "$version")
else
    values+=(-f "$local_files/images.yaml")
fi

for tool in kind helm kubectl docker python3 openssl curl; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        printf 'Required tool not found: %s. Install it or add it to PATH.\n' "$tool" >&2
        exit 1
    fi
done

umask 077
mkdir -p "$state"
export KUBECONFIG="$state/kubeconfig"

expected_context="kind-$cluster"
current_context=''
if [ -s "$KUBECONFIG" ]; then
    contexts=$(kubectl config get-contexts -o name)
    current_context=$(kubectl config current-context 2>/dev/null || true)
    if [ "$current_context" != "$expected_context" ] && { [ -n "$current_context" ] || [ -n "$contexts" ]; }; then
        printf 'Refusing to use a context other than %s\n' "$expected_context" >&2
        exit 1
    fi
fi

# kind delete can leave a nonempty kubeconfig with no contexts.
clusters=$(kind get clusters)
if ! grep -Fxq "$cluster" <<< "$clusters"; then
    kind create cluster --name "$cluster" --config "$local_files/kind.yaml" --kubeconfig "$KUBECONFIG" --wait 120s
elif [ -z "$current_context" ]; then
    if [ -n "$version" ]; then
        printf 'The published chart smoke test requires a fresh kind cluster.\n' >&2
        exit 1
    fi
    kind export kubeconfig --name "$cluster" --kubeconfig "$KUBECONFIG"
elif [ -n "$version" ]; then
    printf 'The published chart smoke test requires a fresh kind cluster.\n' >&2
    exit 1
fi
if [ "$(kubectl config current-context 2>/dev/null)" != "$expected_context" ]; then
    printf 'Refusing to use a context other than %s\n' "$expected_context" >&2
    exit 1
fi

metrics_api=$(kubectl get apiservice v1beta1.metrics.k8s.io --ignore-not-found -o name)
if [ -z "$metrics_api" ]; then
    # kind's kubelet serving certificates are not signed by the cluster CA.
    helm upgrade --install metrics-server metrics-server \
        --repo https://kubernetes-sigs.github.io/metrics-server/ --version 3.13.0 \
        --namespace kube-system --set 'args[0]=--kubelet-insecure-tls' --wait --timeout 120s
fi

if [ -z "$version" ]; then
    if [ "${SOS_TEST_IMAGES_BUILT:-}" != true ]; then
        docker build -t sos-managed-web:dev -f "$root/integrations/web/Dockerfile" "$root"
        docker build -t "$portal_image" "$root/deployment/k8s/portal"
        docker build -t sos-remote-daemon:dev -f "$root/deployment/k8s/daemon/Dockerfile" "$root"
        # Give the local image-switch fixture its own image ID without changing the daemon binary.
        docker build --label sos.dev.local-image=alternate -t default-sos-remote-image:dev \
            -f "$root/deployment/k8s/daemon/Dockerfile" "$root"
    fi
    kind load docker-image "$portal_image" default-sos-remote-image:dev sos-remote-daemon:dev sos-managed-web:dev --name "$cluster"
    helm lint "$chart" "${values[@]}"
fi

helm upgrade --install traefik traefik --repo https://traefik.github.io/charts --version 37.4.0 \
    --namespace sos-ingress --create-namespace --set service.type=NodePort \
    --set ports.websecure.nodePort=30443 --set ports.websecure.exposedPort=18443 \
    --set ports.websecure.http.tls.enabled=true --wait --timeout 120s

export SOS_TEST_NAMESPACE="$namespace"
python3 "$local_files/configure.py" "$state" "$portal_image"
if ! kubectl get crd virtualmachines.kubevirt.io >/dev/null 2>&1; then
    kubectl apply --server-side -f https://github.com/kubevirt/kubevirt/releases/download/v1.7.2/kubevirt-operator.yaml
fi
kubectl wait --for=condition=Established crd/kubevirts.kubevirt.io --timeout=90s
kubectl -n kubevirt rollout status deployment/virt-operator --timeout=180s
# Only the disposable kind cluster may use software emulation.
kubectl -n kubevirt apply -f - <<'YAML'
apiVersion: kubevirt.io/v1
kind: KubeVirt
metadata:
  name: kubevirt
spec:
  configuration:
    developerConfiguration:
      useEmulation: true
YAML
kubectl -n kubevirt wait --for=condition=Available kubevirt/kubevirt --timeout=300s
arch=$(kubectl get nodes -o jsonpath='{.items[0].status.nodeInfo.architecture}')
python3 "$local_files/seed.py" "$arch"
values+=(--set "kubevirt.architecture=$arch")
kubectl -n "$namespace" delete deployment/test-identity service/test-identity ingress/test-identity \
    secret/test-identity-config secret/sos-test-ca --ignore-not-found
helm upgrade --install sos "$chart" --namespace "$namespace" "${values[@]}" --wait --timeout 180s
if [ -z "$version" ]; then
    kubectl -n "$namespace" rollout restart deployment/sos-sos-portal
    kubectl -n "$namespace" rollout status deployment/sos-sos-portal --timeout=120s
else
    deployed_image=$(kubectl -n "$namespace" get deployment sos-sos-portal -o jsonpath='{.spec.template.spec.containers[0].image}')
    test "$deployed_image" = "$portal_image"
fi

wait_for_ingress() {
    local host=$1 path=$2
    local consecutive=0
    for ((attempt = 0; attempt < 30; attempt++)); do
        if curl --fail --silent --noproxy '*' --cacert "$state/tls.crt" --max-time 3 \
            --resolve "$host:18443:127.0.0.1" "https://$host:18443$path" >/dev/null; then
            # Traefik can still be applying endpoint updates after the rollout.
            consecutive=$((consecutive + 1))
            if [ "$consecutive" -ge 4 ]; then
                return 0
            fi
        else
            consecutive=0
        fi
        sleep 1
    done
    printf 'Ingress did not become ready for %s\n' "$host" >&2
    return 1
}

wait_for_ingress portal.sos.test /api/auth

printf '\nPortal: https://portal.sos.test:18443\nLocal test login: admin / admin\n'
printf 'For browser DNS and certificate setup, see deployment/k8s/README.md.\n'
