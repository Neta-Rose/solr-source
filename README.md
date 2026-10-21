# Solr plugins

Custom plugins for Apache Solr 10.0 (Lucene 10.3), built with Gradle on Java 21, plus a Docker
Compose SolrCloud for running them. Design decisions and invariants live in
[ARCHITECTURE.md](ARCHITECTURE.md).

| Module | Kind | Registered as |
|---|---|---|
| [`clause-stats`](source/search-components/clause-stats) | query parser + search component | `{!tap}`, `clauseStats` |
| [`named-highlighting`](source/search-components/named-highlighting) | query parser + search component | `{!named}`, `highlight` |
| [`weak-not-query-parser`](source/query-parsers/weak-not-query-parser) | query parser | `{!weakNot}` |
| [`whitespace-hybrid-tokenizer`](source/tokenizers/whitespace-hybrid-tokenizer) | tokenizer | `whitespaceHybrid` |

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
| `./gradlew assemble` | Plugin jars (and any runtime dependencies) into `build/jars/`. |
| `make configs CONFIGSETS="conf1"` | Re-upload config sets to ZooKeeper without restarting. |

Compose profiles: `docker compose -f compose/docker-compose.yaml --profile multi up -d` adds
`solr2`/`solr3`, `--profile coordinator` adds a coordinator-only node on port 8986.

## Repository layout

```
source/<kind>/<module>/       one Gradle project per plugin (auto-discovered)
  src/main/                   plugin code; META-INF/services for analysis SPI names
  src/test/                   unit tests, no Solr core
  src/integrationTest/        tests against a real Solr; resources hold the test config set
test-support/                 JUnit 5 fixtures: EmbeddedSolr(Extension), SolrCloudExtension
deployment-tests/             loads every configs/* config set with all plugins
build-logic/                  convention plugins: java-conventions, solr-plugin
gradle/libs.versions.toml     every dependency version
configs/                      config sets uploaded to ZooKeeper by `make configs`
docker/, compose/             image and local SolrCloud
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
| `clauseStats.sample` | `1.0` | Fraction of documents tapped, in (0, 1] at 0.0001 resolution. Same documents for every clause. |
| `clauseStats.exact` | `true` | Forces exhaustive scoring so counts are exact; `false` allows pruning (lower bounds). |
| `clauseStats.rollup` | `true` | Include the dotted-prefix `rollup` section. |

**Response** (`clauseStats` section):

```json
{
  "totals": {"matchedDocs": 30, "scoreSum": 12.4, "shards": 1, "exact": true, "sampleRate": 1.0, "sampled": false},
  "tags": {
    "content.phrase": {"collected": "score", "basis": "score", "docCount": 15, "docShare": 0.5,
                       "scoreSum": 9.1, "scoreShare": 0.73, "scoreMax": 0.7, "scoreMean": 0.61, "scoreStddev": 0.04},
    "content.terms":  {"collected": "count", "basis": "score", "docCount": 30, "docShare": 1.0}
  },
  "rollup": {"content": {"docCountSum": 45, "scoreSum": 9.1}},
  "warnings": []
}
```

- `docCount`: documents in the result set whose score this clause contributed to. Clauses sharing
  a tag are summed. Extrapolated when sampling. `docShare = docCount / matchedDocs`, and shares
  can sum to more than 1 because a document can match several clauses.
- Score fields appear only when `collected` is `score`. A tag reports `count` if any clause or
  shard behind it collected counts only. `scoreMax` is never extrapolated.
- `rollup.<group>` sums every tag equal to or below `group`. `docCountSum` adds per-clause
  counts; it is not a distinct-document count.
- `warnings` are stable codes:

| Code | Meaning |
|---|---|
| `counts_are_lower_bounds` | Some shard ran with `exact=false`. |
| `scores_not_comparable_across_shards` | Several shards without a global `statsCache`; all score fields dropped. |
| `no_clauses_instrumented_possible_cache_hit` | No tags despite matches, usually a `queryResultCache` hit (use `cache=false`). |
| `tag_in_non_scoring_context:<tag>` | The tag is never scored: in an `fq`/`filter()`, or under a pure field sort. |

## `named-highlighting`: highlights per named query

Name any clause, and get its highlights on their own, next to the usual `highlighting` section.
One highlighting pass serves both: the stored value, its analysis and the query's matches are
computed once per document and field, and each name only re-walks its own match positions.

```xml
<queryParser name="named" class="com.example.solr.namedhighlighting.NamedQParserPlugin"/>
<!-- replaces the stock component of the same name; every other hl.* behaviour is unchanged -->
<searchComponent name="highlight" class="com.example.solr.namedhighlighting.NamedHighlightComponent"/>
```

```
q={!bool should=$brand should=$color}
brand={!named name=brand}title:nike content:nike
color={!named name=color v=$colorQ}           colorQ=content:red
hl=true&hl.fl=title,content&hl.named=true
```

The JSON Query DSL works too: `{"named": {"name": "brand", "query": "title:nike"}}`.

**`{!named}` local params:** `name` (required, non-blank), `v` (inner query), `defType` (inner
parser, default `lucene`). Unless the request has `hl=true&hl.named=true`, `{!named}` parses to the
inner query itself, so naming clauses costs nothing elsewhere and every other highlighter sees
exactly the query it would without names.

**Request params:**

| Param | Default | Meaning |
|---|---|---|
| `hl.named` | `false` | Turns named highlighting on (with `hl=true`). |
| `hl.named.mode` | `snippets` | `snippets`: each name's snippets, next to the stock `highlighting`. `names`: only which names match each document; no text is read and `highlighting` is not computed. |

In `snippets` mode every `hl.*` param of the unified highlighter applies to the named snippets as it
does to the regular ones.

**Response:** `highlighting` is exactly what the stock component returns. `namedHighlighting` holds,
per document, per name, per field, that name's snippets:

```json
"namedHighlighting": {
  "1": {
    "brand": {"title": ["<em>Nike</em> Air Max"], "content": ["Red running shoes by <em>Nike</em>."]},
    "color": {"content": ["<em>Red</em> running shoes by Nike."]}
  }
}
```

- A name appears where it has at least one passage, and a document where any name does.
- Clauses sharing a name highlight together. A name nested inside another also highlights in its
  parent. `MUST_NOT` clauses never highlight.
- Names follow `hl.requireFieldMatch`: when it is `false` (the default) a name's terms highlight in
  every `hl.fl` field, as the regular snippets do.
- `snippets` mode needs `hl.method=unified` with weight matches (`hl.weightMatches`,
  `hl.usePhraseHighlighter`, `hl.highlightMultiTerm`, all on by default); otherwise it is a 400.

**`names` mode** answers only "which named clauses match this document", the way Elasticsearch's
`matched_queries` does, at about the cost of the search alone:

```json
"namedHighlighting": {"1": ["brand", "color"], "2": ["color"], "3": ["brand"]}
```

- A name is reported when one of its clauses, evaluated on its own, matches the document. That
  includes names in `fq` and `hl.q`, and clauses without positions: ranges, string fields,
  functions, `*:*`.
- Names are sorted. A document that matches no name is absent.
- The searched query is exactly the unnamed one, and it works with any `hl.method`.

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

Text is analyzed with the field's query analyzer. If the include text analyzes to nothing, the
query matches nothing; unknown fields and negative distances are 400s.

## `whitespace-hybrid-tokenizer`

`WhitespaceTokenizer` with a bounded token length. A run longer than `maxTokenLen` is cut, and the
remainder is tokenized again. With `softInterrupt` the cut falls on the last non-alphanumeric
code point, which starts the remainder (`https://host.com/a/b/c` | `/end`).

```xml
<tokenizer name="whitespaceHybrid" rule="java" maxTokenLen="255" softInterrupt="true"/>
```

`rule` is `java` (`Character.isWhitespace`) or `unicode` (White_Space property). Within the limit
the output, offsets included, is identical to `WhitespaceTokenizer`.
