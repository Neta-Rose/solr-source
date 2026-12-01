package com.example.solr.reindex;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.util.Utils;
import org.apache.solr.security.Sha256AuthenticationProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class SecurityIT {

  private static final String PASSWORD = "Secret-Pass-1";

  private static Cluster admin;
  private static Cluster reader;

  @BeforeAll
  static void start() throws Exception {
    String hash = Sha256AuthenticationProvider.getSaltedHashedValue(PASSWORD);
    String security =
        Utils.toJSONString(
            Map.of(
                "authentication",
                Map.of(
                    "class",
                    "solr.BasicAuthPlugin",
                    "blockUnknown",
                    true,
                    "credentials",
                    Map.of("admin", hash, "reader", hash)),
                "authorization",
                Map.of(
                    "class", "solr.RuleBasedAuthorizationPlugin",
                    "user-role", Map.of("admin", "admin", "reader", "reader"),
                    "permissions",
                        List.of(
                            Map.of("name", "read", "role", List.of("admin", "reader")),
                            Map.of("name", "all", "role", "admin")))));
    admin = Cluster.start(2, security, "admin", PASSWORD);
    reader = admin.as("reader", PASSWORD);
    admin.create("guarded", 2, 1, 0);
    admin.create("copy", 2, 1, 0);
    admin.index("guarded", 0, 300);
  }

  @AfterAll
  static void stop() throws Exception {
    admin.close();
  }

  @Test
  void aReaderSeesStatusButCannotStartAJob() throws Exception {
    assertThat(reader.status("copy")).isNotNull();
    assertThatThrownBy(
            () -> reader.reindex("copy", "command", "start", "source.collection", "guarded"))
        .satisfies(e -> assertThat(rootCode(e)).isEqualTo(403));
  }

  private static int rootCode(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof SolrException solr) {
        return solr.code();
      }
    }
    return -1;
  }

  @Test
  void anAdminJobRunsItsNodeToNodeCallsAsTheNode() throws Exception {
    Map<String, Object> status = admin.run("copy", "source.collection", "guarded");

    assertThat(status.get("state")).as("%s", status).isEqualTo("SUCCEEDED");
    assertThat(admin.count("copy", "*:*")).isEqualTo(admin.count("guarded", "*:*"));
  }
}
