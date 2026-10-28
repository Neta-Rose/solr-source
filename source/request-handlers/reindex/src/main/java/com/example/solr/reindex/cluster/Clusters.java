package com.example.solr.reindex.cluster;

import java.io.Closeable;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.apache.solr.client.solrj.SolrRequest;
import org.apache.solr.client.solrj.SolrServerException;
import org.apache.solr.client.solrj.impl.CloudHttp2SolrClient;
import org.apache.solr.client.solrj.impl.CloudSolrClient;
import org.apache.solr.client.solrj.impl.HttpSolrClientBase;
import org.apache.solr.client.solrj.request.GenericSolrRequest;
import org.apache.solr.client.solrj.request.QueryRequest;
import org.apache.solr.client.solrj.response.QueryResponse;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.cloud.DocCollection;
import org.apache.solr.common.cloud.Replica;
import org.apache.solr.common.params.SolrParams;
import org.apache.solr.common.util.IOUtils;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.core.CoreContainer;

/** Connections to this cluster and to the source clusters named in the handler config. */
public final class Clusters implements Closeable {

  public record Credentials(String user, String password) {
    @Override
    public String toString() {
      return "Credentials[" + user + "]";
    }
  }

  /** A source cluster by ZooKeeper address; an empty address means this cluster. */
  public record Source(Optional<String> zkHost, Optional<Credentials> credentials) {
    public static final Source LOCAL = new Source(Optional.empty(), Optional.empty());
  }

  /** Routed requests go through the cloud client, single-core requests through its HTTP client. */
  public record Cluster(CloudSolrClient cloud, HttpSolrClientBase http) {

    public Optional<DocCollection> collection(String name) {
      try {
        return Optional.ofNullable(cloud.getClusterStateProvider().getCollection(name));
      } catch (IOException e) {
        throw new SolrException(ErrorCode.SERVER_ERROR, "Cannot read collection " + name, e);
      }
    }

    public Set<String> liveNodes() {
      return cloud.getClusterStateProvider().getLiveNodes();
    }

    public NamedList<Object> call(Replica replica, SolrRequest<?> request) {
      return call(replica.getBaseUrl(), replica.getCoreName(), request);
    }

    public NamedList<Object> call(String baseUrl, String core, SolrRequest<?> request) {
      return send(core, () -> Platform.request(http, baseUrl, request, core));
    }

    public NamedList<Object> post(Replica replica, String path, SolrParams params) {
      return post(replica.getBaseUrl(), replica.getCoreName(), path, params);
    }

    public NamedList<Object> post(String baseUrl, String core, String path, SolrParams params) {
      return call(
          baseUrl,
          core,
          new GenericSolrRequest(SolrRequest.METHOD.POST, path, params)
              .setRequiresCollection(true));
    }

    public QueryResponse query(String collection, SolrParams params) {
      return response(call(collection, new QueryRequest(params, SolrRequest.METHOD.POST)));
    }

    public QueryResponse query(Replica replica, SolrParams params) {
      return response(call(replica, new QueryRequest(params, SolrRequest.METHOD.POST)));
    }

    public static QueryResponse response(NamedList<Object> raw) {
      QueryResponse response = new QueryResponse();
      response.setResponse(raw);
      return response;
    }

    public NamedList<Object> call(String collection, SolrRequest<?> request) {
      return send(collection, () -> cloud.request(request, collection));
    }

    private static NamedList<Object> send(String target, Call call) {
      try {
        return call.run();
      } catch (SolrServerException | IOException e) {
        throw new SolrException(ErrorCode.SERVER_ERROR, "Request to " + target + " failed", e);
      }
    }

    private interface Call {
      NamedList<Object> run() throws SolrServerException, IOException;
    }
  }

  private final Cluster local;
  private final ConcurrentMap<Source, CloudHttp2SolrClient> remotes = new ConcurrentHashMap<>();

  public Clusters(CoreContainer container) {
    local =
        new Cluster(
            container.getZkController().getSolrClient(), container.getDefaultHttpSolrClient());
  }

  public Cluster local() {
    return local;
  }

  public Cluster connect(Source source) {
    return source
        .zkHost()
        .map(zkHost -> remotes.computeIfAbsent(source, s -> open(zkHost, s.credentials())))
        .map(client -> new Cluster(client, client.getHttpClient()))
        .orElse(local);
  }

  /** Reads {@code <lst name="sources"><lst name="prod"><str name="zkHost">…</str>…} entries. */
  public static Map<String, Source> configured(NamedList<?> args) {
    Map<String, Source> sources = new LinkedHashMap<>();
    if (args.get("sources") instanceof NamedList<?> entries) {
      entries.forEach(
          (name, value) -> {
            NamedList<?> entry = (NamedList<?>) value;
            Optional<Credentials> credentials =
                Optional.ofNullable((String) entry.get("user"))
                    .map(user -> new Credentials(user, (String) entry.get("password")));
            sources.put(name, new Source(Optional.of((String) entry.get("zkHost")), credentials));
          });
    }
    return Map.copyOf(sources);
  }

  @Override
  public void close() {
    remotes.values().forEach(IOUtils::closeQuietly);
  }

  private static CloudHttp2SolrClient open(String zkHost, Optional<Credentials> credentials) {
    int slash = zkHost.indexOf('/');
    String hosts = slash < 0 ? zkHost : zkHost.substring(0, slash);
    Optional<String> chroot = slash < 0 ? Optional.empty() : Optional.of(zkHost.substring(slash));
    List<String> servers = Arrays.stream(hosts.split(",")).map(String::trim).toList();
    return Platform.cloudClient(servers, chroot, credentials);
  }
}
