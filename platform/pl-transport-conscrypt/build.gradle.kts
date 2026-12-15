plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.solstone.platform.pl.transport.conscrypt"
    compileSdk = 35
    testNamespace = "org.solpbc.spl2draft"

    defaultConfig {
        minSdk = 26
        testApplicationId = "org.solpbc.spl2draft"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // The androidTest APK must target >= SDK 24 to install on API 34+ devices
    // (the A36 / API 36 bench target). Applies to the test APK only; the AAR ignores it.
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

    // The chosen-alert TLS server and its certificates serve both the host and the device suites.
    sourceSets {
        getByName("test").java.srcDir("src/testShared/kotlin")
        getByName("androidTest").java.srcDir("src/testShared/kotlin")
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
    api(project(":core:pl"))
    implementation(project(":core:crypto"))
    implementation(project(":core:identity"))
    implementation(project(":core:model"))
    implementation(project(":core:phone-rust"))
    implementation(project(":platform:phone-rust"))

    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    testImplementation(project(":testing"))
    // Test-only: a TLS 1.3 server that can send a chosen fatal alert, which JSSE and Conscrypt
    // servers cannot. Never part of the shipped app.
    testImplementation("org.bouncycastle:bctls-jdk15to18:1.85")
    testImplementation("org.bouncycastle:bcpkix-jdk15to18:1.85")
    testImplementation("org.bouncycastle:bcprov-jdk15to18:1.85.1")
    testImplementation("org.bouncycastle:bcutil-jdk15to18:1.85.1")

    // Live on-device driver (VPE-direct validation): wires this transport to the
    // observer client + a file-backed credential store. Skips itself (JUnit Assume)
    // unless an `-e pairLink ...` instrumentation arg points it at a live journal,
    // so it is inert in CI / GMD and only runs in a hand-driven device pass.
    androidTestImplementation(project(":core:observer"))
    androidTestImplementation(project(":platform:identity-file"))
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:core:1.5.0")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test:rules:1.5.0")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("org.conscrypt:conscrypt-android:2.10.0")
    androidTestImplementation("org.bouncycastle:bctls-jdk15to18:1.85")
    androidTestImplementation("org.bouncycastle:bcpkix-jdk15to18:1.85")
    androidTestImplementation("org.bouncycastle:bcprov-jdk15to18:1.85.1")
    androidTestImplementation("org.bouncycastle:bcutil-jdk15to18:1.85.1")
}
