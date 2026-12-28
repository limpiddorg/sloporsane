import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application") version "8.10.0"
    id("com.google.gms.google-services") version "4.4.2" apply false
    id("org.jetbrains.kotlin.multiplatform") version "2.2.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.0"
    id("org.jetbrains.compose") version "1.8.2"
}

if (file("google-services.json").exists()) apply(plugin = "com.google.gms.google-services")
providers.gradleProperty("sosBuildDir").orNull?.let { layout.buildDirectory.set(file(it)) }

val walkthroughResources = tasks.register<Sync>("walkthroughResources") {
    from("src/commonMain/composeResources")
    from("../web/frontend/src/walkthrough/viewer.js") { into("files") }
    into(layout.buildDirectory.dir("walkthroughResources"))
}
compose.resources {
    packageOfResClass = "org.limpidd.sos.mobile.resources"
    customDirectory("commonMain", layout.dir(walkthroughResources.map { it.destinationDir }))
}

kotlin {
    androidTarget { compilerOptions.jvmTarget.set(JvmTarget.JVM_17) }
    if (System.getProperty("os.name").startsWith("Mac")) {
        listOf(iosArm64(), iosSimulatorArm64(), iosX64()).forEach { target ->
            target.binaries.framework {
                baseName = "SOSMobile"
                isStatic = true
            }
        }
        sourceSets.iosMain.dependencies {
            implementation("io.ktor:ktor-client-darwin:3.1.3")
        }
    }
    sourceSets {
        commonMain.dependencies {
            implementation(compose.components.resources)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.runtime)
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
            implementation("io.ktor:ktor-client-core:3.1.3")
            implementation("io.ktor:ktor-client-websockets:3.1.3")
            implementation("org.jetbrains:markdown:0.7.3")
            implementation("io.github.darriousliu:katex-core:0.3.1")
        }
        androidMain.dependencies {
            implementation("com.google.firebase:firebase-messaging:24.1.2")
            implementation("io.coil-kt:coil-compose:2.7.0")
            implementation("io.coil-kt:coil-svg:2.7.0")
            implementation("io.coil-kt:coil-gif:2.7.0")
            implementation("androidx.activity:activity-compose:1.10.1")
            implementation("androidx.media3:media3-exoplayer:1.6.1")
            implementation("androidx.media3:media3-ui:1.6.1")
            implementation("io.ktor:ktor-client-okhttp:3.1.3")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
        }
        androidUnitTest.dependencies {
            implementation(kotlin("test-junit"))
            implementation("com.squareup.okhttp3:mockwebserver:4.12.0")
        }
        androidInstrumentedTest.dependencies {
            implementation("androidx.compose.ui:ui-test-junit4:1.8.2")
            implementation("androidx.test.ext:junit:1.2.1")
            implementation("androidx.test:runner:1.6.2")
        }
    }
}

android {
    namespace = "org.limpidd.sos.mobile"
    buildFeatures.buildConfig = true
    ndkVersion = "27.2.12479018"
    providers.gradleProperty("sosNdkPath").orNull?.let { ndkPath = it }
    externalNativeBuild.cmake {
        path = file("../voice/CMakeLists.txt")
        version = providers.gradleProperty("sosCmakeVersion").getOrElse("3.22.1")
        providers.gradleProperty("sosBuildDir").orNull?.let { buildStagingDirectory = file("$it-native") }
    }
    compileSdk = 35
    defaultConfig {
        applicationId = "org.limpidd.sos.mobile"
        minSdk = 26
        externalNativeBuild.cmake {
            arguments += listOf("-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON", "-DANDROID_STL=c++_static")
            providers.gradleProperty("sosTranscribeSource").orNull?.let { arguments += "-DFETCHCONTENT_SOURCE_DIR_TRANSCRIBE=$it" }
        }
        targetSdk = 35
        versionCode = providers.gradleProperty("sosVersionCode").orNull?.toInt() ?: 1
        versionName = providers.gradleProperty("sosVersionName").getOrElse("0.1.0-dev")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    sourceSets["main"].manifest.srcFile("src/androidMain/AndroidManifest.xml")
    sourceSets["main"].assets.srcDir("src/androidMain/assets")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

tasks.withType<Test>().configureEach {
    System.getenv("SOS_MOBILE_LIVE_ROOT")?.let { fixture ->
        systemProperty("javax.net.ssl.trustStore", "$fixture/trust.p12")
        systemProperty("javax.net.ssl.trustStorePassword", "changeit")
        outputs.upToDateWhen { false }
    }
}
