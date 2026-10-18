plugins {
    id("java-conventions")
}

dependencies {
    api(platform(libs.junit.bom))
    api("org.junit.jupiter:junit-jupiter-api")
    api(libs.solr.core)
    api(libs.solr.test.framework)
}
