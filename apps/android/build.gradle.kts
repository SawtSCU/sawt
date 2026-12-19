plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.sawt.android"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.sawt.android"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    buildTypes {
        getByName("debug") {
            // Emulator alias for the host machine, where `task dev` runs the API.
            buildConfigField("String", "API_BASE_URL", "\"http://10.0.2.2:8080/api/v1/\"")
        }
        getByName("release") {
            // Set with -Psawt.apiBaseUrl=https://<host>/api/v1/ ; empty disables the online path.
            val url = (project.findProperty("sawt.apiBaseUrl") as String?).orEmpty()
            buildConfigField("String", "API_BASE_URL", "\"$url\"")
        }
    }

    sourceSets {
        // Sign label -> Egyptian Arabic text, shared with the model worker.
        getByName("main").assets.srcDir("../../contracts/esl")
        // Golden vectors + synthetic demo model: Kotlin-vs-Python parity tests, and demo windows in debug.
        getByName("test").resources.srcDir("../../contracts/golden")
        getByName("debug").assets.srcDir("../../contracts/golden")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.android)
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // android.jar only stubs org.json; the real implementation must come first on the test classpath.
    testImplementation(libs.org.json)
}
