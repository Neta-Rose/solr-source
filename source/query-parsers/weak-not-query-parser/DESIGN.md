# DESIGN — weak-not-query-parser

## The problem

`content:iron AND NOT content:"iron man"` is a **document-level** NOT: one occurrence of "iron
man" anywhere in a document throws the whole document away, even if that same document also uses
"iron" completely unrelated to "iron man". Given

1. `"iron man is best"`
2. `"i love to dig iron"`
3. `"iron man is digging iron"`

a plain `MUST_NOT` keeps only doc 2, discarding doc 3 along with doc 1. What's wanted is a
**per-occurrence** NOT: keep a document as long as *some* occurrence of "iron" survives outside the
excluded phrase. Docs 2 and 3 should match; doc 1 should not.

## The approach: this is what SpanNotQuery is for

Lucene's `org.apache.lucene.queries.spans.SpanNotQuery` already implements exactly this: "spans
matching an include query, minus the spans that overlap a matching exclude query." Position-based,
not document-based. So `WeakNotQueryParser` does no scoring or matching of its own — it is a
translator from local params to a small tree of stock span classes:

- `not=` exclusions combine with `SpanOrQuery`.
- Wildcards (`*`, `?`) become `WildcardQuery` wrapped in `SpanMultiTermQueryWrapper`.
- The include text and every `not=` phrase go through `SpanPhraseBuilder`, which walks the field's
  real analyzer and folds tokens into spans (`SpanTermQuery`, `SpanOrQuery` for synonyms at one
  position, `SpanNearQuery` chaining positions) — the span-shaped equivalent of what
  `PhraseQuery`/`MultiPhraseQuery` build for ordinary phrase queries. Lucene 10's
  `org.apache.lucene.util.QueryBuilder` no longer exposes a `createSpanQuery` helper (verified with
  `javap` against `lucene-core-10.3.2.jar`; only `createBooleanQuery`/`createPhraseQuery`/
  `createMinShouldMatchQuery` remain), so this is the one piece of genuinely new code the module
  needs. No custom `Query`, `Weight`, or `Scorer` subclass exists anywhere in this module.

## `SpanNotQuery`'s `pre`/`post` are relative to the *include* span, not the exclude

This is the one real trap, confirmed empirically (`javap` doesn't show method bodies, so this was
checked by building a tiny in-memory index and searching it, the same spirit as `clause-stats`'
README.md "Lucene 10 API notes" but for runtime behavior rather than API shape):

```
doc A: "iron w1 w2 exclude w3 w4"   (include token 2 positions BEFORE the exclude)
doc B: "exclude w1 w2 iron"         (include token 2 positions AFTER the exclude)

new SpanNotQuery(include, exclude, pre, 0):  removes doc B once pre  >= 3
new SpanNotQuery(include, exclude, 0, post): removes doc A once post >= 3
```

So `pre` extends the search *forward* from the include span (catching an exclude that comes later,
i.e. it removes include occurrences that sit **before** the exclude), and `post` extends it
*backward* (removing include occurrences that sit **after** the exclude) — the reverse of what
"pre"/"post" applied to the excluded phrase would suggest.

Shipping that naming directly as local params would be a footgun for anyone who hasn't independently
rediscovered this. Instead the parser exposes `before=`/`after=`, defined the way they read
(relative to the excluded phrase), and swaps them onto `SpanNotQuery`'s constructor in one place:

```java
// before -> catches an include occurrence located before the exclude -> SpanNotQuery's "post"
// after  -> catches an include occurrence located after the exclude  -> SpanNotQuery's "pre"
new SpanNotQuery(include, exclude, /* pre= */ after, /* post= */ before);
```

## Why per-word wildcard detection happens before analysis, not after

A wildcard exclusion word like `m?n` can't be run through the field's tokenizer along with the
rest of the phrase: a standard tokenizer treats `?` as a separator and would shred it (or a
different analyzer might drop it as punctuation), so the wildcard would never survive to become a
`WildcardQuery`. `SpanPhraseBuilder` therefore splits the input phrase on whitespace itself *before*
handing anything to the analyzer, and only literal (non-wildcard) words go through
`analyzer.tokenStream`. Wildcard words instead go through the same normalization Solr's own query
parsers use to build ordinary `WildcardQuery` terms (`TextField.analyzeMultiTerm`, falling back to
`Analyzer#normalize` for non-`TextField` types) — case-folding etc. without tokenizing.
