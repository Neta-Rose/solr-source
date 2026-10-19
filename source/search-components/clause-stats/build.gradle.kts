plugins {
    id("solr-plugin")
    id("solr-benchmarks")
}

dependencies {
    testImplementation(libs.asm)
    jmh(project(":test-support"))
}

sourceSets.named("jmh") {
    resources.srcDir("src/integrationTest/resources")
}
