package com.example.solr.dataimport.source.solr;

import com.example.solr.dataimport.document.DocumentConverter;
import com.example.solr.dataimport.job.ImportRequest.ImportSettings;
import com.example.solr.dataimport.job.ImportRequest.SolrSpec;
import com.example.solr.dataimport.job.Retry;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import com.example.solr.dataimport.source.DocumentSource;
import org.apache.solr.client.solrj.SolrClient;
import org.apache.solr.client.solrj.SolrRequest;
import org.apache.solr.client.solrj.SolrServerException;
import org.apache.solr.client.solrj.impl.HttpJdkSolrClient;
import org.apache.solr.client.solrj.request.QueryRequest;
import org.apache.solr.client.solrj.response.QueryResponse;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.params.CommonParams;
import org.apache.solr.common.params.CursorMarkParams;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.schema.IndexSchema;

/**
 * Reads one Solr core with cursorMark, one hash slice of the unique key per reader. Credentials may
 * be given in the URL ({@code http://user:password@host/...}).
 */
public final class SolrSource implements DocumentSource {

    private static final String ROOTS_ONLY = "-" + IndexSchema.NEST_PATH_FIELD_NAME + ":*";
    private static final String WITH_CHILDREN = ",[child limit=-1]";
    private static final String HASH_SLICE_KEYS = "partitionKeys";
    private static final String ASCENDING = " asc";
    private static final Duration CONNECTION_TIMEOUT = Duration.ofSeconds(15);

    private final SolrSpec spec;
    private final ImportSettings settings;
    private final DocumentConverter converter;
    private final String uniqueKey;
    private final boolean nested;
    private final SolrClient client;

    public SolrSource(
            SolrSpec spec,
            ImportSettings settings,
            DocumentConverter converter,
            String uniqueKey,
            boolean nested) {
        this.spec = spec;
        this.settings = settings;
        this.converter = converter;
        this.uniqueKey = uniqueKey;
        this.nested = nested;
        this.client = client(URI.create(spec.url()), spec.timeout());
    }

    @Override
    public List<Partition> partitions() {
        return IntStream.range(0, settings.readers())
                .mapToObj(slice -> (Partition) new Slice(slice, settings.readers()))
                .toList();
    }

    @Override
    public long expected() throws InterruptedException {
        ModifiableSolrParams params = new Slice(0, 1).scope();
        params.set(CommonParams.ROWS, 0);
        return fetch(params).getResults().getNumFound();
    }

    @Override
    public void close() throws IOException {
        client.close();
    }

    private final class Slice implements Partition {

        private final int slice;
        private final int slices;

        Slice(int slice, int slices) {
            this.slice = slice;
            this.slices = slices;
        }

        @Override
        public void read(PageConsumer consumer) throws InterruptedException {
            ModifiableSolrParams params = scope();
            params.set(CommonParams.FL, nested ? spec.fieldList() + WITH_CHILDREN : spec.fieldList());
            params.set(CommonParams.SORT, spec.sort().orElse(uniqueKey + ASCENDING));
            params.set(CommonParams.ROWS, settings.pageSize());
            String mark = CursorMarkParams.CURSOR_MARK_START;
            while (true) {
                params.set(CursorMarkParams.CURSOR_MARK_PARAM, mark);
                QueryResponse page = fetch(params);
                List<SolrInputDocument> documents =
                        page.getResults().stream().map(converter::convert).toList();
                if (!documents.isEmpty() && !consumer.accept(documents)) {
                    return;
                }
                String next = page.getNextCursorMark();
                if (next == null || next.equals(mark)) {
                    return;
                }
                mark = next;
            }
        }

        ModifiableSolrParams scope() {
            ModifiableSolrParams params = new ModifiableSolrParams();
            params.set(CommonParams.Q, spec.query());
            spec.filters().forEach(filter -> params.add(CommonParams.FQ, filter));
            if (nested) {
                params.add(CommonParams.FQ, ROOTS_ONLY);
            }
            if (slices > 1) {
                params.add(
                        CommonParams.FQ,
                        String.format(Locale.ROOT, "{!hash workers=%d worker=%d}", slices, slice));
                params.set(HASH_SLICE_KEYS, uniqueKey);
            }
            params.set(CommonParams.DISTRIB, false);
            return params;
        }
    }

    private QueryResponse fetch(ModifiableSolrParams params) throws InterruptedException {
        QueryRequest query = new QueryRequest(params, SolrRequest.METHOD.POST);
        query.setPath(spec.requestHandler());
        for (int attempt = 0; ; attempt++) {
            try {
                return query.process(client);
            } catch (SolrServerException | IOException | SolrException e) {
                if (!Retry.isTransient(e) || attempt >= settings.retries()) {
                    throw new SolrException(errorCode(e), "Reading " + redacted(), e);
                }
                Retry.pause(attempt);
            }
        }
    }

    private static ErrorCode errorCode(Exception e) {
        return e instanceof SolrException solr
                ? ErrorCode.getErrorCode(solr.code())
                : ErrorCode.SERVICE_UNAVAILABLE;
    }

    private String redacted() {
        return withoutUserInfo(URI.create(spec.url()));
    }

    private static String withoutUserInfo(URI uri) {
        return uri.getUserInfo() == null
                ? uri.toString()
                : uri.toString().replace(uri.getRawUserInfo() + "@", "");
    }

    private static SolrClient client(URI uri, Duration idleTimeout) {
        HttpJdkSolrClient.Builder builder =
                new HttpJdkSolrClient.Builder(withoutUserInfo(uri))
                        .withConnectionTimeout(CONNECTION_TIMEOUT.toSeconds(), TimeUnit.SECONDS)
                        .withIdleTimeout(idleTimeout.toSeconds(), TimeUnit.SECONDS);
        Optional.ofNullable(uri.getUserInfo())
                .map(info -> info.split(":", 2))
                .filter(parts -> parts.length == 2)
                .ifPresent(parts -> builder.withBasicAuthCredentials(parts[0], parts[1]));
        return builder.build();
    }
}
