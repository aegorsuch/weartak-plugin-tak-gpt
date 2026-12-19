plugins {
    id("com.android.application") version "8.7.2"
    id("org.jetbrains.kotlin.android") version "2.0.21"
}

android {
    namespace = "com.weartak.plugin.takgpt"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.weartak.plugin.takgpt"
        minSdk = 30
        targetSdk = 34
        val baseVersionCode = 590
        val baseVersionName = "5.9.0"
        val ciPipelineIid = System.getenv("CI_PIPELINE_IID")?.toIntOrNull()
        if (ciPipelineIid != null) {
            if (ciPipelineIid !in 0..9999) {
                throw GradleException("CI_PIPELINE_IID $ciPipelineIid exceeds the versionCode pipeline range (0-9999).")
            }
            val sha = System.getenv("CI_COMMIT_SHORT_SHA") ?: "local"
            versionCode = baseVersionCode * 10000 + ciPipelineIid
            versionName = "$baseVersionName-p$ciPipelineIid+$sha"
        } else {
            versionCode = baseVersionCode
            versionName = baseVersionName
        }
        base.archivesName.set("TAK-GPT-$baseVersionName-$versionCode")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".dev"
        }
        release {
            isMinifyEnabled = false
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
        buildConfig = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { test ->
            // Robolectric fetches android-all jars inside the test JVM, bypassing Gradle repositories.
            if (gradle.extra.has("takArtifactoryUrl")) {
                test.systemProperty("robolectric.dependency.repo.id", "takArtifactory")
                test.systemProperty("robolectric.dependency.repo.url", gradle.extra["takArtifactoryUrl"]!!)
                test.systemProperty("robolectric.dependency.repo.username", gradle.extra["takArtifactoryUser"]!!)
                test.systemProperty("robolectric.dependency.repo.password", gradle.extra["takArtifactoryPassword"]!!)
            }
        }
    }
}

apply(from = rootProject.file("gradle/weartak-sideload-debug.gradle"))
apply(from = rootProject.file("gradle/weartak-sideload-production.gradle"))

dependencies {
    debugImplementation(files("libs/weartak-plugin-sdk-debug.aar"))
    releaseImplementation(files("libs/weartak-plugin-sdk-release.aar"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.alphacephei:vosk-android:0.3.75")
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
}
