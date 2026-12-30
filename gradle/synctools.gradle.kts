/*
 * Build file for DAVx5's synctools module (davx5-ose/synctools), which upstream is built with
 * DAVx5's convention plugin. Keep in sync with davx5-ose/synctools/build.gradle.kts and
 * davx5-ose/build-logic when updating the davx5-ose submodule.
 */

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "at.bitfire.synctools"

    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        minSdk = 24

        testInstrumentationRunner = "at.bitfire.synctools.CustomAndroidTestRunner"

        buildConfigField("String", "version_ical4j", "\"${libs.versions.ical4j.get()}\"")

        consumerProguardFiles("consumer-rules.pro")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
    }

    testFixtures {
        enable = true
    }

    sourceSets {
        getByName("main") {
            java.directories += "opentasks-contract/src/main/java"
        }
    }

    packaging {
        resources {
            excludes += listOf("META-INF/DEPENDENCIES", "META-INF/LICENSE", "META-INF/*.md")
            excludes += listOf("LICENSE", "META-INF/LICENSE.txt", "META-INF/NOTICE.txt")
        }
    }

    lint {
        disable += listOf("AllowBackup", "InvalidPackage")
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { test ->
                // Robolectric on Java 17+ needs access to JDK internals
                test.jvmArgs(
                    "--add-opens=java.base/java.lang=ALL-UNNAMED",
                    "--add-opens=java.base/java.util=ALL-UNNAMED",
                    "--add-opens=java.base/java.io=ALL-UNNAMED",
                    "--add-opens=java.base/java.net=ALL-UNNAMED",
                    "--add-opens=java.base/java.security=ALL-UNNAMED",
                    "--add-opens=java.base/java.text=ALL-UNNAMED",
                    "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
                    "--add-opens=java.desktop/java.awt.font=ALL-UNNAMED",
                    "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED"
                )
            }
        }
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    coreLibraryDesugaring(libs.android.desugaring)

    implementation(libs.kotlin.stdlib)

    implementation(libs.androidx.annotation)
    implementation(libs.androidx.core)
    implementation(libs.guava)
    implementation(libs.kotlinx.coroutines)

    api(libs.ical4j)
    implementation(libs.slf4j.jdk)       // ical4j uses slf4j, synctools uses java.util.logging
    api(libs.ezvcard)

    compileOnly(libs.spotbugs.annotations)

    // versions forced by synctools for compatibility with its minSdk
    implementation(libs.commons.codec)
    implementation(libs.commons.lang)

    testFixturesApi(libs.kotest.assertions.core)
    testFixturesImplementation(libs.androidx.test.rules)

    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.kotest.assertions.core)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.mockk.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk)
    testImplementation(libs.robolectric)
}

tasks.withType<Test>().configureEach {
    systemProperty("java.util.logging.config.file", "$projectDir/src/test/resources/logging.properties")
    // keep Robolectric from instrumenting ical4j, which registers a ZoneRulesProvider only once per JVM
    systemProperty("org.robolectric.packagesToNotAcquire", "net.fortuna.ical4j")
}
