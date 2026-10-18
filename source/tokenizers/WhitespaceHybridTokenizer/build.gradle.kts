plugins {
    id("solr-plugin")
}

// No `implementation` deps: lucene-core and lucene-analysis-common arrive on the compile classpath
// transitively via the compileOnly solr-core that the solr-plugin convention adds, already matching
// the platform's Lucene. Declaring them at runtime scope makes the convention plugin copy them into
// build/jars/dependencies, which the image drops into /opt/solr/lib -- shipping a second, pinned
// copy of Lucene alongside the one Solr already runs.
dependencies {
    testImplementation("org.apache.lucene:lucene-test-framework:10.3.2")
}
