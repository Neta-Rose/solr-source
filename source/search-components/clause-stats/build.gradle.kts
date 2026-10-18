plugins {
    id("solr-plugin")
}

// solr-core is already on the compile classpath as compileOnly via the solr-plugin convention,
// and it brings lucene-core / lucene-analysis-common transitively at the matching version. Nothing
// here may use `implementation`: the convention plugin copies runtimeClasspath into
// build/jars/dependencies, which the image drops into /opt/solr/lib, so a runtime-scoped
// dependency ships a second copy of a library Solr already provides.
dependencies {
    testImplementation("org.apache.solr:solr-test-framework:${property("solrVersion")}")
    // Test-only, never shipped: ScorerHotPathTest asserts against the compiled score() bytecode,
    // which is the only reliable way to prove the hot path took no lock and touched no atomic.
    testImplementation("org.ow2.asm:asm:9.7")
}

// Solr's test framework locates a Solr *source checkout* by walking up from `tests.src.home` until
// it finds solr/test-framework/build.gradle, and NPEs when it reaches the filesystem root. That is
// fine inside the Solr repo and fatal for an out-of-tree plugin, so synthesise the markers it looks
// for. Nothing reads these files; only their existence matters.
val solrTestHome = layout.buildDirectory.dir("solr-test-home")

val prepareSolrTestHome by tasks.registering {
    val target = solrTestHome
    val conf = layout.projectDirectory.dir("src/test/resources/solr/collection1/conf")
    outputs.dir(target)
    inputs.dir(conf)
    doLast {
        val root = target.get().asFile
        root.resolve("solr/test-framework").mkdirs()
        root.resolve("solr/test-framework/build.gradle")
            .writeText("// stub: marks the source home for org.apache.solr.util.ExternalPaths\n")
        // ExternalPaths.DEFAULT_CONFIGSET points here; give it a real configset so anything that
        // reaches for it gets the module's own test config rather than a missing directory.
        val defaultConf = root.resolve("solr/server/solr/configsets/_default/conf")
        defaultConf.mkdirs()
        conf.asFile.listFiles()?.forEach { it.copyTo(defaultConf.resolve(it.name), overwrite = true) }
    }
}

tasks.withType<Test>().configureEach {
    dependsOn(prepareSolrTestHome)
    useJUnit()
    systemProperty("tests.src.home", solrTestHome.get().asFile.absolutePath)
    // Solr's test framework reaches deep into the JDK; these are the accesses it needs on 21.
    jvmArgs(
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-opens=java.base/java.util=ALL-UNNAMED",
        "--add-opens=java.base/java.nio=ALL-UNNAMED",
        "-Djava.security.egd=file:/dev/./urandom",
    )
}
