plugins {
    id("solr-plugin")
}

dependencies {
    testImplementation(libs.lucene.test.framework)
}
