package dev.phantom.profile

import android.bluetooth.BluetoothGattCharacteristic.PERMISSION_READ
import android.bluetooth.BluetoothGattCharacteristic.PERMISSION_WRITE
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_NOTIFY
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_READ
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ProfileParserTest {

    @Test
    fun `parses a profile into an advertising spec, a peripheral spec and behaviours`() {
        val profile = valid(
            """
            {
              "name": "acme-sensor",
              "advertise": {
                "serviceUuids": ["6e400001-b5a3-f393-e0a9-e50e24dcca9e"],
                "localName": "AcmeSensor",
                "includeName": false,
                "includeTxPower": true,
                "intervalMs": 100,
                "connectable": true,
                "manufacturerData": { "id": 65535, "hex": "0102ff" },
                "scanResponse": { "includeName": true }
              },
              "services": [
                {
                  "uuid": "6e400001-b5a3-f393-e0a9-e50e24dcca9e",
                  "primary": true,
                  "characteristics": [
                    {
                      "uuid": "6e400003-b5a3-f393-e0a9-e50e24dcca9e",
                      "name": "tx",
                      "properties": ["notify"]
                    },
                    {
                      "uuid": "6e400002-b5a3-f393-e0a9-e50e24dcca9e",
                      "name": "rx",
                      "properties": ["write", "writeNoResponse"],
                      "permissions": ["write"],
                      "behaviour": { "type": "echo", "toCharacteristic": "tx", "delayMs": 20 }
                    }
                  ]
                }
              ]
            }
            """
        ).profile

        assertEquals("acme-sensor", profile.name)
        assertEquals("AcmeSensor", profile.advertising.localName)
        assertEquals(100, profile.advertising.intervalMs)
        assertTrue(profile.advertising.payload.includeTxPower)
        assertEquals(ManufacturerData(0xffff, Bytes.ofHex("0102ff")!!), profile.advertising.payload.manufacturerData)
        assertEquals(AdvertisingPayload(includeName = true), profile.advertising.scanResponse)

        val service = profile.peripheral.services.single()
        assertEquals(listOf("tx", "rx"), service.characteristics.map { it.name })
        assertEquals(PROPERTY_WRITE or PROPERTY_WRITE_NO_RESPONSE, service.characteristics[1].properties)
        assertEquals(BehaviourSpec.Echo("tx", 20), profile.behaviours["rx"])
    }

    @Test
    fun `the profile name is an identifier and never becomes the advertised name`() {
        val profile = valid(profileWith(readable)).profile

        assertEquals("test", profile.name)
        assertEquals(null, profile.advertising.localName)
        assertEquals(false, profile.advertising.payload.includeName)
    }

    @Test
    fun `an adopted UUID in short form expands to its full value`() {
        val profile = valid(profileWith(readable)).profile

        assertEquals(BluetoothUuid.parse("0000180f-0000-1000-8000-00805f9b34fb"), profile.peripheral.services.single().uuid)
    }

    @Test
    fun `permissions are derived from properties when absent`() {
        val profile = valid(
            profileWith(
                """
                { "uuid": "2a19", "name": "battery", "properties": ["read", "notify"] },
                { "uuid": "2a1a", "name": "config", "properties": ["write", "writeNoResponse"] }
                """
            )
        ).profile

        val characteristics = profile.peripheral.services.single().characteristics
        assertEquals(PERMISSION_READ, characteristics[0].permissions)
        assertEquals(PERMISSION_WRITE, characteristics[1].permissions)
    }

    @Test
    fun `a characteristic without a behaviour serves empty bytes`() {
        val profile = valid(profileWith(readable)).profile

        assertEquals(BehaviourSpec.Static(Bytes.EMPTY), profile.behaviours["battery"])
        assertContentEquals(ByteArray(0), profile.peripheral.services.single().characteristics.single().initialValue)
    }

    @Test
    fun `a behaviour supplies the value served before its first tick`() {
        val profile = valid(
            profileWith(
                """
                { "uuid": "2a19", "name": "static", "properties": ["read"],
                  "behaviour": { "type": "static", "hex": "64" } },
                { "uuid": "2a1a", "name": "walked", "properties": ["read"],
                  "behaviour": { "type": "sequence", "values": ["01", "02"], "stepMs": 10 } },
                { "uuid": "2a1b", "name": "generated", "properties": ["read"],
                  "behaviour": { "type": "generator", "shape": "sine", "encoding": "int16le",
                                 "stepMs": 50, "periodMs": 1000, "amplitude": 2048 } }
                """
            )
        ).profile

        val initialValues = profile.peripheral.services.single().characteristics.associate { it.name to it.initialValue }
        assertContentEquals(byteArrayOf(0x64), initialValues["static"])
        assertContentEquals(byteArrayOf(0x01), initialValues["walked"])
        assertContentEquals(ByteArray(2), initialValues["generated"])
    }

    @Test
    fun `a generator keeps its shape, encoding and unspecified offset`() {
        val profile = valid(
            profileWith(
                """
                { "uuid": "2a19", "name": "wave", "properties": ["notify"],
                  "behaviour": { "type": "generator", "shape": "sawtooth", "encoding": "float32le",
                                 "stepMs": 50, "periodMs": 1000, "amplitude": 2048 } }
                """
            )
        ).profile

        assertEquals(
            BehaviourSpec.Generator(Shape.Sawtooth(1000), Encoding.FLOAT32LE, 50, 2048.0, 0.0),
            profile.behaviours["wave"],
        )
    }

    @Test
    fun `a counter rejects the periodMs a waveform would need`() {
        assertRejected(
            profileWith(
                """{ "uuid": "2a19", "name": "tick", "properties": ["notify"],
                     "behaviour": { "type": "generator", "shape": "counter", "encoding": "uint8",
                                    "stepMs": 500, "periodMs": 1000, "amplitude": 100 } }"""
            ),
            pointer = "services[0].characteristics[0].behaviour.periodMs",
            messagePart = "unknown key",
        )
    }

    @Test
    fun `a random generator is seeded so the same profile produces the same bytes`() {
        val profile = valid(
            profileWith(
                """
                { "uuid": "2a19", "name": "noise", "properties": ["notify"],
                  "behaviour": { "type": "generator", "shape": "random", "encoding": "uint8",
                                 "stepMs": 100, "amplitude": 120, "offset": 128 } }
                """
            )
        ).profile

        assertEquals(Shape.Random(Shape.Random.DEFAULT_SEED), (profile.behaviours["noise"] as BehaviourSpec.Generator).shape)
    }

    @Test
    fun `an explicit seed is kept`() {
        val profile = valid(
            profileWith(
                """
                { "uuid": "2a19", "name": "noise", "properties": ["notify"],
                  "behaviour": { "type": "generator", "shape": "random", "encoding": "uint8",
                                 "stepMs": 100, "seed": 42, "amplitude": 120, "offset": 128 } }
                """
            )
        ).profile

        assertEquals(Shape.Random(42), (profile.behaviours["noise"] as BehaviourSpec.Generator).shape)
    }

    @Test
    fun `a generator that overflows its encoding is rejected at load`() {
        assertRejected(
            profileWith(
                """{ "uuid": "2a19", "name": "wave", "properties": ["notify"],
                     "behaviour": { "type": "generator", "shape": "sine", "encoding": "int16le",
                                    "stepMs": 50, "periodMs": 1000, "amplitude": 40000 } }"""
            ),
            pointer = "services[0].characteristics[0].behaviour.amplitude",
            messagePart = "does not fit int16le",
        )
    }

    @Test
    fun `a counter whose offset pushes it past its encoding is rejected`() {
        assertRejected(
            profileWith(
                """{ "uuid": "2a19", "name": "tick", "properties": ["notify"],
                     "behaviour": { "type": "generator", "shape": "counter", "encoding": "uint8",
                                    "stepMs": 500, "amplitude": 100, "offset": 200 } }"""
            ),
            pointer = "services[0].characteristics[0].behaviour.amplitude",
            messagePart = "does not fit uint8",
        )
    }

    @Test
    fun `a generator amplitude must be positive`() {
        assertRejected(
            profileWith(
                """{ "uuid": "2a19", "name": "wave", "properties": ["notify"],
                     "behaviour": { "type": "generator", "shape": "counter", "encoding": "uint8",
                                    "stepMs": 500, "amplitude": 0 } }"""
            ),
            pointer = "services[0].characteristics[0].behaviour.amplitude",
            messagePart = "must be positive",
        )
    }

    @Test
    fun `a replay keeps its frames in order`() {
        val profile = valid(
            profileWith(
                """
                { "uuid": "2a19", "name": "capture", "properties": ["notify"],
                  "behaviour": { "type": "replay", "loop": true,
                                 "frames": [{ "atMs": 0, "hex": "01" }, { "atMs": 40, "hex": "02" }] } }
                """
            )
        ).profile

        assertEquals(
            BehaviourSpec.Replay(listOf(ReplayFrame(0, Bytes.ofHex("01")!!), ReplayFrame(40, Bytes.ofHex("02")!!)), loop = true),
            profile.behaviours["capture"],
        )
    }

    @Test
    fun `an advertised service that is not served is a warning, not a rejection`() {
        val warning = valid(profileWith(readable, advertise = """{ "serviceUuids": ["180f", "180d"] }"""))
            .warnings
            .single()

        assertEquals("advertise.serviceUuids", warning.pointer)
        assertTrue(warning.message.contains("not declared under services"), warning.message)
    }

    @Test
    fun `malformed JSON is reported rather than thrown`() {
        val error = errors("{ \"name\": ").single()

        assertEquals("", error.pointer)
    }

    @Test
    fun `a missing required key names the object that lacks it`() {
        assertRejected(
            profileWith("""{ "uuid": "2a19", "properties": ["read"] }"""),
            pointer = "services[0].characteristics[0]",
            messagePart = "missing required key \"name\"",
        )
    }

    @Test
    fun `an unknown key is rejected rather than ignored`() {
        assertRejected(
            profileWith("""{ "uuid": "2a19", "name": "battery", "properties": ["read"], "propertys": [] }"""),
            pointer = "services[0].characteristics[0].propertys",
            messagePart = "unknown key",
        )
    }

    @Test
    fun `an unknown key inside a behaviour is rejected`() {
        assertRejected(
            profileWith(
                """{ "uuid": "2a19", "name": "battery", "properties": ["read"],
                     "behaviour": { "type": "static", "hex": "64", "stepMs": 10 } }"""
            ),
            pointer = "services[0].characteristics[0].behaviour.stepMs",
            messagePart = "unknown key",
        )
    }

    @Test
    fun `a value of the wrong type says what was expected and what was found`() {
        assertRejected(
            profileWith("""{ "uuid": "2a19", "name": "battery", "properties": "read" }"""),
            pointer = "services[0].characteristics[0].properties",
            messagePart = "expected an array, found the string \"read\"",
        )
    }

    @Test
    fun `a malformed UUID is rejected with the value that failed`() {
        assertRejected(
            profileWith("""{ "uuid": "6e400001-b5a3", "name": "battery", "properties": ["read"] }"""),
            pointer = "services[0].characteristics[0].uuid",
            messagePart = "\"6e400001-b5a3\" is not a UUID",
        )
    }

    @Test
    fun `a hex string with an odd number of digits is rejected`() {
        assertRejected(
            profileWith(
                """{ "uuid": "2a19", "name": "battery", "properties": ["read"],
                     "behaviour": { "type": "static", "hex": "641" } }"""
            ),
            pointer = "services[0].characteristics[0].behaviour.hex",
            messagePart = "is not hex",
        )
    }

    @Test
    fun `an unknown property lists the ones that exist`() {
        assertRejected(
            profileWith("""{ "uuid": "2a19", "name": "battery", "properties": ["notifyy"] }"""),
            pointer = "services[0].characteristics[0].properties[0]",
            messagePart = "unknown value \"notifyy\", expected one of: broadcast, read, writeNoResponse, write, notify",
        )
    }

    @Test
    fun `an encrypted permission is rejected with the reason and the alternative`() {
        assertRejected(
            profileWith("""{ "uuid": "2a19", "name": "battery", "properties": ["read"], "permissions": ["readEncrypted"] }"""),
            pointer = "services[0].characteristics[0].permissions[0]",
            messagePart = "needs bonding",
        )
    }

    @Test
    fun `a read property without a read permission is a contradiction`() {
        assertRejected(
            profileWith("""{ "uuid": "2a19", "name": "battery", "properties": ["read"], "permissions": ["write"] }"""),
            pointer = "services[0].characteristics[0].permissions",
            messagePart = "the read property needs the \"read\" permission",
        )
    }

    @Test
    fun `a write property without a write permission is a contradiction`() {
        assertRejected(
            profileWith("""{ "uuid": "2a19", "name": "rx", "properties": ["write"], "permissions": ["read"] }"""),
            pointer = "services[0].characteristics[0].permissions",
            messagePart = "a write property needs the \"write\" permission",
        )
    }

    @Test
    fun `two characteristics cannot share a name because the control surface addresses by name`() {
        assertRejected(
            profileWith(
                """
                { "uuid": "2a19", "name": "battery", "properties": ["read"] },
                { "uuid": "2a1a", "name": "battery", "properties": ["read"] }
                """
            ),
            pointer = "services[0].characteristics[1].name",
            messagePart = "already used by another characteristic",
        )
    }

    @Test
    fun `a duplicate characteristic UUID within a service is rejected`() {
        assertRejected(
            profileWith(
                """
                { "uuid": "2a19", "name": "one", "properties": ["read"] },
                { "uuid": "2a19", "name": "two", "properties": ["read"] }
                """
            ),
            pointer = "services[0].characteristics[1]",
            messagePart = "duplicate characteristic UUID",
        )
    }

    @Test
    fun `an echo to an unknown characteristic is rejected`() {
        assertRejected(
            profileWith(
                """{ "uuid": "2a19", "name": "rx", "properties": ["write"],
                     "behaviour": { "type": "echo", "toCharacteristic": "tx" } }"""
            ),
            pointer = "services[0].characteristics[0].behaviour.toCharacteristic",
            messagePart = "no characteristic named \"tx\"",
        )
    }

    @Test
    fun `a characteristic cannot echo to itself`() {
        assertRejected(
            profileWith(
                """{ "uuid": "2a19", "name": "rx", "properties": ["write", "notify"],
                     "behaviour": { "type": "echo", "toCharacteristic": "rx" } }"""
            ),
            pointer = "services[0].characteristics[0].behaviour.toCharacteristic",
            messagePart = "cannot echo to itself",
        )
    }

    @Test
    fun `an echo to a characteristic that cannot notify would never reach the central`() {
        assertRejected(
            profileWith(
                """
                { "uuid": "2a19", "name": "tx", "properties": ["read"] },
                { "uuid": "2a1a", "name": "rx", "properties": ["write"],
                  "behaviour": { "type": "echo", "toCharacteristic": "tx" } }
                """
            ),
            pointer = "services[0].characteristics[1].behaviour.toCharacteristic",
            messagePart = "has neither notify nor indicate",
        )
    }

    @Test
    fun `replay frames that go backwards in time are rejected rather than sorted`() {
        assertRejected(
            profileWith(
                """{ "uuid": "2a19", "name": "capture", "properties": ["notify"],
                     "behaviour": { "type": "replay",
                                    "frames": [{ "atMs": 40, "hex": "01" }, { "atMs": 0, "hex": "02" }] } }"""
            ),
            pointer = "services[0].characteristics[0].behaviour.frames[1].atMs",
            messagePart = "must be ordered by time",
        )
    }

    @Test
    fun `an unknown behaviour type lists the five that exist`() {
        assertRejected(
            profileWith(
                """{ "uuid": "2a19", "name": "battery", "properties": ["read"],
                     "behaviour": { "type": "script" } }"""
            ),
            pointer = "services[0].characteristics[0].behaviour.type",
            messagePart = "expected one of: static, sequence, generator, echo, replay",
        )
    }

    @Test
    fun `a service with no characteristics is rejected`() {
        assertRejected(
            profileWith(""),
            pointer = "services[0].characteristics",
            messagePart = "at least one characteristic",
        )
    }

    @Test
    fun `a characteristic with no properties is rejected`() {
        assertRejected(
            profileWith("""{ "uuid": "2a19", "name": "battery", "properties": [] }"""),
            pointer = "services[0].characteristics[0].properties",
            messagePart = "at least one property",
        )
    }

    @Test
    fun `a non-positive advertising interval is rejected`() {
        assertRejected(
            profileWith(readable, advertise = """{ "serviceUuids": ["180f"], "intervalMs": 0 }"""),
            pointer = "advertise.intervalMs",
            messagePart = "must be positive",
        )
    }

    @Test
    fun `a company identifier outside sixteen bits is rejected`() {
        assertRejected(
            profileWith(readable, advertise = """{ "serviceUuids": ["180f"], "manufacturerData": { "id": 70000, "hex": "01" } }"""),
            pointer = "advertise.manufacturerData.id",
            messagePart = "must be in 0..65535",
        )
    }

    @Test
    fun `a blank name is rejected`() {
        assertRejected(
            profileWith("""{ "uuid": "2a19", "name": "  ", "properties": ["read"] }"""),
            pointer = "services[0].characteristics[0].name",
            messagePart = "must not be blank",
        )
    }

    // One rejection at a time would mean one edit-install-run cycle per typo.
    @Test
    fun `every independent fault is reported in one pass`() {
        val errors = errors(
            """
            {
              "name": "broken",
              "advertise": { "serviceUuids": ["nonsense"], "intervalMs": -1 },
              "services": [
                {
                  "uuid": "180f",
                  "characteristics": [
                    { "uuid": "2a19", "name": "battery", "properties": ["notifyy"], "extra": true }
                  ]
                }
              ]
            }
            """
        )

        assertEquals(
            listOf(
                "advertise.serviceUuids[0]",
                "advertise.intervalMs",
                "services[0].characteristics[0].properties[0]",
                "services[0].characteristics[0].extra",
            ).sorted(),
            errors.map { it.pointer }.sorted(),
        )
    }

    private val readable = """{ "uuid": "2a19", "name": "battery", "properties": ["read"] }"""

    private fun profileWith(
        characteristics: String,
        advertise: String = """{ "serviceUuids": ["180f"] }""",
    ) = """
        {
          "name": "test",
          "advertise": $advertise,
          "services": [
            { "uuid": "180f", "characteristics": [$characteristics] }
          ]
        }
    """.trimIndent()

    private fun valid(json: String) = assertIs<ParseResult.Valid>(ProfileParser.parse(json))

    private fun errors(json: String) = assertIs<ParseResult.Invalid>(ProfileParser.parse(json)).errors

    private fun assertRejected(json: String, pointer: String, messagePart: String) {
        val errors = errors(json)
        val error = assertNotNull(errors.singleOrNull { it.pointer == pointer }, "no single error at $pointer, got $errors")
        assertTrue(error.message.contains(messagePart), "at $pointer: ${error.message}")
    }
}
