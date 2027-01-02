plugins {
    id("rikkahub.android.library")
}

android { namespace = "me.rerere.rikkahub.acp" }

kotlin { compilerOptions.optIn.add("kotlin.time.ExperimentalTime") }

dependencies {
    api(project(":core:runtime"))
    implementation(project(":workspace"))
    testImplementation(libs.junit)
}
