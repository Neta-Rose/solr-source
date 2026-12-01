# data-import demo

One prod Solr full of documents, a Parquet export of it made by solradm, and two target Solrs (control, version) filled
by the new multi-threaded handler and by the old single-threaded DIH.

| Service | URL | What |
|---|---|---|
| solr-prod | http://localhost:8981 | source: `products` (flat) and `orders` (nested), 2 shards each |
| solr-control | http://localhost:8982 | target |
| solr-version | http://localhost:8983 | target |
| s3 | http://localhost:8888/buckets/demo/ | SeaweedFS, holds the Parquet exports |
| solradm | `podman compose exec solradm bash` | solradm built from your `solradm` folder, plus the demo scripts |

Every collection has both handlers, and solradm picks one with `--handler`:

| Handler | Implementation |
|---|---|
| `/dataimport` | the new plugin (`source/request-handlers/data-import`) |
| `/dataimport-legacy` | the community DIH 9.7.0 jar with `data-config.xml` (`SolrEntityProcessor`) |

## Start

Needs Podman with a compose provider (Podman Desktop ships docker-compose) and about 6 GB of memory for the Podman machine.
From the `solr-source` root:

```powershell
.\gradlew.bat assemble
cd poc\data-import-demo
podman compose up -d
podman compose logs -f seed
```

Wait for `seed done` (300k products and 100k orders with 360k children; change it with `$env:PRODUCTS` / `$env:ORDERS`
before `up`). Then open the solradm shell, where all the following commands run:

```powershell
podman compose exec solradm bash
```

## 1. Solr → Parquet (the nightly solradm job)

```bash
sa coll export-parquet products orders --to "s3://demo/{collection}" --per-shard 0
```

`--per-shard 0` exports everything, while `--per-shard 5000` takes a stable sample of 5000 roots per shard. Look at the
files at http://localhost:8888/buckets/demo/, or query them:

```bash
python /scripts/peek.py "SELECT * FROM read_parquet('s3://demo/orders/*/*/*.parquet', hive_partitioning=false) LIMIT 5"
```

## 2. Parquet → control and version (new handler)

```bash
sa coll reindex --source products --target products --source-parquet "s3://demo/{collection}/{latest}/*/*.parquet" --target-context control,version --all --commit
sa coll reindex --source orders --target orders --source-parquet "s3://demo/{collection}/{latest}/*/*.parquet" --target-context control,version --all --commit
```

## 3. Diff against prod

```bash
python /scripts/diff.py control version
```

This compares every root document in a target, children included, with the same id in prod. It prints the
differing fields of the first 3 documents that differ.

## 4. Solr → Solr: old DIH vs new handler

```bash
python /scripts/wipe.py control
sa coll reindex --source orders --target orders --source-context prod --target-context control --all --handler /dataimport-legacy --sort "id asc" --commit
python /scripts/diff.py control

python /scripts/wipe.py control
sa coll reindex --source orders --target orders --source-context prod --target-context control --all --handler /dataimport --sort "id asc" --commit
python /scripts/diff.py control
```

`products` works with both handlers. On `orders`, the old DIH writes every child as a separate root, so diff reports
the children as roots that are not in prod, and the orders as missing their `items`.

## Reset

```powershell
podman compose down -v
```
