plugins {
    id("rikkahub.kotlin.library")
}

dependencies {
    api(project(":ai:engine"))
    testImplementation(libs.junit)
}
