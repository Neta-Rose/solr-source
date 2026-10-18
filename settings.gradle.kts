rootProject.name = "solr-source"

rootDir.resolve("source").walkTopDown()
    .filter { it.isDirectory }
    .filter { dir -> dir.resolve("build.gradle.kts").exists() || dir.resolve("build.gradle").exists() }
    .forEach { dir ->
        val path = dir.relativeTo(rootDir).invariantSeparatorsPath.replace("/", ":")
        include(path)
    }