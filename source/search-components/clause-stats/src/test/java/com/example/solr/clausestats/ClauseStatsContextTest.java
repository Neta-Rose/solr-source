package com.example.solr.clausestats;

import static com.example.solr.testing.Params.params;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.TermQuery;
import org.junit.jupiter.api.Test;

class ClauseStatsContextTest {

  private static ClauseStatsContext context(Optional<String> unsupported, String... requestParams) {
    return new ClauseStatsContext(
        ClauseStatsParams.parse(params(requestParams)), unsupported, true);
  }

  private static TapQuery tap(String tag, String term) {
    return new TapQuery(new TermQuery(new Term("content", term)), tag, Optional.empty());
  }

  @Test
  void onlyTheFirstScoringExecutionOfAClauseIsInstrumented() {
    ClauseStatsContext context = context(Optional.empty());

    assertThat(context.instrument(tap("a", "alpha"), CollectMode.SCORE)).isPresent();
    assertThat(context.instrument(tap("a", "alpha"), CollectMode.SCORE)).isEmpty();
    assertThat(context.instrument(tap("a", "beta"), CollectMode.SCORE)).isPresent();
  }

  @Test
  void distinctClausesSharingATagAreSummed() {
    ClauseStatsContext context = context(Optional.empty());
    context
            .instrument(tap("shared", "alpha"), CollectMode.SCORE)
            .orElseThrow()
            .forLeaf(0)
            .docCount =
        3;
    context.instrument(tap("shared", "beta"), CollectMode.COUNT).orElseThrow().forLeaf(0).docCount =
        4;

    TagTotals shared = context.snapshot(10).tags().get("shared");

    assertThat(shared.docCount()).isEqualTo(7);
    assertThat(shared.collected()).isEqualTo(CollectMode.COUNT);
  }

  @Test
  void aClauseThatIsNeverScoredIsReportedOnce() {
    ClauseStatsContext context = context(Optional.empty());
    context.unscored(tap("filtered", "alpha"));
    context.unscored(tap("filtered", "alpha"));

    assertThat(context.snapshot(10).warnings())
        .containsExactly("tag_in_non_scoring_context:filtered");
  }

  @Test
  void aClauseScoredElsewhereInTheRequestIsNotReportedAsUnscored() {
    ClauseStatsContext context = context(Optional.empty());
    context.instrument(tap("highlighted", "alpha"), CollectMode.SCORE);
    context.unscored(tap("highlighted", "alpha"));

    assertThat(context.snapshot(10).warnings()).isEmpty();
  }

  @Test
  void anUnsupportedRequestObservesNothingAndSaysWhy() {
    ClauseStatsContext context = context(Optional.of(RequestSupport.POST_FILTER));

    assertThat(context.observes(tap("a", "alpha"))).isFalse();
    assertThat(context.snapshot(10).warnings()).containsExactly("unsupported_request:post_filter");
  }

  @Test
  void unselectedTagsAreNotObserved() {
    ClauseStatsContext context = context(Optional.empty(), ClauseStatsParams.TAGS, "content.*");

    assertThat(context.observes(tap("content.phrase", "alpha"))).isTrue();
    assertThat(context.observes(tap("recency", "alpha"))).isFalse();
  }

  @Test
  void nothingIsInstrumentedUntilInstrumentingStarts() {
    ClauseStatsContext context =
        new ClauseStatsContext(ClauseStatsParams.parse(params()), Optional.empty(), false);

    assertThat(context.instrument(tap("a", "alpha"), CollectMode.SCORE)).isEmpty();
    context.startInstrumenting();
    assertThat(context.instrument(tap("a", "alpha"), CollectMode.SCORE)).isPresent();
  }

  @Test
  void aStatsPassIsNeededUntilAPassHasCountedTheMatches() {
    ClauseStatsContext context = context(Optional.empty());

    assertThat(context.needsStatsPass()).isTrue();
    context.matched(42);
    assertThat(context.needsStatsPass()).isFalse();
    assertThat(context.matched()).hasValue(42);
  }

  @Test
  void onlyTheFirstPassDeterminesTheMatchCount() {
    ClauseStatsContext context = context(Optional.empty());
    context.matched(42);
    context.matched(7);

    assertThat(context.matched()).hasValue(42);
  }

  @Test
  void inexactOrDeclinedRequestsNeverRunAStatsPass() {
    assertThat(context(Optional.empty(), ClauseStatsParams.EXACT, "false").needsStatsPass())
        .isFalse();
    assertThat(context(Optional.of(RequestSupport.POST_FILTER)).needsStatsPass()).isFalse();
  }
}
