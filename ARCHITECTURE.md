# Architecture

Why the code is shaped the way it is. Usage lives in [README.md](README.md). The rule throughout:
a number that is wrong but plausible is worse than an error or an explicit warning.

## Build

- **`gradle/build-logic`** is an included build with two convention plugins. `java-conventions`: Java 21
  toolchain, `-Xlint:all -Werror`, Error Prone, Spotless with google-java-format.
  `solr-plugin`: `solr-core` as `compileOnly`, a `test` and an `integrationTest` JVM test suite
  (JUnit 5, AssertJ, jqwik, `test-support`). The root project resolves every plugin's runtime
  variant into `build/jars/` with a `Sync`, so the folder the image copies to `/opt/solr/lib`
  holds exactly the current jars; a stale version would load every plugin twice.
- **Releases** are tag-driven (`vX.Y.Z`); jars are reproducible (no timestamps, fixed order) and
  carry `Implementation-Title`/`Implementation-Version`.
- **No runtime dependencies on Solr or Lucene.** The server provides them; shipping a second copy
  in `/opt/solr/lib` means two versions on one classpath.
- **Versions** are only in `gradle/libs.versions.toml`. google-java-format stays on 1.35.x:
  1.36 and later fail to run under the JDK 21 Gradle daemon. JUnit stays on 5.14.x until jqwik
  supports JUnit Platform 6.

## Testing strategy

| Layer | Where | Tools |
|---|---|---|
| Pure logic, algebra, Lucene `Query`/`Weight` contracts | `src/test` | JUnit 5, AssertJ, jqwik, in-memory Lucene index |
| Behaviour inside Solr | `src/integrationTest` | `EmbeddedSolrExtension` (one core per class) |
| Distributed behaviour | `src/integrationTest` | `SolrCloudExtension` (`MiniSolrCloudCluster` + ZooKeeper, in-process) |
| Deployable config sets | `source/testing/deployment` | every `configs/*` booted with all plugin jars |

- **Properties over examples where a law exists.** Shard merging is associative and commutative,
  with an identity; the wire codec round-trips; the tokenizer never exceeds its limit,
  reconstructs its input, reports exact offsets and matches `WhitespaceTokenizer` within the
  limit; the stream contract holds under Lucene's `ValidatingTokenFilter`, including behind an
  offset-shifting char filter.
- **Oracles over expectations where Solr can answer.** `FacetOracleIT` checks every tagged count
  against a `json.facet` query facet. `DistributedIT` runs the same corpus on one core and on two
  shards and requires the same report. `ObservationalIT` requires byte-identical rankings and
  scores with instrumentation on.
- **Random differential testing.** `RandomQueryIT` generates 200 seeded nested boolean queries
  (should/must/filter/must_not, nesting, boosts, ranges, phrases) under random scoring options and
  checks every clause against a search for "result set ∩ clause ∩ every enclosing bool".
  `RequestFeaturesIT` runs a matrix of request features and requires each to be exact or
  declined.
- **Bytecode where behaviour cannot tell.** `ScorerHotPathTest` reads the compiled hot methods
  with ASM and fails on any monitor, `java.util.concurrent` call, allocation or `invokedynamic`.
- Fixtures start once per owning class: JUnit fires class callbacks for `@Nested` classes too,
  and they must share the running instance.
- Every bug fixed here has a test that fails on the old code, and the `scorerSupplier`,
  `count`, `isCacheable` and batch-scoring traps below were checked the same way, by
  reintroducing them and watching a test fail.
- **Performance is measured, not asserted** (JMH, 200k documents, 10-clause disjunction, on the
  development container). `ClauseStatsBenchmark`, Lucene only: untapped 7.9 ms, stats off 7.5,
  `count` 7.6, `score` 8.3, all within noise. `SolrRequestBenchmark`, whole requests, one run:
  relevance sort 13.0 ms off / 10.2 on (noise); `num desc` 17.4 off / 20.4 on.
- `ExecutionPlanIT` pins which requests are counted inside the main search; a slower but still
  correct plan would otherwise pass every other test.

## clause-stats

### Flow

```
prepare()            parse params; RequestSupport declines post-filtered requests;
                     relevance sort: add the ScoreEveryMatch post filter, instrument the main search
                     any other sort: leave the main search untouched and uninstrumented
TapQuery.createWeight -> TapWeight -> TapScorerSupplier -> ScoringTapScorer / CountingTapScorer
                     each clause gets its own ClauseAccumulator; one LeafAccumulator per segment
process()            no complete pass yet (field sort, cache hit): StatsPass scores query ∩ filters
                     snapshot -> ShardStats (raw sums)
                     shard request: ShardStatsCodec.encode;  single node: ClauseStatsReport.render
coordinator          handleResponses: ClauseStatsMerger.accept per shard (GET_TOP_IDS only)
                     finishStage(GET_FIELDS): reduce(ShardStats::merge) -> ClauseStatsReport.render
```

### Invariants

- **Observational.** The tap delegates every scoring member unchanged; it never changes matches,
  ranking or scores.
- **Zero cost when off.** `TapQuery.createWeight` returns the inner `Weight` instance itself when
  no request asked for stats or the tag is not selected. Tests assert identity, not equality.
- **Immutable queries.** `Query` objects are cached and shared across requests, so `TapQuery` holds
  no state; accumulators are found through `SolrRequestInfo` at `createWeight` time.
- **Lock-free hot path.** Each scored document costs a compare and a few adds on plain fields
  of a `LeafAccumulator`, owned by one scoring thread. Accumulators are only read after scoring
  finishes.
- **Batch scoring stays batched.** Lucene 10 scores disjunctions through
  `Scorer.nextDocsAndScores`. `TapScorer` delegates the batch to the inner scorer and records the
  buffer afterwards; inheriting the default would fall back to a virtual `score()` per document,
  which measured 1.8x slower.
- **Counting happens at `score()`, never at `iterator()`.** That counts documents in the result
  set that the clause contributed to. Counting at the iterator would include documents a
  conjunction rejected, and would depend on the parent's skipping strategy.
- **One accumulator per clause.** `lastDoc` dedupes repeated `score()` calls for one document by
  one scorer. Shared across clauses with the same tag, it silently merged or dropped documents
  depending on whether Lucene ran doc-at-a-time or the windowed `BooleanScorer`. A tag's totals
  are the sum over its clauses, independent of execution strategy.
- **First scoring pass only.** A clause (by `TapQuery` equality) is instrumented by the first
  scoring weight created for it in the request. Grouping's second pass, the score-filling pass of
  a sorted page, `expand`, explain and highlighting all create later weights and get the plain
  inner weight, so nothing is counted twice. Non-scoring weights are recorded, and a
  `tag_in_non_scoring_context` warning is emitted only for clauses never scored at all.
- **Every match scored exactly once, by the cheapest plan.** Taps observe a clause only when it
  is scored, so every match must be scored. A relevance-sorted search does that anyway:
  `ScoreEveryMatch`, a pass-through post filter, makes it exhaustive, computes each score once
  for the collectors behind it and counts `matchedDocs`. A field-sorted search does not, and
  forcing scores into it was measured at 3.7x its cost (Solr's own `field, score` sort is as
  slow): Lucene's field collectors and scoring work against each other. So the main search runs
  untouched and uninstrumented, and `StatsPass` then scores query ∩ filters once with a
  collector that only counts, at the cost of a plain scoring pass. The same pass serves
  `queryResultCache` hits, which never execute the query. Nothing else is forced: no
  `GET_SCORES` (Solr's page re-scoring) and no `needDocSet` bitset.
- **Exact or declined.** A post filter such as `{!collapse}` reshapes the result set after
  scoring, so such requests report no tags and `unsupported_request:post_filter`.
- **Raw sums on the wire, derivation once.** Shards send `docCount`, `scoreSum`, `scoreSumSq`,
  `scoreMax`, `matchedDocs`, `exact`. Shares, means, stddev and rollup are computed
  only in `ClauseStatsReport`, for single-node and distributed requests alike: percentages do not
  compose across shards. The discriminator is `isShard`, not `rb.isDistributed()`; the latter is
  true on the coordinator and false on shards.
- **No sampling.** An earlier `clauseStats.sample` option skipped bookkeeping for a fraction of
  documents. The inner clause is scored either way, so it could not save time: it measured 60%
  slower than exact counting, and approximate. It was removed; Solr ignores the parameter.

### Hazards and how each is handled

| Hazard | Handling |
|---|---|
| Block-max WAND skips scoring non-competitive documents | `exact=true`: the `ScoreEveryMatch` collector makes collection exhaustive; `createWeight` throws 500 if a pruning `ScoreMode` still arrives; `setMinCompetitiveScore`/`setTopLevelScoringClause` are swallowed. `exact=false`: no collector, hints pass through, `counts_are_lower_bounds`. |
| Later passes in one request (grouping, page score filling, `expand`, explain) | Only the first scoring pass is instrumented. |
| Field sorts score only competitive documents | The main search is left alone; `StatsPass` scores every match once afterwards. |
| Post filters (`{!collapse}`) | `unsupported_request:post_filter`, no tags. |
| `fq`, `filter`, `must_not` clauses are never scored | Untapped, `tag_in_non_scoring_context:<tag>`. |
| `timeAllowed` or another limit cut the search short | `partial_results`. |
| A shard sends a malformed payload | Unknown collect modes decode as count-only; non-statistics payloads are ignored. |
| `queryResultCache` hit: the query never runs | `StatsPass` runs instead, so cached results get exact statistics. With `exact=false` the tags stay empty with `no_clauses_instrumented_possible_cache_hit`, never fabricated zeros. |
| Per-shard IDF makes scores incomparable | Score fields dropped and warned unless the coordinator's `statsCache` is non-local. Read from `PluginInfo`, since Solr exposes no configured instance. |
| Duplicate shard response | 500; a doubled count is never merged. |
| `GET_FIELDS` responses | Only `PURPOSE_GET_TOP_IDS` executes the query; nothing else is merged. |

### Lucene 10 API traps (verified with `javap` against lucene-core 10.3.2)

- `Weight.scorer` and `Weight.bulkScorer` are `final` and built on `scorerSupplier`, which is the
  only entry point to wrap.
- `FilterWeight.scorerSupplier` delegates to the inner weight. Inheriting it hands Lucene the
  untapped scorer, so `TapWeight` must override it (`FacetOracleIT` fails without it).
- `FilterWeight.count` and `isCacheable` delegate too. `TapWeight` returns `-1` and `false`, so
  neither a cheap count nor a cached `DocIdSet` can stand in for scoring (`TapWeightTest`).
- `ScorerSupplier.bulkScorer()` must stay inherited: the default builds on `get()`, while delegating
  would return a bulk scorer over the untapped inner scorer.
- `FilterScorer` does not delegate `getMaxScore`, `advanceShallow` (default `MAX_VALUE`),
  `smoothingScore` (default `0`) or `getChildren` (default empty). `TapScorer` delegates all four.
- `Scorer.nextDocsAndScores` (new in Lucene 10) must be implemented, by delegating and then
  recording the buffer. Delegating alone would bypass the tap; inheriting the default keeps the
  tap but loses batch scoring.
- `TapQuery.rewrite` compares with `==` on purpose; identity is Lucene's "stable" signal.
- `ResponseBuilder.stage` is private in Solr 10 (`getStage()`); `rb.getNumberDocumentsFound()`
  reads only the merged distributed list, so `matchedDocs` comes from `rb.getResults()`.

### Known limitations

- No sole-match statistic ("documents matched only by this clause"). The bulk `BooleanScorer`
  visits clauses window by window, so a streaming counter cannot know a document's other clauses.
  It would need per-segment bitsets.
- Requests using post filters such as `{!collapse}` are declined rather than counted.

## weak-not-query-parser

A translator to stock span queries; no custom `Query`, `Weight` or `Scorer`.

- `SpanNotQuery(include, exclude, pre, post)` measures `pre`/`post` from the include span: `pre`
  removes include occurrences after an exclusion, `post` those before it. The parser exposes
  `before`/`after` relative to the exclusion and passes them as `pre = after`, `post = before`.
  `WeakNotQParserIT` pins both directions at their exact boundaries.
- Lucene 10's `QueryBuilder` has no span helper, so `SpanPhraseBuilder` walks the analyzer:
  tokens at one position become a `SpanOrQuery`, gaps become `SpanNearQuery` gap clauses, words
  are chained in order with the requested slop.
- Each word is analyzed alone, so the positions a word consumed without producing a token
  (stopwords) are read from `TokenStream.end()`, which carries the increment of filtered tokens,
  and become gaps. A word that the tokenizer drops entirely, like `-`, consumes no position.
- The parser rewrites its query against the request's searcher. That expands wildcards once and
  runs Lucene's clause-count check while a `SyntaxError` (400) can still be returned; otherwise
  an over-broad pattern failed later as an internal error.
- Wildcard words are recognized before analysis, because a tokenizer would split or drop `?`.
  They are normalized like Solr's own wildcard terms (`TextField.analyzeMultiTerm`, otherwise
  `Analyzer.normalize`).

## whitespace-hybrid-tokenizer

- The reading loop is adapted from Lucene's `CharTokenizer` (hence the ASF header). An oversized
  run reads one code point of lookahead, to tell a run of exactly `maxTokenLen` from a longer one.
  It then emits the prefix and replays the remainder from a small carry buffer, so memory stays
  bounded by `maxTokenLen`.
- A soft cut needs a delimiter at index ≥ 1. A remainder starts with the delimiter it was cut at,
  so allowing index 0 would cut nothing and loop.
- The factory is `final` with a fixed delimiter rule (not letter or digit); a subclass hook would
  let `this` escape from the constructor.

## Deployment

- `ci/Dockerfile` layers the jars, a console + rolling-file `log4j2.xml` for the server, a
  console-only `log4j2-console.xml` for the CLI (which has no log directory), and `solr.xml`.
- `compose/docker-compose.yaml`: ZooKeeper ensemble, `solr1`, optional `solr2`/`solr3` (`multi`)
  and a coordinator node (`coordinator`). Solr 10 node roles take `overseer:disallowed`, not
  `off`, which aborts startup.
- `configs/conf1` sets `ExactStatsCache`, which `clause-stats` needs for cross-shard scores.
- The compose stack is for development: ZooKeeper runs with open ACLs and Solr without TLS or
  authentication.
