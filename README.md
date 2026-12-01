# Solr plugins

Custom plugins for Apache Solr 10.0 (Lucene 10.3), built with Gradle on Java 21, plus a Docker
Compose SolrCloud for running them. Design decisions and invariants live in
[ARCHITECTURE.md](ARCHITECTURE.md).

| Module | Kind | Registered as |
|---|---|---|
| [`clause-stats`](source/search-components/clause-stats) | query parser + search component | `{!tap}`, `clauseStats` |
| [`weak-not-query-parser`](source/query-parsers/weak-not-query-parser) | query parser | `{!weakNot}` |
| [`whitespace-hybrid-tokenizer`](source/tokenizers/whitespace-hybrid-tokenizer) | tokenizer | `whitespaceHybrid` |
| [`reindex`](source/request-handlers/reindex) | request handler | `/reindex` |
| [`data-import`](source/request-handlers/data-import) | request handler | `/dataimport` |

## Quick start

```sh
./gradlew build     # compile, Error Prone, formatting check, unit + integration tests
make dev            # build jars, build image, start ZooKeeper x3 + Solr, upload configs/
open http://localhost:8983/solr
make down           # stop (make clean also drops volumes and build output)
```

| Command | What it does |
|---|---|
| `./gradlew test` | Unit tests (JUnit 5, AssertJ, jqwik properties). Seconds. |
| `./gradlew integrationTest` | Embedded Solr core and in-process 2-shard SolrCloud tests. |
| `./gradlew :deployment-tests:test` | Boots every config set under `configs/` against the built jars. |
| `./gradlew spotlessApply` | Formats Java with google-java-format. `check` fails on drift. |
| `./gradlew assemble` | Plugin jars (and any runtime dependencies) into `build/jars/`, nothing else; Solr 9 builds into `build/jars-solr9/`. |
| `./gradlew :clause-stats:jmh` | JMH benchmark of tap overhead; report in `build/results/jmh/`. |
| `make configs CONFIGSETS="conf1"` | Re-upload config sets to ZooKeeper without restarting. |

The compose stack is a development environment (open ZooKeeper ACLs, no TLS or auth); production
clusters take the jars from a release.

### Releasing

The version lives in `gradle.properties`. Pushing a tag `vX.Y.Z` builds and tests that commit and
publishes `build/jars/*.jar` with a `SHA256SUMS` file as a GitHub Release. Jars are reproducible:
the same commit always yields byte-identical jars. Dependabot proposes dependency and action
updates weekly.

Compose profiles: `docker compose -f compose/docker-compose.yaml --profile multi up -d` adds
`solr2`/`solr3`, `--profile coordinator` adds a coordinator-only node on port 8986.

## Repository layout

```
source/<kind>/<module>/       one Gradle project per plugin (auto-discovered)
  src/main/                   plugin code; META-INF/services for analysis SPI names
  src/test/                   unit tests, no Solr core
  src/integrationTest/        tests against a real Solr; resources hold the test config set
  src/jmh/                    benchmarks, where a module has them
source/testing/support/       JUnit 5 fixtures: EmbeddedSolr(Extension), SolrCloudExtension
source/testing/deployment/    loads every configs/* config set with all plugins
gradle/build-logic/           convention plugins: java-conventions, solr-plugin, solr-benchmarks
gradle/libs.versions.toml     every dependency version
configs/                      config sets uploaded to ZooKeeper by `make configs`
ci/, compose/                 image and local SolrCloud
```

### Adding a plugin

1. Create `source/<kind>/<name>/build.gradle.kts` containing `plugins { id("solr-plugin") }`.
   The project is discovered automatically and named after its directory.
2. Put code under `com.example.solr.<name>`. Solr and Lucene are `compileOnly`: they are provided
   by the server, so never add them (or anything Solr already ships) as `implementation`.
3. Unit tests go in `src/test`, Solr-backed tests in `src/integrationTest` using
   `EmbeddedSolrExtension.withConfigSet("<dir under src/integrationTest/resources>")` or
   `SolrCloudExtension.withConfigSet(..., shards)`.
4. Wire it into a config set under `configs/` if it should be deployed; `deployment-tests` then
   proves that config set loads.

## `clause-stats`: per-clause attribution

Reports, per tagged clause of a query, how many result documents it contributed to and its score
aggregates. Purely observational: results, ranking and scores are identical with it on.

```xml
<queryParser name="tap" class="com.example.solr.clausestats.TapQParserPlugin"/>
<searchComponent name="clauseStats" class="com.example.solr.clausestats.ClauseStatsComponent"/>
<requestHandler name="/select" class="solr.SearchHandler">
  <arr name="last-components"><str>clauseStats</str></arr>
</requestHandler>
<!-- needed for score fields across shards; counts work without it -->
<statsCache class="org.apache.solr.search.stats.ExactStatsCache"/>
```

```
q={!bool cache=false should=$c1 should=$c2 should=$c3}
c1={!tap tag=content.phrase v=$p1}            p1=content:"alpha beta"
c2={!tap tag=content.terms collect=count v=$p2} p2=content:(alpha OR beta OR gamma)
c3={!tap tag=recency v=$p3}                   p3=num:[0 TO 10]
clauseStats=true
clauseStats.tags=content.**,recency
```

The JSON Query DSL works too: `{"tap": {"tag": "content.phrase", "query": "..."}}`.

**`{!tap}` local params:** `tag` (required, `[A-Za-z0-9_.-]{1,128}`, dots form a hierarchy),
`v` (inner query), `defType` (inner parser, default `lucene`), `collect` (`count`|`score`,
overrides the request default). A missing or malformed tag is a 400, whether or not stats are on.

**Request params:**

| Param | Default | Meaning |
|---|---|---|
| `clauseStats` | `false` | Master switch. Off, every `{!tap}` returns the inner weight itself: zero cost. |
| `clauseStats.collect` | `score` | `count`, or `score` (count + sum, sum of squares, max). |
| `clauseStats.tags` | `*` | CSV of `tag` (exact), `group.*` (children only), `group.**` (group and children), `*`. |
| `clauseStats.exact` | `true` | Forces exhaustive scoring so counts are exact; `false` allows pruning (lower bounds). |
| `clauseStats.rollup` | `true` | Include the dotted-prefix `rollup` section. |

**Response** (`clauseStats` section):

```json
{
  "totals": {"matchedDocs": 30, "scoreSum": 12.4, "shards": 1, "exact": true},
  "tags": {
    "content.phrase": {"collected": "score", "basis": "score", "docCount": 15, "docShare": 0.5,
                       "scoreSum": 9.1, "scoreShare": 0.73, "scoreMax": 0.7, "scoreMean": 0.61, "scoreStddev": 0.04},
    "content.terms":  {"collected": "count", "basis": "score", "docCount": 30, "docShare": 1.0}
  },
  "rollup": {"content": {"docCountSum": 45, "scoreSum": 9.1}},
  "warnings": []
}
```

- `docCount`: documents in the result set whose score this clause contributed to. Distinct
  clauses sharing a tag are summed; an identical clause repeated in one query counts once.
  `docShare = docCount / matchedDocs`, and shares can sum to more than 1 because a document can
  match several clauses.
- Score fields appear only when `collected` is `score`. A tag reports `count` if any clause or
  shard behind it collected counts only.
- `rollup.<group>` sums every tag equal to or below `group`. `docCountSum` adds per-clause
  counts; it is not a distinct-document count.
- `warnings` are stable codes:

| Code | Meaning |
|---|---|
| `counts_are_lower_bounds` | Some shard ran with `exact=false`. |
| `partial_results` | Some shard hit `timeAllowed` or another limit; counts cover only what was searched. |
| `unsupported_request:post_filter` | A post filter such as `{!collapse}` reshapes the result set after scoring, so counts would describe documents that are not in the results; none are reported. |
| `scores_not_comparable_across_shards` | Several shards without a global `statsCache`; all score fields dropped. |
| `no_clauses_instrumented_possible_cache_hit` | No tags despite matches. Only with `exact=false`, where a `queryResultCache` hit leaves nothing to observe. |
| `tag_in_non_scoring_context:<tag>` | The clause is never scored: it sits in an `fq`, `filter` or `must_not`. |

Any sort (relevance or fields), grouping, `cursorMark`, highlighting, `debugQuery`, `expand`,
`multiThreaded`, `timeAllowed` and cached results are supported. Cost: a relevance-sorted search
already scores every match, so stats are counted inside it for free. For any other sort, or a
result served from cache, the search itself is left untouched and one extra pass scores the
matches (no sorting, no document loading): about +17% on a field-sorted request in the
benchmark below.

## `data-import`: multi-threaded DIH replacement

Fills a collection from a core of another collection, or from Parquet files on S3 or local disk,
with parallel readers and writers. It accepts DIH's commands and returns DIH's status shape, so
`solradm coll reindex` works unchanged. Setup, parameters and design are in
[its README](source/request-handlers/data-import/README.md); a local demo is in
[`poc/data-import-demo`](poc/data-import-demo).

## `reindex`: Solr-to-Solr reindexing

Copies, re-indexes or repairs a SolrCloud collection from another collection, in the same cluster
or another one, on Solr 9.10+ and 10, and between the two. It is built on stock Solr: replication,
cursorMark paging, the target's own router and optimistic concurrency.

| Mode | Use it to | How |
|---|---|---|
| `mirror` | Fill an empty collection that has the source's schema and shard layout | Each target leader copies its source shard's index files (`fetchindex`), then its replicas recover from it. Nothing is re-analyzed. Runs as `reprocess` when the layouts differ. |
| `reprocess` | Fill an empty collection through the target's analysis and update chain | Every source shard is read from a pinned snapshot with cursorMark and written through the target's router. One worker per source shard, spread over the target nodes. |
| `repair` | Fix a window of a live collection from a good copy while both keep indexing | Compares the window document by document and rewrites only documents missing or older on the target. Each write is conditional, so a concurrent target write always wins. |

**Setup.** Deploy the jar to both clusters (`build/jars-solr9/` for Solr 9) and register the
handler as `/reindex` in the config set of every collection involved:

```xml
<requestHandler name="/reindex" class="com.example.solr.reindex.ReindexHandler">
  <lst name="sources">
    <lst name="prod-a">
      <str name="zkHost">zk1:2181,zk2:2181/solr</str>
      <str name="user">reindexer</str>                         <!-- optional BasicAuth -->
      <str name="password">${reindex.prodA.password}</str>
    </lst>
  </lst>
  <bool name="allowAdHocSources">false</bool>                  <!-- allow source.zkHost=... -->
</requestHandler>
```

For `mirror`, the target nodes must trust the source nodes' URLs:
`-Dsolr.security.allow.urls=http://solr-a1:8983,http://solr-a2:8983` on Solr 10, `allowUrls` in
`solr.xml` on Solr 9.

**Use.** Every command goes to the target collection:

```
/solr/<target>/reindex?command=start&mode=mirror&source=prod-a
/solr/<target>/reindex?command=start&mode=reprocess&source=prod-a&source.collection=old&update.chain=v2&rebuildReplicas=true
/solr/<target>/reindex?command=start&mode=repair&source=prod-a&fq=ts:[X TO Y]&compare.newer=field(updated_at)&compare.ignore=indexed_at
/solr/<target>/reindex?command=status
/solr/<target>/reindex?command=abort
/solr/<target>/reindex?command=start&resume=true
```

| Param | Default | Meaning |
|---|---|---|
| `mode` | `reprocess` | `mirror`, `reprocess` or `repair`. |
| `source` | this cluster | A source named in the handler config. |
| `source.zkHost` | | An ad hoc source cluster, when `allowAdHocSources` is on. |
| `source.collection` | the target's name | |
| `q`, `fq` | `*:*` | Scope. For `repair` it is applied on both sides. |
| `update.chain` | the default chain | Target update chain for written documents. |
| `rebuildReplicas` | `false` | `reprocess`: removes the target followers for the load and adds them back, so each document is analyzed once, on its leader, instead of once per replica. |
| `compare.newer` | | `repair`: function queries compared in order, e.g. `field(seq_l)` then `ms(updated_at)`; the higher side wins. Without it, any difference makes the source win. |
| `compare.ignore` | | `repair`: fields left out of the comparison, such as fields each cluster computes itself. |
| `dryRun` | `false` | `repair`: count, write nothing. |
| `batchSize` | `1000` | Documents per page. |
| `writers` | `4` | Concurrent update batches per worker. |
| `allowLossy` | `false` | Copy even when source fields are neither stored nor docValues; those fields are lost. |
| `resume` | `false` | Continue the last failed, aborted or lost job from its saved cursors. |

`status` returns the job record: state (`RUNNING`, `SUCCEEDED`, `FAILED`, `ABORTED`, or `LOST` when
its node died), per-shard progress and cursors, and totals (`read`, `written`; for `repair` also
`missing`, `differing`, `targetNewer`, `identical`).

**Guarantees.**
- Reads see one point in time: each source shard is read from a pinned searcher, kept while in use.
- `reprocess` verifies that the target holds exactly the source scope, and every job ends only
  when each target replica matches its leader.
- `repair` never overwrites a newer write: missing documents are written only if still absent
  (`_version_=-1`), differing ones only if unchanged since read (`_version_` as read).
- One job per collection. Status, abort and resume work from any node; job state lives in
  ZooKeeper, and workers stop on their own if their coordinator dies.
- `start`, `abort` and the node-to-node commands need collection-admin rights; `status` needs read.

**Performance.** 1M documents, two 2-node clusters (4 shards x 2 replicas each side) on one
4-core, 16 GB machine, warm caches; wall-clock until every target replica has caught up:

| Job | Time | Alternative |
|---|---|---|
| `mirror` | 13-17 s | `BACKUP` + `RESTORE` 21 s, same cluster only |
| `reprocess` | 164 s | hand-written parallel cursorMark copy 173 s; `REINDEXCOLLECTION` 945 s |
| `reprocess&rebuildReplicas=true` | 87 s | |
| `repair` of a 10% window with 2,000 damaged documents | 8 s, wrote exactly 2,000 | a full `reprocess` 164 s |

**Limits.**
- `mirror` needs an idle, empty target: writes made during the fetch are lost. A scoped mirror
  copies the shards, then deletes what is out of scope.
- `reprocess` needs an empty target; use `repair` for a live one.
- Nothing is deleted from the target because the source lacks it.
- Nested documents need `_nest_path_` in the schema.

## `weak-not-query-parser`: per-occurrence NOT

`content:iron AND NOT content:"iron man"` drops any document containing "iron man" anywhere.
`{!weakNot}` only drops occurrences: a document matches while at least one "iron" lies outside
every excluded phrase.

```
q={!weakNot f=content not="iron man" not="white iron" before=1 after=0 slop=0}iron
```

| Local param | Meaning |
|---|---|
| `f` | Field; defaults to `df`. |
| `v` / trailing text | Include term or phrase. |
| `not` | Excluded phrase, repeatable. Words may use `*` and `?` wildcards (`not="iron m?n"`). |
| `before`, `after` | Also drop include occurrences up to N positions before/after an exclusion. |
| `slop` | Phrase slop for the include text and every exclusion. |

Text is analyzed with the field's query analyzer, and words it removes (stopwords) keep their
position, as in Solr's phrase queries: `not="man of steel"` matches "man of steel", not "man
steel". If the include text analyzes to nothing, the query matches nothing. Unknown fields,
negative distances and wildcards expanding past `maxBooleanClauses` are 400s.

## `whitespace-hybrid-tokenizer`

`WhitespaceTokenizer` with a bounded token length. A run longer than `maxTokenLen` is cut, and the
remainder is tokenized again. With `softInterrupt` the cut falls on the last non-alphanumeric
code point, which starts the remainder (`https://host.com/a/b/c` | `/end`).

```xml
<tokenizer name="whitespaceHybrid" rule="java" maxTokenLen="255" softInterrupt="true"/>
```

`rule` is `java` (`Character.isWhitespace`) or `unicode` (White_Space property). Within the limit
the output, offsets included, is identical to `WhitespaceTokenizer`.
