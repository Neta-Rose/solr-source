package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.IntStream;
import org.apache.solr.client.solrj.SolrClient;
import org.apache.solr.client.solrj.SolrRequest;
import org.apache.solr.client.solrj.impl.HttpJdkSolrClient;
import org.apache.solr.client.solrj.request.CollectionAdminRequest;
import org.apache.solr.client.solrj.request.GenericSolrRequest;
import org.apache.solr.client.solrj.request.QueryRequest;
import org.apache.solr.client.solrj.request.UpdateRequest;
import org.apache.solr.client.solrj.response.QueryResponse;
import org.apache.solr.cloud.MiniSolrCloudCluster;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.cloud.DocCollection;
import org.apache.solr.common.cloud.Replica;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.NamedList;

/** A MiniSolrCloudCluster with the reindex config set, plus the calls the tests make on it. */
final class Cluster {

  static final String CONFIG = "reindex";

  final MiniSolrCloudCluster solr;
  private final String user;
  private final String password;

  private Cluster(MiniSolrCloudCluster solr, String user, String password) {
    this.solr = solr;
    this.user = user;
    this.password = password;
  }

  static Cluster start(int nodes) throws Exception {
    return start(nodes, null, null, null);
  }

  static Cluster start(int nodes, String securityJson, String user, String password)
      throws Exception {
    System.setProperty("solr.security.allow.urls.enabled", "false");
    System.setProperty("solr.disable.allowUrls", "true");
    MiniSolrCloudCluster.Builder builder =
        new MiniSolrCloudCluster.Builder(nodes, Files.createTempDirectory("reindex"))
            .addConfig(CONFIG, configSet());
    if (securityJson != null) {
      builder.withSecurityJson(securityJson);
    }
    return new Cluster(builder.build(), user, password);
  }

  static Path configSet() throws Exception {
    return Path.of(Cluster.class.getResource("/reindex/conf").toURI());
  }

  static SolrInputDocument doc(int n) {
    SolrInputDocument doc = new SolrInputDocument();
    doc.setField("id", String.format("doc-%05d", n));
    doc.setField("title", "title " + n);
    doc.setField("body", "body of document " + n);
    doc.setField("category", "c" + n % 7);
    doc.setField("num", (long) n);
    doc.setField("seq_l", 10L);
    doc.setField("tags", List.of("t" + n % 3, "t" + n % 5));
    if (n % 100 == 0) {
      SolrInputDocument child = new SolrInputDocument();
      child.setField("id", doc.getFieldValue("id") + "-child");
      child.setField("title", "child of " + n);
      doc.setField("replies", List.of(child));
    }
    return doc;
  }

  Cluster as(String otherUser, String otherPassword) {
    return new Cluster(solr, otherUser, otherPassword);
  }

  String zkHost() {
    return solr.getZkServer().getZkAddress();
  }

  void create(String collection, int shards, int nrt, int tlog) throws Exception {
    process(CollectionAdminRequest.createCollection(collection, CONFIG, shards, nrt, tlog, 0));
    solr.waitForActiveCollection(collection, shards, shards * (nrt + tlog));
  }

  void index(String collection, List<SolrInputDocument> docs) throws Exception {
    UpdateRequest update = new UpdateRequest();
    update.add(docs);
    update.setAction(UpdateRequest.ACTION.COMMIT, true, true);
    process(update, collection);
  }

  void index(String collection, int from, int to) throws Exception {
    index(collection, IntStream.range(from, to).mapToObj(Cluster::doc).toList());
  }

  long count(String collection, String query) throws Exception {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set("q", query);
    params.set("rows", 0);
    return query(collection, params).getResults().getNumFound();
  }

  Map<String, Object> documents(String collection) throws Exception {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set("q", "*:*");
    params.set("fq", "-_nest_path_:*");
    params.set("fl", "*,[child limit=-1]");
    params.set("sort", "id asc");
    params.set("rows", 100_000);
    Map<String, Object> docs = new TreeMap<>();
    query(collection, params)
        .getResults()
        .forEach(doc -> docs.put((String) doc.getFieldValue("id"), plain(doc)));
    return docs;
  }

  private static Object plain(Object value) {
    if (value instanceof SolrDocument doc) {
      Map<String, Object> fields = new TreeMap<>();
      doc.forEach((name, v) -> fields.put(name, plain(v)));
      fields.remove("_version_");
      return fields;
    }
    return value instanceof List<?> list ? list.stream().map(Cluster::plain).toList() : value;
  }

  NamedList<Object> reindex(String collection, String... pairs) throws Exception {
    ModifiableSolrParams params = new ModifiableSolrParams();
    for (int i = 0; i < pairs.length; i += 2) {
      params.add(pairs[i], pairs[i + 1]);
    }
    return process(
        new GenericSolrRequest(SolrRequest.METHOD.POST, "/reindex", params)
            .setRequiresCollection(true),
        collection);
  }

  Map<String, Object> run(String collection, String... pairs) throws Exception {
    List<String> start = new ArrayList<>(List.of(pairs));
    start.addAll(List.of("command", "start"));
    reindex(collection, start.toArray(String[]::new));
    return await(collection);
  }

  Map<String, Object> await(String collection) throws Exception {
    Instant deadline = Instant.now().plus(Duration.ofMinutes(3));
    while (true) {
      Map<String, Object> status = status(collection);
      if (!"RUNNING".equals(status.get("state")) || Instant.now().isAfter(deadline)) {
        return status;
      }
      Thread.sleep(200);
    }
  }

  @SuppressWarnings("unchecked")
  Map<String, Object> status(String collection) throws Exception {
    Object status = reindex(collection, "command", "status").get("status");
    if (status instanceof NamedList<?> list) {
      Map<String, Object> map = new LinkedHashMap<>();
      list.forEach(map::put);
      return map;
    }
    return (Map<String, Object>) status;
  }

  void assertReplicasConsistent(String collection, long expected) throws Exception {
    Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
    while (true) {
      try {
        checkReplicas(collection, expected);
        return;
      } catch (AssertionError e) {
        if (Instant.now().isAfter(deadline)) {
          throw e;
        }
        Thread.sleep(500);
      }
    }
  }

  private void checkReplicas(String collection, long expectedPerReplicaSet) throws Exception {
    DocCollection state = solr.getZkStateReader().getClusterState().getCollection(collection);
    long total = 0;
    for (var slice : state.getActiveSlices()) {
      List<Long> counts = new ArrayList<>();
      for (Replica replica : slice.getReplicas()) {
        ModifiableSolrParams params = new ModifiableSolrParams();
        params.set("q", "*:*");
        params.set("rows", 0);
        params.set("distrib", false);
        try (SolrClient core = new HttpJdkSolrClient.Builder(replica.getBaseUrl()).build()) {
          QueryResponse response = new QueryResponse();
          response.setResponse(
              core.request(withAuth(new QueryRequest(params)), replica.getCoreName()));
          counts.add(response.getResults().getNumFound());
        }
      }
      assertThat(counts).as("replicas of %s", slice.getName()).containsOnly(counts.get(0));
      total += counts.get(0);
    }
    assertThat(total).isEqualTo(expectedPerReplicaSet);
  }

  void close() throws Exception {
    solr.shutdown();
  }

  private QueryResponse query(String collection, ModifiableSolrParams params) throws Exception {
    QueryResponse response = new QueryResponse();
    response.setResponse(process(new QueryRequest(params), collection));
    return response;
  }

  private NamedList<Object> process(SolrRequest<?> request) throws Exception {
    return process(request, null);
  }

  private NamedList<Object> process(SolrRequest<?> request, String collection) throws Exception {
    SolrClient client = solr.getSolrClient();
    return client.request(withAuth(request), collection);
  }

  private <T extends SolrRequest<?>> T withAuth(T request) {
    if (user != null) {
      request.setBasicAuthCredentials(user, password);
    }
    return request;
  }
}
