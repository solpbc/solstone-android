plugins {
    `java-library`
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(project(":core:i18n"))
    api(project(":core:identity"))
    api(project(":core:json"))
    implementation(project(":core:crypto"))
    implementation(project(":core:phone-rust"))
    api(project(":core:diagnostics"))
    testImplementation(kotlin("test"))
}
