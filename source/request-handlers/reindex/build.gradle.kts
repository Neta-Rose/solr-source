plugins {
    id("solr-plugin")
}

dependencies {
    compileOnly(libs.solr.solrj.jetty)
    compileOnly(libs.jakarta.servlet.api)
    "integrationTestImplementation"(libs.solr.solrj.jetty)
}

tasks.named<Test>("integrationTest") {
    maxHeapSize = "3g"
}
