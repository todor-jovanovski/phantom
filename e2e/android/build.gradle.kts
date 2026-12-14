plugins {
    id("com.android.application") version "9.5.3" apply false
    // AGP 9 compiles Kotlin itself but takes the Kotlin Gradle plugin from the classpath, upgrading to the
    // highest version declared; this keeps it past CVE-2026-53914, fixed in 2.4.20.
    id("org.jetbrains.kotlin.android") version "2.5.0" apply false
}
