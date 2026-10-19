plugins {
    id("me.champeau.jmh")
}

val libs = versionCatalogs.named("libs")

dependencies {
    "jmh"(libs.findLibrary("solr-core").get())
}

tasks.named("check") {
    dependsOn("jmhClasses")
}

jmh {
    jmhVersion = libs.findVersion("jmh").get().requiredVersion
    fork = 1
    warmupIterations = 3
    iterations = 5
    timeUnit = "ms"
    benchmarkMode = listOf("avgt")
}
