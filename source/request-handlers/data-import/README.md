# data-import

A multi-threaded replacement for Solr's DataImportHandler (DIH). It fills a collection from a core
of another collection, or from Parquet files on S3 or local disk. It accepts DIH's commands and
returns DIH's status shape, so `solradm coll reindex` and other DIH callers work unchanged.

Runs on Solr 10 (`build/jars/`) and Solr 9.10+ (`build/jars-solr9/`). Both need `duckdb_jdbc` next
to the plugin jar.

## How it works

```
                  readers                       writers
 Solr core   ──▶  one per hash slice  ──┐                    ┌──▶  cloud client  ──▶  shard leaders
 or Parquet  ──▶  one per file group  ──┴──▶  bounded queue ─┴──▶  (update batches)
```

- **Readers**: each one reads its own part of the source.
  - Solr: a `{!hash}` slice of the unique key, read with cursorMark and `distrib=false`. Nested
    documents come with their children (`[child limit=-1]`).
  - Parquet: a group of files, read through an in-process DuckDB. After a failure, a reader resumes
    the file at the row after its last page.
- **Queue**: holds about `2 × writers` batches, so memory stays flat whatever the source size.
- **Writers**: send update batches through the node's cloud client, which routes each document to
  its shard leader. Before sending, each document loses the fields Solr fills itself (`_version_`,
  `_root_`, `_nest_path_`, …) and the target's copyField destinations.
- **Failures**:
  - Transient errors (5xx, 429, 408, I/O) are retried with exponential backoff.
  - In `strict` mode, a rejected batch is split until each bad document stands alone, and only
    those documents fail.
  - Failed ids are logged at ERROR and listed by `command=failed`.
- **`maxDocs`**: claimed exactly across readers, so it imports exactly that many root documents.

## Setup

Copy the jars into Solr's `lib` directory and register the handler on the target collection:

```xml
<requestHandler name="/dataimport" class="com.example.solr.dataimport.DataImportHandler">
  <lst name="defaults">
    <int name="readers">4</int>
    <int name="writers">4</int>
    <str name="mode">strict</str>
    <arr name="duckdb.init">                                  <!-- only for Parquet on S3 -->
      <str>LOAD httpfs</str>
      <str>SET s3_endpoint='minio:9000'</str>
    </arr>
  </lst>
</requestHandler>
```

With Solr 9's security manager on, the plugin needs a policy grant. DuckDB loads a native library,
and the HTTP client needs `URLPermission`. See `poc/data-import-demo/solr/` for the two files and
the `SOLR_OPTS` that loads them.

## Commands

Every command goes to a core of the target collection. `solradm coll reindex` sends one
`full-import` per source shard and polls `status`.

```
/solr/<core>/dataimport?command=full-import&url=http://solr:8983/solr/products_shard1_replica_n1&fq=category:books
/solr/<core>/dataimport?command=full-import&parquet=s3://reindex/products/{latest}/*/*.parquet&filePartition=0&filePartitions=2
/solr/<core>/dataimport?command=status | abort | failed | resolve
```

| Param | Default | Meaning |
|---|---|---|
| `url` | | Source Solr core. Credentials may be in the URL. |
| `qt`, `q`/`query`, `fq` or `fqs`, `fl`, `sort`, `timeout` | `/select`, `*:*`, none, `*`, unique key, `300` | The same names as DIH's SolrEntityProcessor. |
| `parquet` | | A Parquet glob, used instead of `url`. `{latest}` is replaced by the newest export run that has a `_SUCCESS` file. |
| `where` | | An SQL filter on the Parquet columns; the Parquet counterpart of `fq`. |
| `filePartition`, `filePartitions` | `0`, `1` | This import reads every n-th matching file. |
| `maxDocs` | all | Exact number of root documents to import. |
| `rows`, `batchSize` | `1000`, `1000` | Page size when reading, and documents per update request. |
| `readers`, `writers` | `4`, `4` | Threads per import. |
| `retries` | `5` | Attempts per request after a transient failure. |
| `mode` | `strict` | `strict` splits a rejected batch down to the bad documents. `lenient` fails the whole batch. |
| `clean`, `commit` | `false`, `false` | Delete everything first; hard-commit at the end. |

`status` keeps DIH's `statusMessages` and adds a `progress` block: state, expected, fetched,
written, failed, retries, docs/s. `resolve` returns the glob with `{latest}` replaced, so that
every shard reads the same run.

## Parquet layout

`solradm coll export-parquet` writes this layout, and the handler reads it:

- `<prefix>/<UTC run id>/_bucket=N/data_0.parquet`, with a `_SUCCESS` file written last.
- One row per root document.
- One typed column per field; multi-valued fields are lists.
- Nested children go in one JSON column per child label.

## With solradm

```bash
sa coll export-parquet products --to "s3://reindex/{collection}" --per-shard 1000
sa coll reindex --source products --target products --source-parquet "s3://reindex/{collection}/{latest}/*/*.parquet" --target-context control,version --all --commit
sa coll reindex --source products --target products --source-context prod --target-context control --all --sort "id asc" --commit
```

`--handler` picks the handler path (default `/dataimport`).

## Differences from DIH

- **No `data-config.xml`:** the source is defined entirely by request parameters.
- **Nested documents** are copied with their children. DIH's SolrEntityProcessor turns every child
  into a separate root document.
- **Defaults:** `clean` and `commit` default to `false`, `delta-import` runs a full import, and
  `optimize` is ignored.

## Code

| Package | Holds |
|---|---|
| `dataimport` | `DataImportHandler` (commands, status, one running job per core) and the `Command` enum |
| `job` | `ImportRequest` (validated parameters), `ImportJob` (readers, queue, writers), `ImportProgress`, `Retry` |
| `source` | `DocumentSource` and `SolrSource` |
| `source.parquet` | `ParquetSource`, `DuckDb` (one shared in-process database), `ParquetRows` (row → document), `ExportRuns` (`{latest}`) |
| `target` | `DocumentTarget` and `SolrTarget` |
| `document` | `DocumentConverter` (drops system fields and copyField destinations) |

To add a source such as JDBC, implement `DocumentSource` and add a spec to `ImportRequest`.

## Tests and demo

```bash
./gradlew :data-import:test
```

`poc/data-import-demo` runs prod, control and version Solrs, S3, and solradm in Podman or Docker,
with this handler and the old DIH side by side, plus a diff script.
