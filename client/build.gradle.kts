plugins {
    kotlin("jvm")
    `java-library`
}

group = "dev.phantom"
version = "0.2.0"

kotlin {
    jvmToolchain(17)
    explicitApi()
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}

// A plain JVM test driving a real peripheral is the point of this module, and it stops being possible the
// first time an Android artifact reaches the classpath, so that fails the build rather than relying on review.
configurations.configureEach {
    resolutionStrategy.eachDependency {
        val group = requested.group
        require(!group.startsWith("androidx") && !group.startsWith("com.android")) {
            "client/ must stay plain JVM, but ${requested.group}:${requested.name} is an Android dependency"
        }
    }
}
