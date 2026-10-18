plugins {
    id("java-conventions")
}

val configSets = rootProject.layout.projectDirectory.dir("configs")

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation(project(":test-support"))
    testImplementation(libs.assertj.core)
    rootDir.resolve("source").walkTopDown()
        .filter { it.resolve("build.gradle.kts").isFile }
        .forEach { testRuntimeOnly(project(":${it.name}")) }
}

tasks.test {
    useJUnitPlatform()
    inputs.dir(configSets)
    systemProperty("configs.dir", configSets.asFile.absolutePath)
}
