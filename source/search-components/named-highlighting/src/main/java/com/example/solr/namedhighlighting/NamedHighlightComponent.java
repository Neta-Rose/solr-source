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
 * with {@link NamedUnifiedSolrHighlighter}. Named highlights travel inside each document's summary,
 * so shards and the stock distributed merge carry them unchanged; the node that answers the client
 * moves them into the {@value NamedHighlightParams#SECTION} section, leaving {@code highlighting}
 * exactly as {@link HighlightComponent} renders it.
 */
public final class NamedHighlightComponent extends HighlightComponent {

  private final NamedUnifiedSolrHighlighter unified = new NamedUnifiedSolrHighlighter();

  @Override
  public void prepare(ResponseBuilder rb) throws IOException {
    super.prepare(rb);
    SolrParams params = rb.req.getParams();
    if (rb.doHighlights
        && NamedHighlightParams.enabled(params)
        && getHighlighter(params) != unified) {
      throw new SolrException(
          SolrException.ErrorCode.BAD_REQUEST,
          NamedHighlightParams.NAMED + " requires " + HighlightParams.METHOD + "=unified");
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
    super.process(rb);
    if (!rb.req.getParams().getBool(ShardParams.IS_SHARD, false)) {
      liftNamedSection(rb);
    }
  }

  @Override
  public void finishStage(ResponseBuilder rb) {
    super.finishStage(rb);
    if (rb.getStage() == ResponseBuilder.STAGE_GET_FIELDS) {
      liftNamedSection(rb);
    }
  }

  @Override
  public String getDescription() {
    return "Highlighting, with per-name highlights of {!named} queries";
  }

  private void liftNamedSection(ResponseBuilder rb) {
    if (rb.doHighlights && NamedHighlightParams.enabled(rb.req.getParams())) {
      @SuppressWarnings("unchecked")
      NamedList<Object> highlighting =
          (NamedList<Object>) rb.rsp.getValues().get(highlightingResponseField());
      rb.rsp.add(
          NamedHighlightParams.SECTION,
          highlighting == null ? new SimpleOrderedMap<>() : NamedSections.lift(highlighting));
    }
  }
}
