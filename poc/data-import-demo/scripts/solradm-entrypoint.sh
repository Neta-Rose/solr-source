#!/bin/bash
set -euo pipefail
mkdir -p /root/.config/solradm
cp /seed/settings.yaml /root/.config/solradm/settings.yaml
rm -rf /tmp/solradm-src && cp -r /src/solradm /tmp/solradm-src
pip install --quiet --disable-pip-version-check --root-user-action=ignore "/tmp/solradm-src[parquet]" "duckdb==${DUCKDB_VERSION}"
touch /tmp/ready
echo "solradm ready"
exec sleep infinity
