package dev.phantom.client

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class PhantomTest {

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `every fault serialises to the JSON the peripheral accepts`() {
        val contract = json(File("../tests/contract/faults.json").readText())
        val faults = listOf(
            Fault.ErrorResponse(Operation.READ, 0x80, "value", every = 2),
            Fault.SlowResponse(Operation.WRITE, 1500.milliseconds),
            Fault.NoResponse(Operation.READ),
            Fault.DisconnectAfterWrite(3, "rx"),
            Fault.Disconnect(10.seconds, DisconnectReason.POWER_OFF),
            Fault.LinkLoss(after = 5.seconds, duration = 10.seconds),
            Fault.RefuseConnection(),
            Fault.StopNotifying("value", after = 30.seconds),
            Fault.DropNotifications("value", every = 3),
            Fault.DuplicateNotifications("value"),
            Fault.TruncateNotifications("value", toBytes = 1, every = 4),
            Fault.GarbageNotifications("value", every = 5, seed = 7),
            Fault.RequestMtu(185),
            Fault.RequestConnectionParameters(7.5.milliseconds, 4, 6.seconds, delay = 500.milliseconds),
        )
        assertEquals(contract.keys, faults.map { it.toJson().getValue("type").jsonPrimitive.content }.toSet())
        for (fault in faults) {
            val type = fault.toJson().getValue("type").jsonPrimitive.content
            assertEquals(contract.getValue(type).jsonObject, fault.toJson(), type)
        }
    }

    @Test
    fun `arm sends the fault to the named device and returns its id`() {
        FakePhantom { """{"ok": true, "faultId": 4}""" }.use { fake ->
            Phantom.connect(port = fake.port).use { phantom ->
                val id = phantom.device("hr").arm(Fault.DropNotifications("heartRate", every = 3))
                assertEquals(4, id)
            }
            assertEquals(
                json("""{"op": "arm", "device": "hr", "fault": {"type": "dropNotifications", "characteristic": "heartRate", "every": 3}}"""),
                fake.requests.single(),
            )
        }
    }

    @Test
    fun `values travel as hex`() {
        FakePhantom { """{"ok": true}""" }.use { fake ->
            Phantom.connect(port = fake.port).use { phantom ->
                phantom.device("nus").notify("tx", byteArrayOf(0x0a, 0xff.toByte()))
            }
            assertEquals(
                json("""{"op": "notify", "device": "nus", "characteristic": "tx", "hex": "0aff"}"""),
                fake.requests.single(),
            )
        }
    }

    @Test
    fun `a refused request throws with the peripheral's reason`() {
        FakePhantom { """{"ok": false, "error": "\"hr\" has no central connected"}""" }.use { fake ->
            Phantom.connect(port = fake.port).use { phantom ->
                val error = assertFailsWith<PhantomException> { phantom.device("hr").disconnect() }
                assertEquals("\"hr\" has no central connected", error.message)
            }
        }
    }

    @Test
    fun `connect waits for a peripheral that is still starting`() {
        val port = ServerSocket(0).use { it.localPort }
        val respond: (JsonObject) -> String? = { """{"ok": true, "next": 12}""" }
        var fake: FakePhantom? = null
        thread {
            Thread.sleep(400)
            fake = FakePhantom(port, respond)
        }
        Phantom.connect(port = port, timeout = 5.seconds).use { assertEquals(12, it.cursor()) }
        fake?.close()
    }

    @Test
    fun `connect gives up with where it looked`() {
        val port = ServerSocket(0).use { it.localPort }
        val error = assertFailsWith<PhantomException> { Phantom.connect(port = port, timeout = 300.milliseconds) }
        assertTrue(error.message!!.startsWith("phantom is not listening on 127.0.0.1:$port"))
    }

    @Test
    fun `awaitEvent follows the cursor until a match arrives`() {
        val pages = ArrayDeque(
            listOf(
                """{"ok": true, "events": [{"seq": 5, "atMs": 10, "device": "nus", "type": "write", "characteristic": "other", "hex": "00", "withResponse": true}], "next": 6, "dropped": 0}""",
                """{"ok": true, "events": [{"seq": 6, "atMs": 20, "device": "nus", "type": "write", "characteristic": "rx", "hex": "beef", "withResponse": true}], "next": 7, "dropped": 0}""",
            ),
        )
        FakePhantom { pages.removeFirst() }.use { fake ->
            Phantom.connect(port = fake.port).use { phantom ->
                val written = phantom.device("nus").awaitWrite("rx", since = 5)
                assertContentEquals(byteArrayOf(0xbe.toByte(), 0xef.toByte()), written)
            }
            assertEquals(listOf(5L, 6L), fake.requests.map { it.getValue("since").jsonPrimitive.long })
        }
    }

    @Test
    fun `awaitEvent fails like an assertion and says what it saw`() {
        FakePhantom {
            """{"ok": true, "events": [{"seq": 1, "atMs": 1, "device": "hr", "type": "connected", "peer": "x"}], "next": 2, "dropped": 0}"""
        }.use { fake ->
            Phantom.connect(port = fake.port).use { phantom ->
                val error = assertFailsWith<AssertionError> {
                    phantom.device("hr").awaitDisconnected(since = 0, timeout = 50.milliseconds)
                }
                assertTrue(error.message!!.contains("no matching disconnected event on hr"))
                assertTrue(error.message!!.contains("connected {\"peer\":\"x\"}"))
            }
        }
    }

    @Test
    fun `a read-only request whose answer is lost is asked again on a new connection`() {
        var answered = 0
        FakePhantom { if (answered++ == 1) null else """{"ok": true, "next": $answered}""" }.use { fake ->
            Phantom.connect(port = fake.port).use { phantom ->
                assertEquals(1, phantom.cursor())
                assertEquals(3, phantom.cursor())
            }
            assertEquals(2, fake.connections.size)
        }
    }

    @Test
    fun `a request that changes something is not repeated when its answer is lost`() {
        var answered = 0
        FakePhantom { if (answered++ == 0) null else """{"ok": true, "next": 7}""" }.use { fake ->
            Phantom.connect(port = fake.port).use { phantom ->
                val error = assertFailsWith<PhantomException> { phantom.device("hr").disconnect() }
                assertTrue(error.message!!.startsWith("lost the connection to phantom while it handled disconnect"))
                assertEquals(7, phantom.cursor())
            }
            assertEquals(1, fake.requests.count { it.getValue("op").jsonPrimitive.content == "disconnect" })
        }
    }

    @Test
    fun `a request on a connection that already died is sent on a new one`() {
        FakePhantom { """{"ok": true, "faultId": 1, "next": 0}""" }.use { fake ->
            Phantom.connect(port = fake.port).use { phantom ->
                phantom.cursor()
                fake.connections.single().close()
                Thread.sleep(100)
                var id: Int? = null
                repeat(3) { id = runCatching { phantom.device("hr").arm(Fault.RefuseConnection()) }.getOrNull() ?: id }
                assertEquals(1, id)
            }
        }
    }

    @Test
    fun `an event exposes its type-specific fields`() {
        val event = Event.of(json("""{"seq": 3, "atMs": 9, "device": "hr", "type": "disconnected", "reason": 8}"""))
        assertEquals(8, event.reason)
        assertEquals(null, event.characteristic)
        val write = Event.of(json("""{"seq": 4, "atMs": 9, "device": "hr", "type": "read", "characteristic": "c", "error": 128}"""))
        assertEquals(128, write.error)
        assertEquals("c", write.characteristic)
    }
}
