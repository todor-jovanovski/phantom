package dev.phantom.ui

import android.content.Context

// The committed `fixtures/` directory is wired in as an assets source dir, so what ships in the APK is
// exactly what `./gradlew test` parses and budget-checks.
object Fixtures {

    fun names(context: Context): List<String> =
        context.assets.list("").orEmpty().filter { it.endsWith(".json") }.sorted()

    fun read(context: Context, name: String): String =
        context.assets.open(name).bufferedReader().use { it.readText() }
}
