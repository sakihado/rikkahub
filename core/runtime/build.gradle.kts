plugins {
    `java-test-fixtures`
    id("rikkahub.kotlin.library")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":ai:engine"))
    implementation(libs.okhttp)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
