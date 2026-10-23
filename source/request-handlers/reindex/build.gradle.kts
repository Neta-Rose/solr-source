plugins {
    id("solr-plugin")
}

sourceSets.main {
    java.srcDir("src/solr10/java")
}

val solr9 by sourceSets.creating {
    java.srcDirs("src/main/java", "src/solr9/java")
}

val integrationTestSolr9 by sourceSets.creating {
    java.srcDir("src/integrationTest/java")
    resources.srcDir("src/integrationTest/resources")
    compileClasspath += solr9.output
    runtimeClasspath += solr9.output
}

dependencies {
    compileOnly(libs.lombok)
    annotationProcessor(libs.lombok)
    compileOnly(libs.solr.solrj.jetty)
    compileOnly(libs.lucene.misc)
    compileOnly(libs.jakarta.servlet.api)
    "integrationTestImplementation"(libs.solr.solrj.jetty)

    "solr9CompileOnly"(libs.lombok)
    "solr9AnnotationProcessor"(libs.lombok)
    "solr9CompileOnly"(libs.solr9.core)
    "solr9CompileOnly"(libs.lucene9.misc)
    "solr9CompileOnly"(libs.javax.servlet.api)

    "integrationTestSolr9Implementation"(platform(libs.junit.bom))
    "integrationTestSolr9Implementation"("org.junit.jupiter:junit-jupiter")
    "integrationTestSolr9RuntimeOnly"("org.junit.platform:junit-platform-launcher")
    "integrationTestSolr9Implementation"(project(":test-support")) {
        capabilities { requireFeature("solr9") }
    }
    "integrationTestSolr9Implementation"(libs.assertj.core)
    "integrationTestSolr9Implementation"(libs.jqwik)
}

tasks.named<JavaCompile>("compileSolr9Java") {
    options.release = 17
}

tasks.named<Test>("integrationTest") {
    maxHeapSize = "3g"
}

val solr9TestRuns = listOf(libs.versions.solr9.asProvider(), libs.versions.solr9.latest).map { solr ->
    val version = solr.get()
    val runtime = configurations["integrationTestSolr9RuntimeClasspath"].copyRecursive().apply {
        resolutionStrategy.eachDependency {
            if (requested.group == "org.apache.solr") useVersion(version)
        }
    }
    tasks.register<Test>("integrationTestOnSolr$version") {
        description = "Runs the integration tests against Solr $version."
        group = "verification"
        testClassesDirs = integrationTestSolr9.output.classesDirs
        classpath = integrationTestSolr9.output + solr9.output + runtime
        useJUnitPlatform()
        maxHeapSize = "3g"
        shouldRunAfter(tasks.named("integrationTest"))
        jvmArgs("-Djava.security.egd=file:/dev/./urandom")
        systemProperty("jqwik.database", layout.buildDirectory.file("jqwik-database").get().asFile.path)
        testLogging {
            events("failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }
}

val solr9Jar by tasks.registering(Jar::class) {
    archiveClassifier = "solr9"
    from(solr9.output)
}

tasks.named("check") {
    dependsOn(solr9TestRuns)
}

tasks.named("assemble") {
    dependsOn(solr9Jar)
}
