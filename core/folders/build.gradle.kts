plugins {
    `java-library`
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:sources"))
    implementation(project(":core:pl"))
    testImplementation(kotlin("test"))
}

val hostLibraries = layout.buildDirectory.dir("rust/host")
val hostRust = tasks.register<Exec>("hostRust") {
    inputs.files(rootProject.fileTree("Rust") { exclude("build/**") }, rootProject.fileTree("vendor"))
    outputs.dir(hostLibraries)
    commandLine("bash", rootProject.file("Rust/build.sh"), "host", hostLibraries.get().asFile, System.getProperty("java.home"))
}

tasks.test {
    dependsOn(hostRust)
    inputs.dir(hostLibraries)
    systemProperty("java.library.path", hostLibraries.get().asFile)
}
