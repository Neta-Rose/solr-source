package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.apache.solr.client.solrj.RemoteSolrException;
import org.apache.solr.client.solrj.SolrRequest;
import org.apache.solr.client.solrj.jetty.HttpJettySolrClient;
import org.apache.solr.client.solrj.request.CollectionAdminRequest;
import org.apache.solr.client.solrj.request.GenericSolrRequest;
import org.apache.solr.client.solrj.request.UpdateRequest;
import org.apache.solr.cloud.MiniSolrCloudCluster;
import org.apache.solr.common.params.ModifiableSolrParams;
import org.apache.solr.common.util.NamedList;
import org.apache.solr.common.util.Utils;
import org.apache.solr.security.Sha256AuthenticationProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class SecurityIT {

  private static final String ADMIN = "admin";
  private static final String WRITER = "writer";
  private static final String PASSWORD = "Secret-Pass-1";

  private static MiniSolrCloudCluster cluster;

  @BeforeAll
  static void start() throws Exception {
    Map<String, Object> security =
        Map.of(
            "authentication",
            Map.of(
                "class",
                "solr.BasicAuthPlugin",
                "blockUnknown",
                true,
                "credentials",
                Map.of(
                    ADMIN, Sha256AuthenticationProvider.getSaltedHashedValue(PASSWORD),
                    WRITER, Sha256AuthenticationProvider.getSaltedHashedValue(PASSWORD))),
            "authorization",
            Map.of(
                "class", "solr.RuleBasedAuthorizationPlugin",
                "user-role", Map.of(ADMIN, "admin", WRITER, "writer"),
                "permissions",
                    List.of(
                        Map.of("name", "collection-admin-edit", "role", "admin"),
                        Map.of("name", "collection-admin-read", "role", "admin"),
                        Map.of("name", "update", "role", List.of("admin", "writer")),
                        Map.of("name", "read", "role", List.of("admin", "writer")),
                        Map.of("name", "all", "role", "admin"))));
    cluster =
        new MiniSolrCloudCluster.Builder(2, Files.createTempDirectory("reindex-secure"))
            .addConfig(Cluster.CONFIG, Cluster.configSet())
            .withSecurityJson(Utils.toJSONString(security))
            .build();
    for (String collection : List.of("guarded", "other")) {
      CollectionAdminRequest.createCollection(collection, Cluster.CONFIG, 2, 2)
          .setBasicAuthCredentials(ADMIN, PASSWORD)
          .process(cluster.getSolrClient());
      cluster.waitForActiveCollection(collection, 2, 4);
      UpdateRequest update = new UpdateRequest();
      Corpus.documents(0, 300).forEach(update::add);
      update.setCommitWithin(-1);
      update.setParam("commit", "true");
      update.setBasicAuthCredentials(ADMIN, PASSWORD);
      update.process(cluster.getSolrClient(), collection);
    }
  }

  @AfterAll
  static void stop() throws Exception {
    cluster.shutdown();
  }

  @Test
  void aWriterCanReprocessItsOwnCollectionThroughAuthenticatedInternalCalls() throws Exception {
    reindex(WRITER, "guarded", "command", "start", "update.chain", "enrich");

    Map<String, Object> status = await(WRITER, "guarded");

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
  }

  @Test
  void aWriterCannotCopyAnotherCollectionOrReachInternalCommands() {
    assertThatThrownBy(
            () -> reindex(WRITER, "guarded", "command", "start", "source.collection", "other"))
        .isInstanceOfSatisfying(
            RemoteSolrException.class, e -> assertThat(e.code()).isEqualTo(403));
    assertThatThrownBy(() -> reindex(WRITER, "guarded", "command", "target.run", "spec", "{}"))
        .isInstanceOfSatisfying(
            RemoteSolrException.class, e -> assertThat(e.code()).isEqualTo(403));
    assertThatThrownBy(() -> reindex(WRITER, "guarded", "command", "source.file", "snapshot", "x"))
        .isInstanceOfSatisfying(
            RemoteSolrException.class, e -> assertThat(e.code()).isEqualTo(403));
    assertThatThrownBy(() -> reindex(WRITER, "guarded", "command", "start", "mode", "mirror"))
        .isInstanceOfSatisfying(
            RemoteSolrException.class, e -> assertThat(e.code()).isEqualTo(403));
  }

  @Test
  void anAdminCanCopyAnotherCollection() throws Exception {
    reindex(ADMIN, "other", "command", "start", "source.collection", "guarded");

    Map<String, Object> status = await(ADMIN, "other");

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
  }

  private static NamedList<Object> reindex(String user, String collection, String... pairs)
      throws Exception {
    ModifiableSolrParams params = new ModifiableSolrParams();
    for (int i = 0; i < pairs.length; i += 2) {
      params.add(pairs[i], pairs[i + 1]);
    }
    GenericSolrRequest request =
        new GenericSolrRequest(SolrRequest.METHOD.POST, "/reindex", params)
            .setRequiresCollection(true);
    request.setBasicAuthCredentials(user, PASSWORD);
    String baseUrl = cluster.getJettySolrRunners().getFirst().getBaseUrl().toString();
    try (HttpJettySolrClient client = new HttpJettySolrClient.Builder(baseUrl).build()) {
      return client.request(request, collection);
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> await(String user, String collection) throws Exception {
    Instant deadline = Instant.now().plus(Duration.ofMinutes(3));
    while (true) {
      Object raw = reindex(user, collection, "command", "status").get("status");
      Map<String, Object> status =
          raw instanceof NamedList<?> list ? Rpc.map(list) : (Map<String, Object>) raw;
      if (!"RUNNING".equals(status.get("state")) || Instant.now().isAfter(deadline)) {
        return status;
      }
      Thread.sleep(200);
    }
  }
}
