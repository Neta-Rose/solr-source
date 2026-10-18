# clause-stats

A Solr search component that reports per-clause attribution statistics for a boolean query:
how many documents each tagged clause contributed to, and (optionally) that clause's score sum,
mean, max and standard deviation. Built for query generators that assemble large boolean queries
from named building blocks (e.g. a relevance system combining `content.phrase`, `content.terms`,
`recency`, `boost.category`, ...) and need to know, per request, which of those blocks actually
mattered.

It is strictly observational: instrumenting a query never changes what it matches, how it ranks,
or what it scores. See `ClauseStatsInvariantTest`.

## How it works

1. Wrap any clause you want measured with the `{!tap}` query parser, giving it a `tag`.
2. Combine tagged and untagged clauses in an ordinary boolean query, e.g. via `{!bool}` or edismax
   `bq`/`bf`.
3. Turn the feature on with `clauseStats=true` on the request. A `clauseStats` section is added to
   the response with one entry per tag.

```
q={!bool cache=false should=$c1 should=$c2 should=$c3}
c1={!tap tag=content.phrase v=$p1}
p1=content:"alpha beta"
c2={!tap tag=content.terms collect=count v=$p2}
p2=content:(alpha OR beta OR gamma)
c3={!tap tag=recency v=$p3}
p3=num:[0 TO 10]
rows=10
clauseStats=true
clauseStats.tags=content.**,recency
```

produces a response shaped like:

```json
{
  "clauseStats": {
    "totals": {
      "matchedDocs": 842,
      "scoreSum": 611.4,
      "shards": 1,
      "exact": true,
      "sampleRate": 1.0,
      "sampled": false
    },
    "tags": {
      "content.phrase": {
        "collected": "score",
        "basis": "score",
        "docCount": 190,
        "docShare": 0.225654,
        "scoreSum": 340.1,
        "scoreShare": 0.556264,
        "scoreMax": 4.8,
        "scoreMean": 1.790,
        "scoreStddev": 0.62
      },
      "content.terms": {
        "collected": "count",
        "basis": "score",
        "docCount": 305,
        "docShare": 0.362233
      },
      "recency": {
        "collected": "score",
        "basis": "score",
        "docCount": 420,
        "docShare": 0.498812,
        "scoreSum": 271.3,
        "scoreShare": 0.443736,
        "scoreMax": 1.0,
        "scoreMean": 0.646,
        "scoreStddev": 0.11
      }
    },
    "rollup": {
      "content": {
        "docCountSum": 495,
        "scoreSum": 340.1
      }
    },
    "warnings": []
  }
}
```

(Values above are illustrative, not reproduced from a real run.) This is exactly the shape
asserted by `TapQParserTest#testReadmeWorkedExample` -- if you change the response format, update
that test and this example together.

## Registering the component

```xml
<queryParser name="tap" class="com.example.solr.clausestats.TapQParserPlugin"/>
<searchComponent name="clauseStats" class="com.example.solr.clausestats.ClauseStatsComponent"/>

<requestHandler name="/select" class="solr.SearchHandler">
  <arr name="last-components">
    <str>clauseStats</str>
  </arr>
</requestHandler>
```

No other configuration is needed. Every other knob is a request parameter, not a `solrconfig.xml`
setting -- deliberately, since the tag set and clause structure come from whatever generates the
query and would otherwise drift out of sync with a static config file.

## The `{!tap}` query parser

```
{!tap tag=content.phrase v=$p1}
{!tap tag=content.terms collect=count v=$p2}
```

| Local param | Required | Meaning |
|---|---|---|
| `tag` | yes | Attribution label. `[A-Za-z0-9_.\-]{1,128}`. Dots denote hierarchy (`content.phrase`) and drive the rollup (below). A missing or malformed tag is a 400 -- there is no silent default, because a typo that produced no stats, or merged two clauses under one label, is worse than a rejected request. |
| `v` | yes | The wrapped query, standard local-param convention; usually a `$ref`. |
| `defType` | no | Parser for `v`. Default `lucene`. |
| `collect` | no | Per-clause override of `clauseStats.collect` (`count` or `score`). |

Clauses that share a tag aggregate into one accumulator. If they disagree about `collect`, the tag
is reported as `count`: reporting a partial score sum as if it covered the whole tag would be
exactly the kind of plausible-but-wrong number this component exists to avoid.

## Request parameters

| Parameter | Default | Meaning |
|---|---|---|
| `clauseStats` | `false` | Master switch. When absent, every `{!tap}` clause is an identity pass-through -- see "Cost when disabled" below. |
| `clauseStats.collect` | `score` | Request-wide default: `count` (doc count only) or `score` (doc count plus score sum, sum of squares, and max). |
| `clauseStats.tags` | `*` (all) | Comma-separated pattern list restricting which tags are instrumented. See "Tag patterns". |
| `clauseStats.sample` | `1.0` | Fraction of matched documents to tap, in `(0, 1]`. See "Sampling". |
| `clauseStats.exact` | `true` | Whether counts must be exact. See "Exactness and pruning". |
| `clauseStats.rollup` | `true` | Whether to include the dotted-tag `rollup` section. |

### Tag patterns

`clauseStats.tags` is a comma-separated list matched against the full dotted tag:

| Form | Example | Matches |
|---|---|---|
| exact | `recency` | only `recency` |
| prefix | `content.*` | `content.phrase`, `content.terms`, ... but **not** bare `content` |
| subtree | `content.**` | `content` **and** everything beneath it |
| all | `*` | everything (the default) |

`content.*` selects the children of a group without the group's own aggregate clause;
`content.**` selects the group and its children together. A bare `*` anywhere in the list
subsumes the rest of it.

### Sampling

`clauseStats.sample=0.1` taps roughly 10% of matched documents instead of all of them, trading
accuracy for per-document cost. The selected subset is a deterministic function of the Lucene
global document id alone (an integer avalanche mix, MurmurHash3's `fmix32` finalizer) -- no salt,
no RNG, no thread-local state. That is what makes the *relative* shares meaningful: every clause
in the request samples the identical set of documents, so if two clauses sampled different
subsets, their shares would differ by sampling noise indistinguishable from signal.

Sums are extrapolated back up by `1/rate` when the response is built. `matchedDocs` and `scoreMax`
are never extrapolated -- `matchedDocs` is the true result-set size, not a sampled quantity, and
scaling an observed maximum is meaningless.

### Exactness and pruning

Boolean query execution can use a *pruning* score mode (block-max WAND), where a whole clause can
be skipped for documents that cannot reach the top-k -- those documents still match, but the
clause's `score()` is never called for them, so a naive tap would under-count by an amount that
correlates with clause boost and looks like a genuine finding rather than a bug.

With `clauseStats.exact=true` (the default), the component prevents this two ways:

1. `ClauseStatsComponent.prepare` calls `rb.setNeedDocSet(true)`, which forces exhaustive
   collection.
2. `TapQuery.createWeight` independently throws a 500 if a pruning score mode reaches it anyway.

One mechanism makes it right; the other guarantees it is never silently wrong. With
`clauseStats.exact=false`, pruning is allowed, execution stays as fast as an uninstrumented query,
and the response carries `totals.exact=false` plus the `counts_are_lower_bounds` warning.

### Non-scoring contexts

A `{!tap}` clause used inside an `fq`, or as a `filter()` clause, is never scored -- `score()` is
simply not called for it. The component does not fall back to counting via `iterator()`: tapping
`score()` counts documents in the *result set* that this clause contributed to, while tapping
`iterator()` would count documents the clause's iterator was merely positioned on, which under a
conjunction includes documents the overall query rejected and varies with the parent's skipping
strategy. Those are different numbers, and reporting the second under the first one's name is
exactly the failure mode this component exists to prevent. Instead the clause is left untapped and
the response carries a `tag_in_non_scoring_context:<tag>` warning.

Similarly, at `rows=0` under a query that otherwise wouldn't need scores, the component asks Solr
for scores explicitly (`GET_SCORES`) so exact counts are still available -- except under a **pure
field sort** (no relevance component), where Solr instead collects without scores and makes a
*second* pass to fill in the score of each returned document. Forcing scores there would make every
returned document enter `score()` twice and be double-counted (measured: `content:beta`'s true
count of 667 came back as 677 at `rows=10`, 1334 at `rows=1000`). The component declines to force
scores in that shape; the clause takes the non-scoring path above instead.

### Cost when disabled

With `clauseStats` absent, `TapQuery.createWeight` returns the *inner `Weight` instance itself* --
not a wrapping no-op -- so an untagged or disabled query pays nothing beyond one `null`/param check
per clause. `TapQueryTest` asserts this with `assertSame`, not `assertEquals`, because an
equal-but-wrapping weight would still cost a virtual call per document of every query in the
process.

When enabled, the per-document hot path (`ScoringTapScorer`/`CountingTapScorer#score()`) is a
`compare` plus a few field writes: no lock, no atomic, no allocation. `ScorerHotPathTest` enforces
this against the *compiled bytecode* with ASM, because a `synchronized` block or a `LongAdder`
added later would not fail any behavioural test -- it would just quietly cost more than the design
it replaced.

## Response fields

`totals`:

| Field | Meaning |
|---|---|
| `matchedDocs` | Size of the result set (denominator for every `docShare`). Never extrapolated. |
| `scoreSum` | Sum of every tag's `scoreSum`. Omitted when scores are dropped (see below). |
| `shards` | Number of shard responses merged (1 for a single-node request). |
| `exact` | Whether every contributing shard collected exhaustively. |
| `sampleRate`, `sampled` | The requested sample rate, and whether sampling was actually in effect. |

Per tag, under `tags.<tag>`:

| Field | Meaning |
|---|---|
| `collected` | `count` or `score` -- what this tag actually accumulated. |
| `basis` | Always `"score"` today: documents were counted at `score()` time. Reserved so a future iterator-based mode is distinguishable without a breaking response change. |
| `docCount` | Documents this tag contributed to (extrapolated if sampled). |
| `docShare` | `docCount / totals.matchedDocs`. Sums across tags can exceed 1.0 -- a document can match several clauses. |
| `scoreSum`, `scoreShare`, `scoreMax`, `scoreMean`, `scoreStddev` | Only present when `collected=score`. `scoreMax` is never extrapolated. |

`rollup.<prefix>` (present when `clauseStats.rollup=true` and at least one dotted tag exists):
sums every tag whose name is `prefix` or starts with `prefix.`. `docCountSum` is deliberately not
named `docCount` -- it is a sum of per-clause counts, not a distinct-document count, since a
document matching both `content.phrase` and `content.terms` contributes to `content` twice.

`warnings`: a list of stable codes, never prose --

| Code | Meaning |
|---|---|
| `counts_are_lower_bounds` | A contributing shard ran with `exact=false`; counts may be low. |
| `scores_not_comparable_across_shards` | More than one shard contributed without a global `statsCache`; all score fields are dropped (see "Distributed behavior"). |
| `no_clauses_instrumented_possible_cache_hit` | Zero tags reported despite a non-empty result set, and no other warning explains why. Usually a `queryResultCache` hit -- see below. |
| `tag_in_non_scoring_context:<tag>` | That tag was used somewhere `score()` is never called (an `fq`, a `filter()`). |

### The `queryResultCache` hazard

Solr's `queryResultCache` sits above Lucene's own caching, so `Weight.isCacheable=false` cannot
prevent a hit there: on a cached repeat, the query never executes at all, and the accumulator is
legitimately empty. The component reports that honestly (`no_clauses_instrumented_possible_cache_hit`
plus an empty `tags` map) rather than fabricating a set of zeros, which would be indistinguishable
from "every clause genuinely matched nothing".

## Distributed behavior

Each shard emits **raw sums only** -- `matchedDocs`, `exact`, and per-tag `docCount`/`scoreSum`/
`scoreSumSq`/`scoreMax` -- via `ClauseStatsComponent.process`. All derivation (shares, the dotted
rollup, mean, stddev, sample extrapolation) happens exactly once, in `ClauseStatsMerger`, on the
coordinator. Percentages do not compose across shards: averaging or summing per-shard percentages
gives a wrong answer that still *looks* like a percentage. The single-node path
(`ClauseStatsMerger.single`) routes through the same merge code with one synthetic shard, so both
paths produce byte-identical response shapes.

Two hazards this design exists to prevent:

- **Cross-shard score comparability.** Without a collection-wide (non-local) `statsCache`,
  different shards compute IDF locally and their scores are on different, incomparable scales.
  Summing them would still produce a number, just a meaningless one. `ClauseStatsComponent`
  detects this from the configured `statsCache` plugin declaration
  (`hasGlobalStats`) and, when it applies, `ClauseStatsMerger` drops every score-derived field and
  emits `scores_not_comparable_across_shards`. `docCount` is always additive and always survives.
- **Duplicate shard responses.** `ClauseStatsMerger.accept` throws a 500 if the same shard is
  merged twice, rather than silently doubling every count -- a doubled number that still looks
  plausible is worse than a failed request.

## Known limitations

- **No sole-match attribution.** There is no "documents matched only by this clause" statistic.
  For large disjunctions Lucene uses the bulk `BooleanScorer`, which iterates clause-by-clause
  across ~2048-document windows rather than document-by-document, so the assumption an O(1)
  streaming sole-match counter needs -- "all clauses for document D are visited consecutively" --
  does not hold. Sole-match would need per-segment resident arrays instead; not implemented here.
- **`exact=true` is incompatible with a pruning score mode reaching the query anyway.** This
  should not happen in the default configuration (`prepare()` forces exhaustive collection), but if
  it does, the request fails loudly (500) rather than returning silently low counts.
- **Cross-shard score aggregates need a global `statsCache`.** Without one, a multi-shard response
  drops every score field; per-tag `docCount` is unaffected.

## Testing philosophy

- `ClauseStatsFacetOracleTest` is the primary correctness gate: for every tagged clause, `docCount`
  must exactly equal the count from an equivalent `json.facet` query facet over the same base
  query. That one comparison catches the pruning hazard, the bulk `BooleanScorer` path, a
  `ScorerSupplier`/`bulkScorer` delegation mistake, and `Weight.count()`/`isCacheable()` letting the
  scorer never be constructed -- all of which are otherwise silent.
- `ClauseStatsInvariantTest` asserts the plugin is strictly observational: with instrumentation on,
  the result list and every score must be byte-identical to the uninstrumented run.
- `ScorerHotPathTest` disassembles the compiled `score()` method with ASM and fails if it contains
  a monitor, an atomic call, or (depending on the check) an allocation -- a regression that no
  behavioural test would catch.
- `ClauseStatsMergerTest` exercises the entire merge/derivation table against hand-built
  `NamedList` inputs, with no running core.
- `TapQParserTest` and `TapQueryTest` cover request parsing and the `Query`/`Weight` contract,
  including the zero-cost identity pass-through.

## Lucene 10 API notes

The scorer-wrapping design (`TapWeight`, `TapScorerSupplier`, `TapScorerBase`) depends on exactly
which `Weight`/`Scorer`/`ScorerSupplier` members are `final`, which are delegated by
`FilterWeight`/`FilterScorer`, and which silently return a wrong-but-plausible default if left
unimplemented. These were confirmed against the actual classes on the compile classpath
(`lucene-core-10.3.2.jar` via `solr-core:10.0.0`) with `javap`, not assumed from memory or docs:

```
javap -cp <lucene-core-10.3.2.jar> org.apache.lucene.search.Weight
javap -c -cp <lucene-core-10.3.2.jar> org.apache.lucene.search.Scorer
```

**`Weight.scorerSupplier` is the sole entry point that matters.** `Weight.scorer(ctx)` and
`Weight.bulkScorer(ctx)` both still exist in Lucene 10, but both are `public final` and implemented
in terms of `scorerSupplier` -- so they cannot be (and don't need to be) separately overridden or
guarded against.

**`FilterWeight.scorerSupplier` delegates straight to the inner weight -- the highest-risk trap in
the whole design.** Inheriting it would hand callers the *untapped* inner supplier: the accumulator
comes back empty, and nothing throws or logs. `TapWeight` must override `scorerSupplier` (and does);
`ClauseStatsFacetOracleTest` exists in part to catch a regression here. `FilterWeight.isCacheable`
delegates too, and must be overridden to return `false` -- otherwise an inner weight that reports
cacheable lets `LRUQueryCache` serve a materialized `DocIdSet` and the scorer is never constructed
at all.

**`FilterScorer` gives `docID()`, `iterator()`, and `twoPhaseIterator()` as `final` delegators for
free, but does *not* cover four other `Scorer`/`Scorable` members.** Each silently returns a wrong
constant if left inherited:

| Member | Inherited default if not overridden | Consequence |
|---|---|---|
| `getMaxScore(int)` | -- (abstract on `Scorer`) | Won't compile; forced correct by the compiler. |
| `advanceShallow(int)` | `return Integer.MAX_VALUE` | Claims the max score is valid to the end of the index; breaks block-max skipping in the parent. |
| `smoothingScore(int)` | `return 0.0f` | Wrong smoothing score. |
| `getChildren()` | `return Collections.emptyList()` | Drops child scorers from `explain`/`debugQuery` output. |

`TapScorerBase` delegates all four explicitly to the inner scorer.

**`Scorer.nextDocsAndScores(int, Bits, DocAndFloatFeatureBuffer)`** (new in Lucene 10) is a bulk
doc+score API -- the same family of tap-bypass risk as `bulkScorer`. Disassembly shows the inherited
default walks `this.iterator()` (a `final` delegator) and fills the buffer from `this.score()`,
called *virtually* -- so inheriting the default keeps the tap live and the doc/score pairing
correct. **Decision: do not override or delegate it.** Delegating it to the inner scorer would write
the inner scorer's values straight into the caller's buffer without ever entering `score()`: an
empty accumulator, no exception, no log line -- exactly the failure `ClauseStatsFacetOracleTest` is
built to catch.

**`ScorerSupplier.bulkScorer()`** is a non-abstract default that wraps `get()`. `TapScorerSupplier`
inherits it rather than delegating to the inner supplier, for the same reason: delegating would hand
back a bulk scorer built over the *untapped* inner scorer, silently bypassing everything, and here
(unlike `Weight.bulkScorer`) the compiler will not stop you.

**`SearchComponent` in Solr 10** declares three abstract methods (`prepare`, `process`,
`getDescription`); everything else is overridable and no-op by default. Two fields `ResponseBuilder`
exposes in some references to the API are not actually public: `stage` is private (use
`getStage()`) and `isDistrib` is package-private (use `isDistributed()`, which disassembles to
exactly `return isDistrib;`).

**There is no accessor for the configured `StatsCache` instance** --
`SolrCore.createStatsCache()` builds a new one per call. `ClauseStatsComponent.hasGlobalStats`
instead reads `solrConfig.getPluginInfo(StatsCache.class.getName())` (whose `className` is a public
final field) without instantiating anything. Absent config, or an explicit `LocalStatsCache`, means
per-shard IDF.
