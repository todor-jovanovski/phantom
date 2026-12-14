plugins {
    id("com.android.application")
}

android {
    namespace = "dev.phantom.e2e"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.phantom.e2e"
        // The suite uses the API 33 GATT callbacks that hand over values instead of mutating characteristics.
        minSdk = 33
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    androidTestImplementation("dev.phantom:client")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("junit:junit:4.13.2")
}
