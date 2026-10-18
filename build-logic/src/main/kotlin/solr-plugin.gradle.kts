plugins {
    id("java-conventions")
    `jvm-test-suite`
}

val libs = versionCatalogs.named("libs")
fun lib(alias: String) = libs.findLibrary(alias).get()
fun version(alias: String) = libs.findVersion(alias).get().requiredVersion

dependencies {
    compileOnly(lib("solr-core"))
}

testing {
    suites {
        withType<JvmTestSuite>().configureEach {
            useJUnitJupiter(version("junit"))
            dependencies {
                implementation(project())
                implementation(project(":test-support"))
                implementation(lib("solr-core"))
                implementation(lib("assertj-core"))
                implementation(lib("jqwik"))
            }
            targets.configureEach {
                testTask.configure {
                    jvmArgs("-Djava.security.egd=file:/dev/./urandom")
                    systemProperty("jqwik.database", layout.buildDirectory.file("jqwik-database").get().asFile.path)
                    testLogging {
                        events("failed")
                        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                    }
                }
            }
        }

        register<JvmTestSuite>("integrationTest") {
            targets.configureEach {
                testTask.configure {
                    shouldRunAfter(tasks.named("test"))
                    maxHeapSize = "1g"
                }
            }
        }
    }
}

tasks.named("check") {
    dependsOn(testing.suites.named("integrationTest"))
}

val collectPluginJars by tasks.registering(Copy::class) {
    from(tasks.named("jar"))
    from(configurations.named("runtimeClasspath"))
    into(rootProject.layout.buildDirectory.dir("jars"))
}

tasks.named("assemble") {
    dependsOn(collectPluginJars)
}
