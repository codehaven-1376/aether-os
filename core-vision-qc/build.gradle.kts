plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.aetheros.vision"
    compileSdk = 35

    defaultConfig {
        minSdk = 29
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
    implementation(project(":core-common"))
    implementation(project(":core-reflex"))
    implementation(project(":core-jni-llm"))
    implementation(libs.mlkit.text.recognition)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
}
