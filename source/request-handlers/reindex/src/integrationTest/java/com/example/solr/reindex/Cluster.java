package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.apache.solr.client.solrj.SolrClient;
import org.apache.solr.client.solrj.SolrRequest;
import org.apache.solr.client.solrj.request.CollectionAdminRequest;
import org.apache.solr.client.solrj.request.GenericSolrRequest;
import org.apache.solr.client.solrj.request.QueryRequest;
import org.apache.solr.client.solrj.response.QueryResponse;
import org.apache.solr.cloud.MiniSolrCloudCluster;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.SolrDocumentList;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.common.cloud.DocCollection;
import org.apache.solr.common.cloud.Replica;
import org.apache.solr.common.cloud.Slice;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.core.CoreContainer;
import org.apache.solr.core.SolrCore;
import org.apache.solr.embedded.JettySolrRunner;

final class Cluster {

  static final String CONFIG = "reindex";

  private final Path home;
  private final MiniSolrCloudCluster cluster;

  private Cluster(Path home, MiniSolrCloudCluster cluster) {
    this.home = home;
    this.cluster = cluster;
  }

  static Cluster start(int nodes) throws Exception {
    Path home = Files.createTempDirectory("reindex-cluster");
    return new Cluster(
        home, new MiniSolrCloudCluster.Builder(nodes, home).addConfig(CONFIG, configSet()).build());
  }

  String zkHost() {
    return cluster.getZkServer().getZkAddress();
  }

  SolrClient client() {
    return cluster.getSolrClient();
  }

  void create(String collection, int shards, int replicas) throws Exception {
    create(collection, CONFIG, shards, replicas);
  }

  void create(String collection, String config, int shards, int replicas) throws Exception {
    CollectionAdminRequest.createCollection(collection, config, shards, replicas).process(client());
    cluster.waitForActiveCollection(collection, shards, shards * replicas);
  }

  void createWithTlogReplicas(String collection, int shards, int replicas) throws Exception {
    CollectionAdminRequest.createCollection(collection, CONFIG, shards, 0, replicas, 0)
        .process(client());
    cluster.waitForActiveCollection(collection, shards, shards * replicas);
  }

  void createRoutedBy(String collection, int shards, String routeField) throws Exception {
    CollectionAdminRequest.createCollection(collection, CONFIG, shards, 1)
        .setRouterField(routeField)
        .process(client());
    cluster.waitForActiveCollection(collection, shards, shards);
  }

  void commit(String collection) throws Exception {
    client().commit(collection);
  }

  void uploadVariant(String name, String extraField) throws Exception {
    Path variant = Files.createTempDirectory(home, name);
    try (var files = Files.walk(configSet())) {
      for (Path file : files.toList()) {
        Path copy = variant.resolve(configSet().relativize(file).toString());
        if (Files.isDirectory(file)) {
          Files.createDirectories(copy);
        } else {
          Files.copy(file, copy);
        }
      }
    }
    Path schema = variant.resolve("schema.xml");
    Files.writeString(
        schema, Files.readString(schema).replace("</schema>", extraField + "\n</schema>"));
    cluster.uploadConfigSet(variant, name);
  }

  DocCollection state(String collection) {
    return cluster.getZkStateReader().getClusterState().getCollection(collection);
  }

  void index(String collection, Collection<SolrInputDocument> docs) throws Exception {
    List<SolrInputDocument> batch = new ArrayList<>();
    for (SolrInputDocument doc : docs) {
      batch.add(doc);
      if (batch.size() == 1000) {
        client().add(collection, batch);
        batch = new ArrayList<>();
      }
    }
    if (!batch.isEmpty()) {
      client().add(collection, batch);
    }
    client().commit(collection);
  }

  void deleteByQuery(String collection, String query) throws Exception {
    client().deleteByQuery(collection, query);
    client().commit(collection);
  }

  long count(String collection, String query) throws Exception {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set("q", query);
    params.set("rows", 0);
    return client().query(collection, params).getResults().getNumFound();
  }

  Map<String, SolrDocument> documents(String collection, String query) throws Exception {
    ModifiableSolrParams params = new ModifiableSolrParams();
    params.set("q", query);
    params.set("rows", 100_000);
    params.set("fl", "*");
    QueryResponse response = client().query(collection, params);
    SolrDocumentList results = response.getResults();
    Map<String, SolrDocument> byId = new TreeMap<>();
    results.forEach(doc -> byId.put((String) doc.getFieldValue("id"), doc));
    return byId;
  }

  Set<String> ids(String collection, String query) throws Exception {
    return documents(collection, query).keySet().stream().collect(Collectors.toSet());
  }

  NamedList<Object> reindex(String collection, String... pairs) throws Exception {
    ModifiableSolrParams params = new ModifiableSolrParams();
    for (int i = 0; i < pairs.length; i += 2) {
      params.add(pairs[i], pairs[i + 1]);
    }
    return client()
        .request(
            new GenericSolrRequest(SolrRequest.METHOD.POST, "/reindex", params)
                .setRequiresCollection(true),
            collection);
  }

  @SuppressWarnings("unchecked")
  Map<String, Object> status(String collection) throws Exception {
    Object status = reindex(collection, "command", "status").get("status");
    return status instanceof NamedList<?> list
        ? Rpc.map(list)
        : (Map<String, Object>) Objects.requireNonNull(status);
  }

  Map<String, Object> await(String collection, Duration timeout) throws Exception {
    Instant deadline = Instant.now().plus(timeout);
    while (Instant.now().isBefore(deadline)) {
      Map<String, Object> status = status(collection);
      if (!"RUNNING".equals(status.get("state"))) {
        return status;
      }
      Thread.sleep(200);
    }
    throw new AssertionError("Reindex of " + collection + " did not finish: " + status(collection));
  }

  Map<String, Object> run(String collection, String... pairs) throws Exception {
    List<String> all = new ArrayList<>(List.of("command", "start"));
    all.addAll(List.of(pairs));
    reindex(collection, all.toArray(String[]::new));
    return await(collection, Duration.ofMinutes(3));
  }

  static long result(Map<String, Object> status, String key) {
    Object result = status.get("result");
    @SuppressWarnings("unchecked")
    Map<String, Object> map =
        result instanceof NamedList<?> list ? Rpc.map(list) : (Map<String, Object>) result;
    assertThat(map).as("result of %s", status).containsKey(key);
    return ((Number) map.get(key)).longValue();
  }

  void assertReplicasHold(String collection, long expected) throws Exception {
    DocCollection state = state(collection);
    long total = 0;
    for (Slice slice : state.getActiveSlices()) {
      long perShard = -1;
      for (var replica : slice.getReplicas()) {
        ModifiableSolrParams params = new ModifiableSolrParams();
        params.set("q", "*:*");
        params.set("rows", 0);
        params.set("distrib", false);
        long found = queryCore(replica, params).getResults().getNumFound();
        if (perShard < 0) {
          perShard = found;
        }
        assertThat(found).as("replica %s", replica.getCoreName()).isEqualTo(perShard);
      }
      total += perShard;
    }
    assertThat(total).isEqualTo(expected);
  }

  void awaitReplicasHold(String collection, long expected) throws Exception {
    Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
    while (true) {
      try {
        assertReplicasHold(collection, expected);
        return;
      } catch (AssertionError e) {
        if (Instant.now().isAfter(deadline)) {
          throw e;
        }
        Thread.sleep(200);
      }
    }
  }

  static QueryResponse queryCore(Replica replica, ModifiableSolrParams params) throws Exception {
    QueryResponse response = new QueryResponse();
    try (var client = Platform.httpClient().build()) {
      response.setResponse(
          Platform.request(
              client, replica.getBaseUrl(), new QueryRequest(params), replica.getCoreName()));
    }
    return response;
  }

  void assertNoLeftovers() throws Exception {
    Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
    while (true) {
      List<String> leftovers = leftovers();
      if (leftovers.isEmpty()) {
        return;
      }
      if (Instant.now().isAfter(deadline)) {
        assertThat(leftovers).as("reindex resources left behind").isEmpty();
      }
      Thread.sleep(200);
    }
  }

  private List<String> leftovers() throws IOException {
    List<String> leftovers = new ArrayList<>();
    for (JettySolrRunner node : cluster.getJettySolrRunners()) {
      CoreContainer container = node.getCoreContainer();
      NodeServices services = NodeServices.of(container);
      if (services.snapshots().pinnedCount() > 0) {
        leftovers.add(node.getNodeName() + " pins " + services.snapshots().pinnedCount());
      }
      for (String name : container.getLoadedCoreNames()) {
        try (SolrCore core = container.getCore(name)) {
          if (core == null || services.tasks().busy(name)) {
            continue;
          }
          String current = Path.of(core.getIndexDir()).getFileName().toString();
          try (var entries = Files.list(Path.of(core.getDataDir()))) {
            entries
                .filter(Files::isDirectory)
                .map(path -> path.getFileName().toString())
                .filter(
                    file ->
                        file.startsWith("reindex-build.")
                            || file.startsWith("reindex-staging-")
                            || (file.startsWith("index.") && !file.equals(current)))
                .forEach(file -> leftovers.add(name + "/" + file));
          }
          CopyLedger.jobs(core).forEach(job -> leftovers.add(name + "/ledger/" + job));
        }
      }
    }
    return leftovers;
  }

  void stop() throws Exception {
    try {
      cluster.shutdown();
    } finally {
      try (var files = Files.walk(home)) {
        files.sorted(Comparator.reverseOrder()).forEach(Cluster::deleteQuietly);
      }
    }
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException e) {
      path.toFile().deleteOnExit();
    }
  }

  static Path configSet() throws URISyntaxException {
    return Path.of(
        Objects.requireNonNull(Cluster.class.getClassLoader().getResource(CONFIG + "/conf"))
            .toURI());
  }
}
