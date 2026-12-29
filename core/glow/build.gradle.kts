plugins {
    `java-library`
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core:json"))
    implementation(project(":core:segment"))
    testImplementation(kotlin("test"))
}
