package dev.phantom.profile

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

// `fixtures/` is a deliverable, not test scaffolding, so a fixture that stops parsing or outgrows the
// advertising budget has to fail the build rather than fail on a phone.
class FixturesParseTest {

    // Long enough to be realistic, so a fixture that only fits on a phone with a short name fails here.
    private val deviceName = "Galaxy S21 Ultra 5G"

    @Test
    fun `every committed fixture parses`() {
        for (file in fixtures()) {
            val result = ProfileParser.parse(file.readText())
            assertIs<ParseResult.Valid>(result, "${file.name} did not parse: $result")
        }
    }

    @Test
    fun `every committed fixture fits the advertising budget`() {
        for (file in fixtures()) {
            val profile = assertIs<ParseResult.Valid>(ProfileParser.parse(file.readText())).profile
            val budget = AdvertisingBudget.measure(profile.advertising, deviceName)
            assertTrue(budget.fits, "${file.name}: ${budget.errors().joinToString("\n")}")
        }
    }

    @Test
    fun `every committed fixture advertises only what it serves`() {
        for (file in fixtures()) {
            val warnings = assertIs<ParseResult.Valid>(ProfileParser.parse(file.readText())).warnings
            assertEquals(emptyList(), warnings, "${file.name} raised warnings")
        }
    }

    @Test
    fun `the fixture directory is where the test thinks it is`() {
        assertTrue(fixtures().isNotEmpty(), "no fixtures found under ${fixturesDir().absolutePath}")
    }

    private fun fixtures(): List<File> = fixturesDir().listFiles { file -> file.extension == "json" }.orEmpty().sorted()

    // Gradle runs unit tests from the module directory, but that is a default rather than a guarantee.
    private fun fixturesDir(): File =
        generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "fixtures") }
            .first { it.isDirectory }
}
