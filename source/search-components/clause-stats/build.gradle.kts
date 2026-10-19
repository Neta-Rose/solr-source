plugins {
    id("solr-plugin")
    id("solr-benchmarks")
}

dependencies {
    testImplementation(libs.asm)
}
