import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.solstone.observer.wear"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.solstone.observer.phone"
        minSdk = 30
        targetSdk = 36
        versionCode = 69
        versionName = "1.0.9"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    sourceSets {
        getByName("main") {
            java.srcDir(rootProject.file("vendor/smile/library/src/main/java"))
            res.srcDir(rootProject.file("i18n/generated/android/android-wear"))
            res.srcDir(rootProject.file("i18n/previews/res"))
            java.srcDir(rootProject.file("i18n/generated/kotlin"))
        }
        getByName("test").java.srcDir(rootProject.file("i18n/generated/test"))
        getByName("androidTest").java.srcDir(rootProject.file("i18n/generated/test"))
    }
    androidResources {
        localeFilters += rootProject.file("i18n/generated/android/android-wear").listFiles()!!
            .filter { it.isDirectory && it.name.startsWith("values-") }
            .map { it.name.removePrefix("values-") }
    }

    signingConfigs {
        System.getenv("ANDROID_UPLOAD_KEYSTORE")?.let { storePath ->
            create("release") {
                storeFile = file(storePath)
                storePassword = System.getenv("ANDROID_UPLOAD_KEYSTORE_PASS")
                keyAlias = System.getenv("ANDROID_UPLOAD_KEY_ALIAS") ?: "upload"
                keyPassword = System.getenv("ANDROID_UPLOAD_KEY_PASS")
                    ?: System.getenv("ANDROID_UPLOAD_KEYSTORE_PASS")
            }
        }
    }

    buildTypes {
        debug {
        }
        release {
            isMinifyEnabled = true
            proguardFiles(rootProject.file("vendor/smile/library/consumer-rules.pro"))
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        checkDependencies = true
    }

    testOptions {
        managedDevices {
            localDevices {
                create("wearRoundApi34") {
                    device = "Wear OS Large Round"
                    apiLevel = 34
                    systemImageSource = "android-wear"
                }
            }
        }
    }
}

dependencies {
    implementation("androidx.wear:wear:1.4.0")
    implementation("androidx.wear:wear-ongoing:1.1.0")
    implementation("androidx.concurrent:concurrent-futures:1.3.0")
    implementation("androidx.wear.tiles:tiles:1.6.2")
    implementation("androidx.wear.protolayout:protolayout:1.4.2")
    implementation("androidx.wear.watchface:watchface-complications-data-source-ktx:1.3.0")

    implementation(project(":core:i18n"))
    implementation(project(":core:observer"))
    implementation(project(":core:watch-courier"))
    implementation(project(":core:segment"))
    implementation(project(":platform:audio"))
    implementation(project(":platform:wearable"))
    implementation("androidx.work:work-runtime:2.9.1")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity:1.12.4")

    testImplementation("junit:junit:4.13.2")
    testImplementation(kotlin("test"))

    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:core:1.5.0")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test:rules:1.5.0")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
}

val sdk = androidComponents.sdkComponents.sdkDirectory
val smileJni = layout.buildDirectory.dir("generated/smile/jniLibs")
val buildSmile = tasks.register<Exec>("buildSmile") {
    inputs.files(rootProject.fileTree("vendor/smile"), file("smile.sh"))
    outputs.dir(smileJni)
    commandLine("bash", file("smile.sh"), smileJni.get().asFile, sdk.get().dir("ndk/30.0.16248370").asFile)
}
android.sourceSets.getByName("main").jniLibs.srcDir(files(smileJni).builtBy(buildSmile))
// A source directory alone does not order the native build before the merge on a clean tree.
tasks.named("preBuild") { dependsOn(buildSmile) }

tasks.register("checkSunZonePointsPackaging") {
    group = "verification"
    description = "Verifies sun-zone-points.json is packaged from :core:watch-courier classpath resources " +
        "and not duplicated in assets in both debug and release Wear APKs."
    dependsOn("assembleDebug", "assembleRelease")
    doLast {
        val sourceBytes = rootProject.file("core/watch-courier/src/main/resources/sun-zone-points.json").readBytes()
        val debugApk = layout.buildDirectory.file("outputs/apk/debug/wear-debug.apk").get().asFile
        if (!debugApk.isFile) {
            throw GradleException("wear-debug.apk not found at ${debugApk.absolutePath}")
        }
        val releaseApks = layout.buildDirectory.dir("outputs/apk/release").get().asFile
            .listFiles { file -> file.isFile && file.extension == "apk" }
            .orEmpty()
        if (releaseApks.isEmpty()) {
            throw GradleException("release APK missing from sun-zone-points.json packaging check")
        }
        (listOf(debugApk) + releaseApks).forEach { apk ->
            ZipFile(apk).use { zip ->
                val resourceEntry = zip.getEntry("sun-zone-points.json")
                    ?: throw GradleException("sun-zone-points.json classpath resource missing from ${apk.name}")
                val actualBytes = zip.getInputStream(resourceEntry).use { it.readBytes() }
                if (!actualBytes.contentEquals(sourceBytes)) {
                    throw GradleException("sun-zone-points.json bytes differ from canonical resource in ${apk.name}")
                }
                if (zip.getEntry("assets/sun-zone-points.json") != null) {
                    throw GradleException("duplicate assets/sun-zone-points.json found in ${apk.name}")
                }
            }
        }
    }
}
