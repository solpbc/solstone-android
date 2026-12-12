import org.gradle.process.ExecOperations
import javax.inject.Inject

plugins {
    id("com.android.library")
}

android {
    namespace = "app.solstone.platform.rust"
    compileSdk = 35
    ndkVersion = "30.0.16248370"

    sourceSets.getByName("main").assets.srcDir(rootProject.file("Rust/notices"))

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

}

abstract class BuildRust @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:OutputDirectory abstract val libraries: DirectoryProperty
    @get:Internal abstract val ndk: DirectoryProperty
    @get:Internal abstract val script: RegularFileProperty

    @TaskAction fun link() {
        exec.exec {
            commandLine("bash", script.get().asFile, "android", libraries.get().asFile, ndk.get().asFile)
        }
    }
}

// All variants use the same optimized library. Keep the symbols outside the APK.
val sdk = androidComponents.sdkComponents.sdkDirectory
val pinnedNdk = android.ndkVersion
val buildRust = tasks.register<BuildRust>("buildRust") {
    script.set(rootProject.layout.projectDirectory.file("Rust/build.sh"))
    inputs.files(rootProject.fileTree("Rust") { exclude("build/**") }, rootProject.fileTree("vendor"))
    inputs.property("ndkVersion", pinnedNdk)
    ndk.set(sdk.map { it.dir("ndk/$pinnedNdk") })
    libraries.set(layout.buildDirectory.dir("generated/rust/jniLibs"))
}

androidComponents.onVariants { variant ->
    variant.sources.jniLibs!!.addGeneratedSourceDirectory(buildRust, BuildRust::libraries)
}
