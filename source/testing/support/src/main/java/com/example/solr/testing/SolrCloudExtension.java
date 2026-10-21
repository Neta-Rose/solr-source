package com.example.solr.testing;

import java.nio.file.Path;
import org.apache.solr.client.solrj.SolrClient;
import org.apache.solr.client.solrj.request.CollectionAdminRequest;
import org.apache.solr.cloud.MiniSolrCloudCluster;

/** An in-process SolrCloud cluster with one multi-shard collection, started once per test class. */
public final class SolrCloudExtension extends SolrFixtureExtension {

  private static final String COLLECTION = "collection1";
  private static final String CONFIG_NAME = "conf";

  private final String configSet;
  private final int shards;
  private Path baseDir;
  private MiniSolrCloudCluster cluster;

  private SolrCloudExtension(String configSet, int shards) {
    this.configSet = configSet;
    this.shards = shards;
  }

  public static SolrCloudExtension withConfigSet(String classpathResource, int shards) {
    return new SolrCloudExtension(classpathResource, shards);
  }

  @Override
  void start() throws Exception {
    baseDir = Directories.createTemp("solr-cloud");
    cluster =
        new MiniSolrCloudCluster.Builder(shards, baseDir)
            .addConfig(CONFIG_NAME, ConfigSets.fromClasspath(configSet))
            .build();
    CollectionAdminRequest.createCollection(COLLECTION, CONFIG_NAME, shards, 1)
        .process(cluster.getSolrClient());
    cluster.waitForActiveCollection(COLLECTION, shards, shards);
  }

  @Override
  void stop() throws Exception {
    try {
      if (cluster != null) {
        cluster.shutdown();
      }
    } finally {
      Directories.delete(baseDir);
    }
  }

  @Override
  public SolrClient client() {
    return cluster.getSolrClient();
  }

  @Override
  public String collection() {
    return COLLECTION;
  }
}
