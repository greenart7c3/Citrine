// Architecture rules the compiler cannot check: which package may import what,
// the Context.citrine ratchet, and the shape of the service/database layers.
// Konsist reads the repository from the file system, so these run under
// `./gradlew test` (or `:architecture-tests:test`) without touching the app's
// test classpath. See docs/architecture.md for the target layering.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kt.lint)
    alias(libs.plugins.detekt)
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnit()
    maxHeapSize = "512m"
    // Track every Kotlin source file the Konsist tests inspect so the task
    // re-runs on source changes while staying up-to-date and cacheable otherwise.
    inputs.files(
        rootProject.fileTree("app/src") { include("**/*.kt") },
        rootProject.fileTree("tools") {
            include("**/src/**/*.kt")
            exclude("**/build/**")
        },
    ).withPropertyName("repoKotlinSources").withPathSensitivity(PathSensitivity.RELATIVE)
}

dependencies {
    testImplementation(libs.konsist)
    testImplementation(libs.junit)
}
