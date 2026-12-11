#!/usr/bin/env bash
set -euo pipefail

version=${1:?Pass the release version without its v prefix}
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[A-Za-z0-9.-]+)?$ ]]
root=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
output="$root/build-ai/k8s-release"
mkdir -p "$output"
work=$(mktemp -d "$output/chart.XXXXXX")
trap 'rm -rf "$work"' EXIT
cp -R "$root/deployment/k8s/chart" "$work/chart"

python3 - "$work/chart/values.yaml" "$version" <<'PY'
from pathlib import Path
import sys

path, version = Path(sys.argv[1]), sys.argv[2]
values = path.read_text()
for key, local in [('portal', 'sos-remote-portal:dev'), ('daemon', 'default-sos-remote-image:dev')]:
    old = f'  {key}: {local}\n'
    if values.count(old) != 1:
        raise SystemExit(f'Expected exactly one development default for images.{key}')
    values = values.replace(old, f'  {key}: ghcr.io/limpiddorg/sos-remote-{key}:{version}\n')
values = values.replace('  web: sos-managed-web:dev\n', f'  web: ghcr.io/limpiddorg/sos-web:v{version}\n')
path.write_text(values)
PY
helm lint --strict "$work/chart" -f "$root/deployment/k8s/values.example.yaml"
helm package "$work/chart" --version "$version" --app-version "$version" --destination "$output"
