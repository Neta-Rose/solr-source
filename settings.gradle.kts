pluginManagement {
    includeBuild("build-logic")
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
    }
}

rootProject.name = "solr-plugins"

include("test-support", "deployment-tests")

rootDir.resolve("source").walkTopDown()
    .filter { it.resolve("build.gradle.kts").isFile }
    .forEach { dir ->
        include(dir.name)
        project(":${dir.name}").projectDir = dir
    }
