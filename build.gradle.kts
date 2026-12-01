plugins {
    base
}

allprojects {
    group = "com.example.solr"
    version = rootProject.providers.gradleProperty("version").get()
}

@Suppress("UNCHECKED_CAST")
val pluginProjects = gradle.extra["pluginProjects"] as List<String>

val solrPlugins by configurations.registering {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    }
}

dependencies {
    pluginProjects.forEach { solrPlugins(project(it)) }
}

val pluginJars by tasks.registering(Sync::class) {
    from(solrPlugins)
    into(layout.buildDirectory.dir("jars"))
}

val solr9PluginJars by tasks.registering(Sync::class) {
    description = "Solr 9 builds of the plugins that have one, with the plugins' runtime dependencies."
    from(solrPlugins.map { plugins ->
        plugins.incoming.artifactView { componentFilter { it !is ProjectComponentIdentifier } }.files
    })
    into(layout.buildDirectory.dir("jars-solr9"))
}

tasks.named("assemble") {
    dependsOn(pluginJars, solr9PluginJars)
}
