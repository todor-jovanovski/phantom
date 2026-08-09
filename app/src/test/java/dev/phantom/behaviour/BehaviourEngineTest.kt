package dev.phantom.behaviour

import dev.phantom.profile.BluetoothUuid
import dev.phantom.profile.Bytes
import dev.phantom.profile.ParseResult
import dev.phantom.profile.Profile
import dev.phantom.profile.ProfileParser
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class) // testScheduler, advanceTimeBy and runCurrent, all still experimental in 1.7.3
class BehaviourEngineTest {

    private val battery = BluetoothUuid.parse("2a19")!!
    private val tx = BluetoothUuid.parse("2a1a")!!
    private val rx = BluetoothUuid.parse("2a1b")!!

    @Test
    fun `nothing is emitted until a central subscribes`() = runTest {
        val recorded = collect(sequenceProfile())

        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(emptyList(), recorded.values())
    }

    @Test
    fun `subscribing starts the behaviour at its first value`() = runTest {
        val recorded = collect(sequenceProfile())

        recorded.engine.onSubscriptionsChanged(setOf(battery))
        runCurrent()

        assertEquals(listOf("64"), recorded.values())
    }

    @Test
    fun `a sequence steps while the subscription lasts`() = runTest {
        val recorded = collect(sequenceProfile())

        recorded.engine.onSubscriptionsChanged(setOf(battery))
        advanceTimeBy(2_100)
        runCurrent()

        assertEquals(listOf("64", "3f", "3e"), recorded.values())
    }

    @Test
    fun `unsubscribing stops the behaviour`() = runTest {
        val recorded = collect(sequenceProfile())

        recorded.engine.onSubscriptionsChanged(setOf(battery))
        advanceTimeBy(1_100)
        runCurrent()
        recorded.engine.onSubscriptionsChanged(emptySet())
        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(listOf("64", "3f"), recorded.values())
    }

    // The whole reason behaviours are subscription-gated rather than free-running.
    @Test
    fun `resubscribing restarts from the first value`() = runTest {
        val recorded = collect(sequenceProfile())

        recorded.engine.onSubscriptionsChanged(setOf(battery))
        advanceTimeBy(1_100)
        runCurrent()
        recorded.engine.onSubscriptionsChanged(emptySet())
        advanceTimeBy(5_000)
        runCurrent()
        recorded.engine.onSubscriptionsChanged(setOf(battery))
        runCurrent()

        assertEquals(listOf("64", "3f", "64"), recorded.values())
    }

    @Test
    fun `a static characteristic never emits`() = runTest {
        val recorded = collect(
            profile(
                """{ "uuid": "2a19", "name": "battery", "properties": ["read", "notify"],
                     "behaviour": { "type": "static", "hex": "64" } }"""
            )
        )

        recorded.engine.onSubscriptionsChanged(setOf(battery))
        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(emptyList(), recorded.values())
    }

    // The echo is declared on rx but produces values on tx, so the emission has to carry tx's UUID.
    @Test
    fun `a write to one characteristic echoes on another after its delay`() = runTest {
        val recorded = collect(echoProfile())

        recorded.engine.onSubscriptionsChanged(setOf(tx))
        runCurrent()
        recorded.engine.onWrite(rx, Bytes.ofHex("abcd")!!)
        advanceTimeBy(19)
        runCurrent()
        assertEquals(emptyList(), recorded.values())

        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("abcd"), recorded.values())
        assertEquals(listOf(tx), recorded.emissions.map { it.characteristic })
    }

    @Test
    fun `a burst of writes echoes in order without the last one drifting`() = runTest {
        val recorded = collect(echoProfile())

        recorded.engine.onSubscriptionsChanged(setOf(tx))
        runCurrent()
        recorded.engine.onWrite(rx, Bytes.ofHex("01")!!)
        advanceTimeBy(5)
        runCurrent()
        recorded.engine.onWrite(rx, Bytes.ofHex("02")!!)
        advanceTimeBy(100)
        runCurrent()

        assertEquals(listOf("01", "02"), recorded.values())
        // Each echo is timed from its own write, so the second lands at 5 + 20 rather than 20 + 20.
        assertEquals(listOf(20L, 25L), recorded.emissions.map { it.scheduledAtMs })
    }

    @Test
    fun `a write is dropped when nothing is subscribed to the echo target`() = runTest {
        val recorded = collect(echoProfile())

        recorded.engine.onWrite(rx, Bytes.ofHex("abcd")!!)
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(emptyList(), recorded.values())
    }

    @Test
    fun `an emission reports how far behind its schedule it ran`() = runTest {
        val recorded = collect(sequenceProfile())

        recorded.engine.onSubscriptionsChanged(setOf(battery))
        runCurrent()

        assertTrue(recorded.emissions.single().slipMs >= 0)
    }

    private class Recorded(val engine: BehaviourEngine, val emissions: MutableList<BehaviourEngine.Emission>) {
        fun values(): List<String> = emissions.map { it.value.toString() }
    }

    private fun TestScope.collect(profile: Profile): Recorded {
        val engine = BehaviourEngine(profile, backgroundScope) { testScheduler.currentTime }
        val emissions = mutableListOf<BehaviourEngine.Emission>()
        backgroundScope.launch { engine.emissions.collect { emissions += it } }
        runCurrent()
        return Recorded(engine, emissions)
    }

    private fun sequenceProfile() = profile(
        """{ "uuid": "2a19", "name": "battery", "properties": ["read", "notify"],
             "behaviour": { "type": "sequence", "values": ["64", "3f", "3e"], "stepMs": 1000 } }"""
    )

    private fun echoProfile() = profile(
        """
        { "uuid": "2a1a", "name": "tx", "properties": ["notify"] },
        { "uuid": "2a1b", "name": "rx", "properties": ["write"],
          "behaviour": { "type": "echo", "toCharacteristic": "tx", "delayMs": 20 } }
        """
    )

    private fun profile(characteristics: String): Profile {
        val json = """
            {
              "name": "test",
              "advertise": { "serviceUuids": ["180f"] },
              "services": [
                { "uuid": "180f", "characteristics": [$characteristics] }
              ]
            }
        """.trimIndent()
        return assertIs<ParseResult.Valid>(ProfileParser.parse(json)).profile
    }
}
