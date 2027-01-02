plugins {
    id("rikkahub.android.library")
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "me.rerere.rikkahub.tools"
}

kotlin {
    compilerOptions.optIn.addAll("kotlin.uuid.ExperimentalUuidApi", "kotlin.time.ExperimentalTime")
}

dependencies {
    implementation(project(":core:runtime"))
    implementation(project(":workspace"))
    implementation(project(":search"))
    implementation(libs.diffutils)
    implementation(libs.modelcontextprotocol.kotlin.sdk)
    implementation(libs.snakeyaml)
    implementation(libs.androidx.lifecycle.process)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
