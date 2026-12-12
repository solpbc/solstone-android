import org.gradle.process.ExecOperations
import javax.inject.Inject

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.solstone.platform.folders"
    compileSdk = 35
    ndkVersion = "30.0.16248370"

    sourceSets.getByName("main").assets.srcDir(rootProject.file("Rust/notices"))

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    testOptions {
        targetSdk = 35
        managedDevices {
            localDevices {
                create("pixel5api35") {
                    device = "Pixel 5"
                    apiLevel = 35
                    systemImageSource = "google_apis"
                }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    api(project(":core:folders"))
    api(project(":platform:folder-sync"))
    implementation(project(":core:screenshots"))
    implementation(project(":core:observer"))
    implementation(project(":core:model"))
    implementation(project(":core:sources"))
    implementation(project(":core:pl"))

    testImplementation(kotlin("test"))
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:core:1.5.0")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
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
