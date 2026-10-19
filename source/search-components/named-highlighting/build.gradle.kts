plugins {
    id("solr-plugin")
}

dependencies {
    compileOnly(libs.lucene.highlighter)
    testImplementation(libs.lucene.highlighter)
}
