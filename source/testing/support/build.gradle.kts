plugins {
    id("java-conventions")
}

dependencies {
    api(platform(libs.junit.bom))
    api("org.junit.jupiter:junit-jupiter-api")
    api(libs.solr.core)
    api(libs.solr.test.framework)
}

val solr9 by sourceSets.creating {
    java.srcDir("src/main/java")
}

java {
    registerFeature("solr9") {
        usingSourceSet(solr9)
    }
}

dependencies {
    "solr9Api"(platform(libs.junit.bom))
    "solr9Api"("org.junit.jupiter:junit-jupiter-api")
    "solr9Api"(libs.solr9.core)
    "solr9Api"(libs.solr9.test.framework)
}
