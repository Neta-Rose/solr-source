# Architecture

Why the code is shaped the way it is. Usage lives in [README.md](README.md). The rule throughout:
a number that is wrong but plausible is worse than an error or an explicit warning.

## Build

- **`build-logic`** is an included build with two convention plugins. `java-conventions`: Java 21
  toolchain, `-Xlint:all -Werror`, Error Prone, Spotless with google-java-format.
  `solr-plugin`: `solr-core` as `compileOnly`, a `test` and an `integrationTest` JVM test suite
  (JUnit 5, AssertJ, jqwik, `test-support`), and `assemble` copying the jar plus its runtime
  classpath flat into `build/jars/`, which the image copies to `/opt/solr/lib`.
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
| Deployable config sets | `deployment-tests` | every `configs/*` booted with all plugin jars |

- **Properties over examples where a law exists.** Shard merging is associative and commutative,
  with an identity; the wire codec round-trips; the tokenizer never exceeds its limit,
  reconstructs its input, reports exact offsets and matches `WhitespaceTokenizer` within the
  limit; sampling is pure and monotone.
- **Oracles over expectations where Solr can answer.** `FacetOracleIT` checks every tagged count
  against a `json.facet` query facet. `DistributedIT` runs the same corpus on one core and on two
  shards and requires the same report. `ObservationalIT` requires byte-identical rankings and
  scores with instrumentation on.
- **Bytecode where behaviour cannot tell.** `ScorerHotPathTest` reads the compiled hot methods
  with ASM and fails on any monitor, `java.util.concurrent` call, allocation or `invokedynamic`.
- Fixtures start once per owning class: JUnit fires class callbacks for `@Nested` classes too,
  and they must share the running instance.
- Every clause-stats bug fixed here has a test that fails on the old code, and the
  `scorerSupplier`, `count` and `isCacheable` traps below were checked the same way, by
  reintroducing them and watching a test fail.

## clause-stats

### Flow

```
prepare()            parse params; install ClauseStatsContext on the request;
                     force GET_SCORES and exhaustive collection (needDocSet) unless a pure field sort
TapQuery.createWeight -> TapWeight -> TapScorerSupplier -> ScoringTapScorer / CountingTapScorer
                     each clause gets its own ClauseAccumulator; one LeafAccumulator per segment
process()            snapshot -> ShardStats (raw sums)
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
- **Lock-free hot path.** `score()` does a compare, a sampling check and a few adds on plain
  fields of a `LeafAccumulator`, owned by one scoring thread. Accumulators are only read after
  scoring finishes.
- **Counting happens at `score()`, never at `iterator()`.** That counts documents in the result
  set that the clause contributed to. Counting at the iterator would include documents a
  conjunction rejected, and would depend on the parent's skipping strategy.
- **One accumulator per clause.** `lastDoc` dedupes repeated `score()` calls for one document by
  one scorer. Shared across clauses with the same tag, it silently merged or dropped documents
  depending on whether Lucene ran doc-at-a-time or the windowed `BooleanScorer`. A tag's totals
  are now the sum over its clauses, independent of execution strategy.
- **Raw sums on the wire, derivation once.** Shards send `docCount`, `scoreSum`, `scoreSumSq`,
  `scoreMax`, `matchedDocs`, `exact`. Shares, means, stddev, extrapolation and rollup are computed
  only in `ClauseStatsReport`, for single-node and distributed requests alike: percentages do not
  compose across shards. The discriminator is `isShard`, not `rb.isDistributed()`; the latter is
  true on the coordinator and false on shards.
- **Sampling** is a pure function of the global doc id (golden-ratio premix + MurmurHash3
  `fmix32`, bucketed out of 10,000). Every clause samples the same documents, so relative shares
  stay comparable. The truncated mix is measurably biased below 5% (3.6% error at 1%). Sums and
  `docCount` are scaled by the quantized `10000 / threshold`; `docShare` uses the extrapolated
  count over the true `matchedDocs`; `scoreMax` and `matchedDocs` are never scaled; mean, stddev
  and `scoreShare` are ratios of sampled values and need no scaling.

### Hazards and how each is handled

| Hazard | Handling |
|---|---|
| Block-max WAND skips scoring non-competitive documents | `exact=true`: `prepare` forces exhaustive collection; `createWeight` throws 500 if a pruning `ScoreMode` still arrives; `setMinCompetitiveScore`/`setTopLevelScoringClause` are swallowed. `exact=false`: hints pass through, `counts_are_lower_bounds`. |
| Pure field sort: Solr collects without scores, then scores the returned page in a second pass | The context is created with scoring unobservable; every tap declines and warns, rather than counting the page twice or reporting only the page. |
| `fq` / `filter()` clauses are never scored | Untapped, `tag_in_non_scoring_context:<tag>`. |
| `queryResultCache` hit: the query never runs | Empty `tags` plus `no_clauses_instrumented_possible_cache_hit`, never fabricated zeros. |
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
- `Scorer.nextDocsAndScores` must stay inherited: the default calls `this.score()` virtually.
- `TapQuery.rewrite` compares with `==` on purpose; identity is Lucene's "stable" signal.
- `ResponseBuilder.stage` is private in Solr 10 (`getStage()`); `rb.getNumberDocumentsFound()`
  reads only the merged distributed list, so `matchedDocs` comes from `rb.getResults()`.

### Known limitations

- No sole-match statistic ("documents matched only by this clause"). The bulk `BooleanScorer`
  visits clauses window by window, so a streaming counter cannot know a document's other clauses.
  It would need per-segment bitsets.
- Anything that executes the query a second time within one request (a custom component that
  re-runs `q`) adds to the same request's accumulators.

## named-highlighting

### Prior art

Elasticsearch and OpenSearch report which named queries matched a hit (`matched_queries`, with
`include_named_queries_score`). They do it by re-running every named query against each hit, and
they never connect names to highlights. Vespa, Meilisearch, Typesense, Algolia and Tantivy attribute
highlights to query terms at most. Lucene has the parts: `NamedMatches.wrapQuery` names a clause's
`Matches`, and the `Matches` tree keeps those names. This module uses them and re-runs nothing.

### Flow

```
{!named}             without hl=true&hl.named=true: the inner query itself
                     snippets mode: NamedMatches.wrapQuery(name, inner)
                     names mode:    the inner query, recorded in the request's NamedClauses
NamedHighlightComponent.getHighlighter   hl.method=unified -> NamedUnifiedSolrHighlighter
NamedUnifiedSolrHighlighter              hl.named=false: UnifiedSolrHighlighter, untouched
  highlightFieldsAsObjects(MatchesRecordingQuery(query))
  per field, per document  NamedFieldHighlighter.highlightFieldForDoc
    super                  stock pass; the query's Weight.matches records the root Matches
    groupByName            NamedMatches nodes of that tree, by name
    per name               OfMatchesIteratorWithSubs over the name's subtree -> passages -> format
  encode                   per document: fields, plus a namedHighlighting entry
NamedHighlightComponent  process (non-shard) / finishStage(GET_FIELDS): lift namedHighlighting
                         out of every document into its own section

names mode           NamedHighlightComponent.process skips the highlighter entirely
  MatchedNames         per clause: one COMPLETE_NO_SCORES weight; per segment holding returned
                       docs: one scorer, advanced through them in doc id order (two-phase aware)
  shard                the doc -> names list goes out as `highlighting`, merged by the stock code
  client-facing node   renamed to namedHighlighting
```

### Invariants

- **Search is untouched.** Without `hl=true&hl.named=true` the parser returns the inner query
  object, so there is no wrapper at all. In a distributed request that includes the shards'
  `GET_TOP_IDS` phase, which runs with `hl=false`. With names on, Lucene's wrapper is a
  `FilterWeight` that only overrides `matches`: scorer suppliers, `count` and `isCacheable` are
  the inner weight's. `namingNeverChangesMatchesOrScores` pins ids and scores.
- **`highlighting` is the stock section, byte for byte.** Named snippets ride inside each document's
  summary under `namedHighlighting`, so shards and `HighlightComponent`'s own merge carry them
  without new code. The node that answers the client lifts them out. That is `process` when not
  `isShard`, and `finishStage(GET_FIELDS)` on the coordinator. Only a `NamedList` value is lifted,
  so a field that happens to be called `namedHighlighting` is safe. `DistributedIT` compares both
  sections against a single core.
- **One stock pass, then one passage pass per name.** Stored values, analysis (`MemoryIndex`) and
  `Weight.matches` happen once per document and field. A name costs a walk of its own match
  positions plus passage building over content that is already loaded.
- **Names mode never touches the searched query.** Names are kept beside it in `NamedClauses`, so
  the search runs exactly the unnamed query. Its semantics are Elasticsearch's: each clause on its
  own, names in `fq` and `hl.q` included.
- **Fail loudly.** Snippets mode needs `WEIGHT_MATCHES`. If Solr's flags turn it off for a
  field, or the method isn't unified, the request is a 400. It never answers with a silently
  empty `namedHighlighting`.

### Why each piece exists

| Piece | Reason |
|---|---|
| `MatchesRecordingQuery` + `LastMatches` | `FieldOffsetStrategy.createOffsetsEnumsWeightMatcher` builds the root `Matches`, flattens it into an `OffsetsEnum` and drops it. Wrapping the highlight query records the root at the moment Lucene computes it, for every offset source (postings, term vectors, analysis), without copying Lucene's per-strategy reader setup. The wrapper exists only inside one highlighter instance, which is single-threaded, with the query cache off. |
| `NamedFieldHighlighter` | `FieldHighlighter.highlightOffsetsEnums` is the passage algorithm; per name it gets an `OffsetsEnum` over the name's subtree, built as Lucene builds the root's, and the field's own scorer, formatter and break iterator. |
| `CompactPassageScorer` | Lucene's `PassageScorer.score` allocates a `BytesRefHash`, a 32 KB block, for every candidate passage. That was 65% of the bytes of a named request. This scorer finds distinct terms with a reusable open-addressing table and sums them in the same first-occurrence order, so its floats are bit-identical (`CompactPassageScorerTest`, 1000 random passages). It is used only for an exact `PassageScorer`, since a subclass might override `score`. |
| `MatchedNames` | The first version of names mode read names off `Weight.matches` per returned document. That opens a postings enum with offsets for every term and every document: +925 KB and +0.9 ms per request. One scorer per clause and segment, advanced in doc id order, needs only doc ids and costs names times segments, whatever the number of hits. |
| `MemoizingBreakIterator` | Sentence break iteration was 77% of the CPU of the per-name passes: every name re-runs `preceding`/`following` around the same sentences, and a rule-based iterator rescans text on each call. It is injected under `LengthGoalBreakIterator` through `parseBreakIterator`. It remembers consecutive boundary pairs, so later lookups are a binary search. |

### Traps

- `NamedMatches.NamedQuery` is private and opaque to `WeightedSpanTermExtractor` (`hl.method=original`)
  and `FieldQuery` (`fastVector`): they would silently highlight nothing under a name. That is why
  names exist only when this highlighter asks for them.
- `NamedMatches.getMatches(field)` delegates, and `MatchesIterator.getQuery()` is the leaf query, so
  the name is visible only at the `Matches` level. Hence the recording of the root, not of offsets.
- `MatchesUtils.fromSubMatches` streams and filters even a single element; one-clause names skip it.
- The JDK's `RuleBasedBreakIterator` answers `following(end)`, `preceding(begin)` and
  `preceding(end)` according to its internal position, against the `BreakIterator` contract.
  `MemoizingBreakIterator` answers those itself, per contract, and asks its base only
  `following(x < end)` followed by `previous()`, which are position-independent.
  `LengthGoalBreakIterator` (any `hl.fragsize > 1`) never passes those edge offsets, so its breaks
  are unchanged. With `hl.fragsize <= 1` the highlighter calls the base directly, and a one-character
  match at the very end of a value gets the contract's answer where the JDK's could differ.
  `MemoizingBreakIteratorTest` checks the contract against an oracle built from the base's boundary
  set, and checks both length-goal iterators against the unwrapped base.
- `starts[pairAround(x)]` reads the array reference before `pairAround` may grow it; the property
  test caught that.

### Cost

One core, 3,000 documents, `rows=20`, `hl.fl=title,content` (postings and analysis offsets),
`hl.snippets=2`, four named clauses; per request, after warm-up:

| Request | Time | Heap allocated |
|---|---|---|
| search only, `hl=false` | 0.9–1.0 ms | 330 KB |
| same, with `hl.named=true` | 1.0 ms | 336 KB |
| stock unified highlighting | 4.7 ms | 5.7 MB |
| `hl.named=true` (snippets) | 6.0 ms | 5.8 MB |
| `hl.named=true&hl.named.mode=names` | 1.1 ms | 450 KB |
| without this module: one extra `hl.q` request per name | 18.2 ms | 19.8 MB |

### Known limitations

- Named snippets are only for the unified highlighter in weight-matches mode. That is where
  Lucene keeps a `Matches` tree. Names mode works with any highlighter.
- A clause whose query does not implement `Weight.matches` has no positions to highlight, named or
  not. Function queries and joins are examples.
- `freq` is 1 for every match in weight-matches mode, as in Lucene, so passages score by distinct
  terms and position.

## weak-not-query-parser

A translator to stock span queries; no custom `Query`, `Weight` or `Scorer`.

- `SpanNotQuery(include, exclude, pre, post)` measures `pre`/`post` from the include span: `pre`
  removes include occurrences after an exclusion, `post` those before it. The parser exposes
  `before`/`after` relative to the exclusion and passes them as `pre = after`, `post = before`.
  `WeakNotQParserIT` pins both directions at their exact boundaries.
- Lucene 10's `QueryBuilder` has no span helper, so `SpanPhraseBuilder` walks the analyzer:
  tokens at one position become a `SpanOrQuery`, gaps become `SpanNearQuery` gap clauses, words
  are chained in order with the requested slop.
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

- `docker/Dockerfile` layers the jars, a console + rolling-file `log4j2.xml` for the server, a
  console-only `log4j2-console.xml` for the CLI (which has no log directory), and `solr.xml`.
- `compose/docker-compose.yaml`: ZooKeeper ensemble, `solr1`, optional `solr2`/`solr3` (`multi`)
  and a coordinator node (`coordinator`). Solr 10 node roles take `overseer:disallowed`, not
  `off`, which aborts startup.
- `configs/conf1` sets `ExactStatsCache`, which `clause-stats` needs for cross-shard scores.
