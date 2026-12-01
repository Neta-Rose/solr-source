plugins {
    id("solr-plugin")
}

val solr9 by sourceSets.creating {
    java.srcDir("src/main/java")
}

dependencies {
    implementation(libs.duckdb.jdbc)

    "solr9Implementation"(libs.duckdb.jdbc)
    "solr9CompileOnly"(libs.solr9.core)
}

tasks.named<JavaCompile>("compileSolr9Java") {
    options.release = 17
}

val solr9Jar by tasks.registering(Jar::class) {
    archiveClassifier = "solr9"
    from(solr9.output)
}

rootProject.tasks.named<Sync>("solr9PluginJars") {
    from(solr9Jar)
}
