import java.util.zip.ZipFile
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

abstract class GenerateSolstoneGateBuildReceipt : DefaultTask() {
    @get:Input
    abstract val sourceCommit: Property<String>

    @get:Input
    abstract val driverContractVersion: Property<Int>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val receipt = """
            {"schema_version":1,"source_commit":"${sourceCommit.get()}","variant":"realDebug","driver_contract_version":${driverContractVersion.get()}}
        """.trimIndent() + "\n"
        val directory = outputDirectory.get().asFile
        directory.mkdirs()
        directory.resolve("solstone-android-gate-build-receipt.json").writeText(receipt)
    }
}

val gateReceiptAppDir = layout.buildDirectory.dir("generated/solstoneGateReceipt/realDebug/assets")
val gateReceiptTestDir = layout.buildDirectory.dir("generated/solstoneGateReceipt/androidTest/assets")
val gateDriverContractVersion = Regex(
    """const val SPL_GATE_DRIVER_CONTRACT_VERSION = (\d+)""",
).find(
    rootProject.file(
        "core/gate/src/main/kotlin/app/solstone/core/gate/GateAction.kt",
    ).readText(),
)?.groupValues?.get(1)?.toIntOrNull()
    ?: error("could not derive SPL gate driver contract version from GateAction.kt")
val gateSourceCommit = providers.environmentVariable("GATE_SOURCE_COMMIT")
    .map(String::trim)
    .filter { it.isNotEmpty() }
    .orElse(
        providers.exec {
            commandLine("git", "rev-parse", "HEAD")
        }.standardOutput.asText.map(String::trim),
    )
    .map { sourceCommit ->
        check(sourceCommit.matches(Regex("[0-9a-fA-F]{40}"))) {
            "GATE_SOURCE_COMMIT must be a full 40-character hexadecimal commit SHA"
        }
        sourceCommit
    }
val generateSolstoneGateBuildReceipt = tasks.register<GenerateSolstoneGateBuildReceipt>(
    "generateSolstoneGateBuildReceipt",
) {
    sourceCommit.set(gateSourceCommit)
    driverContractVersion.set(gateDriverContractVersion)
    outputDirectory.set(gateReceiptAppDir)
}
val generateSolstoneGateAndroidTestBuildReceipt = tasks.register<GenerateSolstoneGateBuildReceipt>(
    "generateSolstoneGateAndroidTestBuildReceipt",
) {
    sourceCommit.set(gateSourceCommit)
    driverContractVersion.set(gateDriverContractVersion)
    outputDirectory.set(gateReceiptTestDir)
}

android {
    namespace = "app.solstone.observer.phone"
    compileSdk = 36
    sourceSets.getByName("main").res.srcDir(rootProject.file("i18n/generated/push-locales/res"))

    sourceSets.getByName("main").res.srcDir(rootProject.file("i18n/generated/phone-native-aliases/res"))

    androidResources {
        localeFilters += rootProject.file("i18n/generated/android/android-phone").listFiles()!!
            .filter { it.isDirectory && it.name.startsWith("values-") }.map { it.name.removePrefix("values-") }
        localeFilters += rootProject.file("i18n/generated/push-locales/res").listFiles()!!
            .filter { it.isDirectory && it.name.startsWith("values-") }.map { it.name.removePrefix("values-") }
        generateLocaleConfig = false
    }

    defaultConfig {
        applicationId = "app.solstone.observer.phone"
        buildConfigField("boolean", "GLOW", "true")
        minSdk = 26
        targetSdk = 36
        versionCode = 138
        versionName = "2.1.85"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The launch age check (Google Play Age Signals). ON for every build, release included:
        // at launch the app asks the store whether a law requires the check, and asks for an age
        // range only where one does.
        // -Psolstone.ageSignalCheck=false builds it off, where the app never asks the store and
        // behaves exactly as without it.
        buildConfigField(
            "boolean",
            "AGE_SIGNAL_CHECK",
            providers.gradleProperty("solstone.ageSignalCheck").getOrElse("true").toBooleanStrict().toString(),
        )
    }

    sourceSets {
        named("main") {
            assets.srcDir(rootProject.file("contracts/push-i18n/production"))
        }
        named("androidTest") {
            assets.srcDir(rootProject.file("contracts/push-i18n/cases"))
            assets.srcDir(rootProject.file("core/observer/src/test/resources/glow"))
        }
    }

    signingConfigs {
        // Release signing via the Play upload keystore, ingested from the
        // environment (never hard-coded). Configured only when the keystore env
        // var is present, so debug builds and keystore-less machines (the CI /
        // pure-JVM gate) are unaffected and release stays unsigned there.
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
            buildConfigField("boolean", "PUSH_REGISTRATION", "true")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
            buildConfigField("boolean", "PUSH_REGISTRATION", "true") // the owner turns it on per device; off until they do.
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        checkDependencies = true
        baseline = file("lint-baseline.xml")
    }

    flavorDimensions += "mode"
    productFlavors {
        create("mock") {
            dimension = "mode"
        }
        create("real") {
            dimension = "mode"
        }
    }

    testOptions {
        // Same runner setting as formfactor:phone. This module's Espresso
        // tests need the activity window to hold focus.
        animationsDisabled = true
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

}

androidComponents {
    onVariants(selector().withName("realDebug")) { variant ->
        // AGP owns both generated-asset dependencies and invalidation. The app and its
        // instrumentation APK have independent merge chains, so register each explicitly.
        variant.sources.assets?.addGeneratedSourceDirectory(
            generateSolstoneGateBuildReceipt,
            GenerateSolstoneGateBuildReceipt::outputDirectory,
        )
        requireNotNull(variant.androidTest) { "realDebug Android test component is missing" }
            .sources.assets?.addGeneratedSourceDirectory(
                generateSolstoneGateAndroidTestBuildReceipt,
                GenerateSolstoneGateBuildReceipt::outputDirectory,
            )
    }
}

tasks.register("verifySolstoneGateBuildReceipts") {
    group = "verification"
    description = "Verifies the gate receipt is exact in realDebug and absent from mock/release APKs."
    dependsOn(
        "assembleRealDebug",
        "assembleRealDebugAndroidTest",
        "assembleMockDebug",
        "assembleMockDebugAndroidTest",
        "assembleRealRelease",
    )
    inputs.property("sourceCommit", gateSourceCommit)
    inputs.property("driverContractVersion", gateDriverContractVersion)
    doLast {
        val expected = """
            {"schema_version":1,"source_commit":"${gateSourceCommit.get()}","variant":"realDebug","driver_contract_version":$gateDriverContractVersion}
        """.trimIndent() + "\n"
        val apks = listOf(
            layout.buildDirectory.file("outputs/apk/real/debug/phone-real-debug.apk").get().asFile,
            layout.buildDirectory.file(
                "outputs/apk/androidTest/real/debug/phone-real-debug-androidTest.apk",
            ).get().asFile,
        )
        apks.forEach { apk ->
            ZipFile(apk).use { zip ->
                val entry = requireNotNull(
                    zip.getEntry("assets/solstone-android-gate-build-receipt.json"),
                ) { "missing gate receipt in $apk" }
                val actual = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                check(actual == expected) { "gate receipt mismatch in $apk" }
            }
        }
        val nonGateApks = listOf(
            layout.buildDirectory.file("outputs/apk/mock/debug/phone-mock-debug.apk").get().asFile,
            layout.buildDirectory.file(
                "outputs/apk/androidTest/mock/debug/phone-mock-debug-androidTest.apk",
            ).get().asFile,
        ) + layout.buildDirectory.dir("outputs/apk/real/release").get().asFile
            .listFiles { file -> file.extension == "apk" }
            .orEmpty()
        check(nonGateApks.size >= 3) { "mock or release APK missing from gate-receipt verification" }
        nonGateApks.forEach { apk ->
            ZipFile(apk).use { zip ->
                check(zip.getEntry("assets/solstone-android-gate-build-receipt.json") == null) {
                    "non-gate APK contains a realDebug gate receipt: $apk"
                }
            }
        }
    }
}

tasks.register("verifyJournalWebHostContractAsset") {
    group = "verification"
    dependsOn("assembleRealDebug")
    doLast {
        val apk = layout.buildDirectory
            .file("outputs/apk/real/debug/phone-real-debug.apk")
            .get()
            .asFile
        val expectedAssets = listOf(
            "assets/journal-web-host/host-contract.json" to file("src/main/assets/journal-web-host/host-contract.json").readBytes(),
            "assets/journal-web-host/export-host-contract.json" to file("src/main/assets/journal-web-host/export-host-contract.json").readBytes(),
            "assets/journal-web-host/tile-host-contract.json" to file("src/main/assets/journal-web-host/tile-host-contract.json").readBytes(),
            "assets/journal-web-host/back-host-contract.json" to file("src/main/assets/journal-web-host/back-host-contract.json").readBytes(),
        )
        ZipFile(apk).use { zip ->
            for ((assetPath, source) in expectedAssets) {
                val entry = requireNotNull(zip.getEntry(assetPath)) {
                    "missing journal web host contract asset $assetPath in $apk"
                }
                val actual = zip.getInputStream(entry).use { it.readBytes() }
                check(actual.contentEquals(source)) { "journal web host contract asset mismatch ($assetPath) in $apk" }
            }
        }
    }
}

tasks.register("checkPushPresentationPackaging") {
    group = "verification"
    description = "Verifies push presentation assets and absence of test/en-GB strings in the realDebug and " +
        "realRelease APKs, and that resource shrinking keeps every push presentation resource in release."
    dependsOn("assembleRealDebug", "assembleRealRelease")
    doLast {
        val debugApk = layout.buildDirectory
            .file("outputs/apk/real/debug/phone-real-debug.apk")
            .get()
            .asFile
        if (!debugApk.exists()) {
            throw GradleException("phone-real-debug.apk not found at ${debugApk.absolutePath}")
        }
        val releaseApks = layout.buildDirectory.dir("outputs/apk/real/release").get().asFile
            .listFiles { file -> file.extension == "apk" }
            .orEmpty()
        if (releaseApks.isEmpty()) {
            throw GradleException("realRelease APK missing from push presentation packaging check")
        }

        val sdkDir = extensions.findByType(com.android.build.gradle.BaseExtension::class.java)?.sdkDirectory
            ?: System.getenv("ANDROID_HOME")?.let { File(it) }
            ?: System.getenv("ANDROID_SDK_ROOT")?.let { File(it) }
            ?: throw GradleException("No Android SDK found: set ANDROID_HOME or sdk.dir in local.properties")
        val buildToolsDir = File(sdkDir, "build-tools")
        val aaptBinary = buildToolsDir.listFiles()
            ?.sortedByDescending { it.name }
            ?.map { File(it, "aapt2") }
            ?.firstOrNull { it.canExecute() }
            ?: buildToolsDir.listFiles()
                ?.sortedByDescending { it.name }
                ?.map { File(it, "aapt") }
                ?.firstOrNull { it.canExecute() }
            ?: throw GradleException("aapt/aapt2 binary not found under ${buildToolsDir.absolutePath}")

        // Returns the push presentation resources (type/name) the APK carries.
        fun checkApk(apk: File): Set<String> {
            ZipFile(apk).use { zip ->
                val entries = zip.entries().asSequence().map { it.name }.toList()
                if (entries.none { it == "assets/ir.json" }) {
                    throw GradleException("assets/ir.json is missing in ${apk.name}")
                }
                val forbidden = entries.filter {
                    it.contains("en-GB.ftl") || it.contains("en-rGB") || it.contains("values-en-rGB") ||
                        it.contains("translations/") || it.endsWith(".ftl")
                }
                if (forbidden.isNotEmpty()) {
                    throw GradleException("Forbidden push localization entries found in ${apk.name}: $forbidden")
                }
            }

            fun runDump(subcommand: String): String {
                val cmd = listOf(aaptBinary.absolutePath, "dump", subcommand, apk.absolutePath)
                val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exitCode = process.waitFor()
                if (exitCode != 0) {
                    throw GradleException("Failed to run ${aaptBinary.name} dump $subcommand (exit $exitCode): $output")
                }
                return output
            }

            val resourceDump = runDump("resources")
            val stringDump = runDump("strings")

            if (stringDump.contains("[test]") || resourceDump.contains("[test]")) {
                throw GradleException("Found forbidden '[test]' in ${apk.name} resources")
            }

            val pushDump = resourceDump.split("resource ").filter { it.contains("m70757368") }.joinToString("\n")
            if (pushDump.isEmpty()) {
                throw GradleException("No push presentation resources (m70757368...) found in ${apk.name}")
            }
            if (pushDump.contains("en-rGB") || pushDump.contains("en-GB")) {
                throw GradleException("Found forbidden 'en-rGB' in push presentation resources of ${apk.name}")
            }
            // The renderer reads this string to choose the language. Without a language's copy, its pushes show in English.
            val localeDump = resourceDump.split("resource ").firstOrNull { it.contains("string/push_catalog_locale") }
                ?: throw GradleException("push_catalog_locale missing from ${apk.name}")
            for (qualifier in listOf("de", "en-rUS", "es-r419", "fr", "hi", "in", "it", "ja", "ko", "mr", "my", "pt-rBR", "te", "th", "b+zh+Hans")) {
                if (!localeDump.contains("($qualifier)")) {
                    throw GradleException("Expected '$qualifier' configuration missing from push_catalog_locale of ${apk.name}")
                }
                if (!pushDump.contains("($qualifier)")) {
                    throw GradleException("Expected '$qualifier' configuration missing from push presentation resources of ${apk.name}")
                }
            }
            return Regex("""\b(string|plurals)/(m70757368[0-9a-z_]*)""").findAll(resourceDump)
                .map { "${it.groupValues[1]}/${it.groupValues[2]}" }
                .toSet()
        }

        val debugPush = checkApk(debugApk)
        releaseApks.forEach { releaseApk ->
            val releasePush = checkApk(releaseApk)
            // The renderer looks these up by name, so the release resource shrinker cannot see them used.
            val stripped = debugPush - releasePush
            if (stripped.isNotEmpty()) {
                throw GradleException("Resource shrinking removed push presentation resources from ${releaseApk.name}: $stripped")
            }
            logger.lifecycle("checkPushPresentationPackaging: ${releasePush.size} push presentation resources in ${releaseApk.name}")
        }
    }
}

tasks.matching { it.name == "compileRealReleaseKotlin" }.configureEach {
    doLast {
        val buildConfigDir = layout.buildDirectory.dir("generated/source/buildConfig").get().asFile
        val buildConfigFile = buildConfigDir.walkTopDown().firstOrNull {
            it.name == "BuildConfig.java" && it.absolutePath.contains("release")
        } ?: throw GradleException("Generated BuildConfig.java not found in ${buildConfigDir.absolutePath}")
        val text = buildConfigFile.readText()
        if (!text.contains("public static final boolean PUSH_REGISTRATION = true;")) {
            throw GradleException("realRelease BuildConfig must have PUSH_REGISTRATION = true, found:\n$text")
        }
    }
}

dependencies {
    implementation("org.commonmark:commonmark:0.33.0")
    implementation("com.squareup.okio:okio:3.6.0")
    api(project(":core:i18n"))
    implementation(project(":platform:audio"))
    implementation(project(":apps:observer-scaffold"))
    implementation(project(":core:diagnostics"))
    implementation(project(":core:sources"))
    implementation(project(":core:spool"))
    implementation(project(":core:pl"))
    implementation(project(":core:identity"))
    implementation(project(":platform:identity-file"))
    implementation(project(":platform:pl-transport-conscrypt"))
    implementation(project(":platform:work"))
    implementation(project(":platform:persistence-room"))
    implementation(project(":platform:calendar"))
    implementation(project(":platform:obsidian"))
    implementation(project(":platform:screenshots"))
    implementation(project(":core:phone-rust"))
    implementation(project(":platform:phone-rust"))
    implementation(project(":platform:folders"))
    implementation(project(":core:screenshots"))
    implementation(project(":core:folders"))
    implementation(project(":core:exif"))
    implementation(project(":core:glow"))
    implementation(project(":core:import-client"))
    implementation(project(":core:observer"))
    implementation(project(":formfactor:phone"))
    implementation(project(":harness"))
    implementation(project(":core:watch-courier"))
    implementation(project(":platform:wearable")) {
        exclude(group = "androidx.fragment", module = "fragment")
    }
    implementation(project(":platform:garmin"))
    implementation(project(":platform:tile-host"))
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.browser:browser:1.9.0")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation("androidx.compose.ui:ui:1.10.6")
    implementation("androidx.glance:glance-appwidget:1.1.1")
    implementation("org.unifiedpush.android:connector:3.3.5")
    implementation("org.unifiedpush.android:embedded-fcm-distributor:3.1.0")
    // Same exclusion as :platform:wearable: Play services' basement would bring back a Fragment
    // release the activity result APIs in this app refuse.
    implementation("com.google.android.play:age-signals:0.0.6") {
        exclude(group = "androidx.fragment", module = "fragment")
    }

    testImplementation(kotlin("test"))

    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:core:1.5.0")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test:rules:1.5.0")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.10.6")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.0")
    androidTestImplementation("androidx.glance:glance-appwidget-testing:1.1.1")
    androidTestImplementation(project(":harness"))
    androidTestImplementation(project(":core:diagnostics"))
    androidTestImplementation(project(":core:identity"))
    androidTestImplementation(project(":core:gate"))
    androidTestImplementation(project(":core:import-client"))
    androidTestImplementation(project(":core:observer"))
    androidTestImplementation(project(":core:crypto"))
    androidTestImplementation(project(":core:pl"))
    androidTestImplementation(project(":platform:camera-still"))
    androidTestImplementation(project(":platform:fgs"))
    androidTestImplementation(project(":platform:persistence-room"))
    androidTestImplementation(project(":platform:pl-transport-conscrypt"))
    androidTestImplementation(project(":platform:identity-file"))
    androidTestImplementation(project(":platform:work"))
    androidTestImplementation(project(":testing"))
}
