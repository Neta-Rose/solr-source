pluginManagement {
    includeBuild("gradle/build-logic")
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
    }
}

rootProject.name = "solr-plugins"

val testing = rootDir.resolve("source/testing")

mapOf("test-support" to "support", "deployment-tests" to "deployment").forEach { (name, dir) ->
    include(name)
    project(":$name").projectDir = testing.resolve(dir)
}

val pluginProjects =
    rootDir.resolve("source").walkTopDown()
        .onEnter { it != testing }
        .filter { it.resolve("build.gradle.kts").isFile }
        .map { dir ->
            include(dir.name)
            project(":${dir.name}").projectDir = dir
            ":${dir.name}"
        }
        .toList()

gradle.extra["pluginProjects"] = pluginProjects
