plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun resolveGitShortSha(): String {
    return try {
        val process = ProcessBuilder("git", "rev-parse", "--short", "HEAD")
            .directory(rootProject.projectDir)
            .redirectErrorStream(true)
            .start()
        val sha = process.inputStream.bufferedReader().readText().trim()
        if (process.waitFor() == 0 && sha.matches(Regex("[0-9a-fA-F]{6,12}"))) sha else "dev"
    } catch (_: Exception) {
        "dev"
    }
}

val gitShortSha = resolveGitShortSha()

android {
    namespace = "com.andblink.displayoffset"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.andblink.displayoffset"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0-$gitShortSha"

        buildConfigField("String", "GIT_SHA", "\"$gitShortSha\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        getByName("debug") {
            val ciKeystorePath = System.getenv("DEBUG_KEYSTORE_PATH")
            val ciStorePass = System.getenv("DEBUG_KEYSTORE_PASSWORD")
            val ciKeyAlias = System.getenv("DEBUG_KEY_ALIAS")
            if (!ciKeystorePath.isNullOrBlank() &&
                !ciStorePass.isNullOrBlank() &&
                !ciKeyAlias.isNullOrBlank() &&
                file(ciKeystorePath).exists()
            ) {
                storeFile = file(ciKeystorePath)
                storeType = "PKCS12"
                storePassword = ciStorePass
                keyAlias = ciKeyAlias
                keyPassword = ciStorePass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
        aidl = true
        buildConfig = true
        viewBinding = true
    }
}

dependencies {
    val shizukuVersion = "13.1.5"

    implementation("dev.rikka.shizuku:api:$shizukuVersion")
    implementation("dev.rikka.shizuku:provider:$shizukuVersion")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
}

