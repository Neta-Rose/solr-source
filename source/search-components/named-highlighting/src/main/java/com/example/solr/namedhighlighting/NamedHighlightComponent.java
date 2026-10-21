package com.example.solr.namedhighlighting;

import java.io.IOException;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.HighlightParams;
import org.apache.solr.common.params.ShardParams;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.common.util.SimpleOrderedMap;
import org.apache.solr.handler.component.HighlightComponent;
import org.apache.solr.handler.component.ResponseBuilder;
import org.apache.solr.highlight.SolrHighlighter;

/**
 * Drop-in replacement for the {@code highlight} component that serves {@code hl.method=unified}
 * with {@link NamedUnifiedSolrHighlighter}. Named results travel in the {@code highlighting}
 * section, so shards and the stock distributed merge carry them unchanged; the node that answers
 * the client moves them into the {@value NamedHighlightParams#SECTION} section.
 *
 * <p>In {@link NamedHighlightMode#SNIPPETS} mode they ride inside each document's summary, and
 * {@code highlighting} is left exactly as {@link HighlightComponent} renders it. In {@link
 * NamedHighlightMode#NAMES} mode the highlighter never runs: each document's entry is the list of
 * the request's {@link NamedClauses} that match it.
 */
public final class NamedHighlightComponent extends HighlightComponent {

  private final NamedUnifiedSolrHighlighter unified = new NamedUnifiedSolrHighlighter();

  @Override
  public void prepare(ResponseBuilder rb) throws IOException {
    super.prepare(rb);
    SolrParams params = rb.req.getParams();
    if (named(rb)
        && NamedHighlightMode.of(params) == NamedHighlightMode.SNIPPETS
        && getHighlighter(params) != unified) {
      throw new SolrException(
          SolrException.ErrorCode.BAD_REQUEST,
          NamedHighlightParams.MODE
              + "=snippets requires "
              + HighlightParams.METHOD
              + "=unified; "
              + NamedHighlightParams.MODE
              + "=names works with any method");
    }
  }

  @Override
  public SolrHighlighter getHighlighter(SolrParams params) {
    return HighlightMethod.parse(params.get(HighlightParams.METHOD, "unified"))
            == HighlightMethod.UNIFIED
        ? unified
        : super.getHighlighter(params);
  }

  @Override
  public void process(ResponseBuilder rb) throws IOException {
    boolean shard = rb.req.getParams().getBool(ShardParams.IS_SHARD, false);
    if (namesOnly(rb)) {
      rb.rsp.add(shard ? highlightingResponseField() : NamedHighlightParams.SECTION, names(rb));
      return;
    }
    super.process(rb);
    if (!shard && named(rb)) {
      rb.rsp.add(NamedHighlightParams.SECTION, liftSnippets(rb));
    }
  }

  @Override
  public void finishStage(ResponseBuilder rb) {
    super.finishStage(rb);
    if (rb.getStage() == ResponseBuilder.STAGE_GET_FIELDS && named(rb)) {
      Object section =
          namesOnly(rb) ? rb.rsp.getValues().remove(highlightingResponseField()) : liftSnippets(rb);
      rb.rsp.add(NamedHighlightParams.SECTION, section);
    }
  }

  @Override
  public String getDescription() {
    return "Highlighting, with per-name highlights or matched names of {!named} queries";
  }

  private static boolean named(ResponseBuilder rb) {
    return rb.doHighlights && NamedHighlightParams.enabled(rb.req.getParams());
  }

  private static boolean namesOnly(ResponseBuilder rb) {
    return named(rb) && NamedHighlightMode.of(rb.req.getParams()) == NamedHighlightMode.NAMES;
  }

  private NamedList<Object> names(ResponseBuilder rb) throws IOException {
    return unified.matchedNames(rb.getResults().docList, NamedClauses.of(rb.req), rb.req);
  }

  private NamedList<Object> liftSnippets(ResponseBuilder rb) {
    @SuppressWarnings("unchecked")
    NamedList<Object> highlighting =
        (NamedList<Object>) rb.rsp.getValues().get(highlightingResponseField());
    return highlighting == null ? new SimpleOrderedMap<>() : NamedSections.lift(highlighting);
  }
}
