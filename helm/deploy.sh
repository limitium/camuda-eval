#!/usr/bin/env bash
# Install or upgrade camunda-eval for one tier: the chart's defaults, then helm/values/<env>.yaml.
#
#   helm/deploy.sh <env> [helm flags...]
#   helm/deploy.sh dev
#   helm/deploy.sh prod --kube-context prod-cluster --dry-run=server
#   helm/deploy.sh dev -f secrets/dev.yaml        # more values on top, e.g. secret.values
#
# NAMESPACE and RELEASE default to camunda-eval.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ $# -lt 1 ]; then
  echo "usage: helm/deploy.sh <env> [helm flags...]   env: $(cd "$here/values" && ls | sed 's/\.yaml$//' | tr '\n' ' ')" >&2
  exit 2
fi
env="$1"
shift
values="$here/values/$env.yaml"
[ -f "$values" ] || { echo "no values for '$env': $values" >&2; exit 1; }

exec helm upgrade --install "${RELEASE:-camunda-eval}" "$here/camunda-eval" \
  --namespace "${NAMESPACE:-camunda-eval}" --create-namespace \
  -f "$values" --wait --timeout 10m "$@"
