#!/bin/bash
set -euo pipefail
ZK=zookeeper:2181

until solr zk ls / -z "$ZK" >/dev/null 2>&1; do sleep 1; done
for cluster in prod control version; do
  solr zk mkroot "/$cluster" -z "$ZK" >/dev/null 2>&1 || true
  for config in products orders; do
    solr zk upconfig -n "$config" -d "/configs/$config" -z "$ZK/$cluster"
  done
done
echo "configs uploaded"
