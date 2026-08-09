package dev.phantom.profile

import android.bluetooth.BluetoothGattCharacteristic.PERMISSION_READ
import android.bluetooth.BluetoothGattCharacteristic.PERMISSION_WRITE
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_READ
import dev.phantom.gatt.CharacteristicSpec
import dev.phantom.gatt.PeripheralSpec
import dev.phantom.gatt.ServiceSpec
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

// Hand-written over the JSON tree rather than generated from annotated classes, because a generated
// deserialiser reports a byte offset and this has to report which line of the profile to edit.
object ProfileParser {

    fun parse(text: String): ParseResult {
        val root = try {
            Json.parseToJsonElement(text)
        } catch (e: SerializationException) {
            return ParseResult.Invalid(listOf(ProfileIssue("", e.message ?: "not valid JSON")))
        }
        return Reader().read(root)
    }
}

private class CharacteristicDraft(
    val pointer: String,
    val spec: CharacteristicSpec,
    val behaviour: BehaviourSpec,
)

private class Reader {

    private val errors = mutableListOf<ProfileIssue>()
    private val warnings = mutableListOf<ProfileIssue>()
    private val drafts = mutableListOf<CharacteristicDraft>()

    fun read(root: JsonElement): ParseResult {
        val fields = fieldsOf("", root) ?: return ParseResult.Invalid(errors)

        val name = fields.required("name")?.let { nonBlankString(it) }
        val advertising = fields.required("advertise")?.let { readAdvertising(it) }
        val services = fields.required("services")?.let { readServices(it) }
        fields.rejectUnknown()

        checkNamesAreUnique()
        checkEchoTargets()
        if (advertising != null && services != null) warnOnUnservedUuids(advertising, services)

        if (name == null || advertising == null || services == null || errors.isNotEmpty()) {
            return ParseResult.Invalid(errors)
        }
        val profile = Profile(
            name = name,
            advertising = advertising,
            peripheral = PeripheralSpec(services),
            behaviours = drafts.associate { it.spec.name to it.behaviour },
        )
        return ParseResult.Valid(profile, warnings)
    }

    private fun readAdvertising(field: Field): AdvertisingSpec? {
        val fields = fieldsOf(field) ?: return null
        val payload = readPayload(fields)

        val localName = fields.optional("localName")?.let { nonBlankString(it) }
        val intervalMs = fields.optional("intervalMs")?.let { positiveInt(it) }
            ?: AdvertiseModeChoice.LOW_LATENCY.nominalIntervalMs
        val connectable = fields.optional("connectable")?.let { boolean(it) } ?: true
        val scanResponse = fields.optional("scanResponse")?.let { response ->
            fieldsOf(response)?.let { responseFields ->
                readPayload(responseFields).also { responseFields.rejectUnknown() }
            }
        }
        fields.rejectUnknown()

        return AdvertisingSpec(payload, scanResponse, localName, intervalMs, connectable)
    }

    private fun readPayload(fields: Fields): AdvertisingPayload {
        val serviceUuids = fields.optional("serviceUuids")?.let { field ->
            elementsOf(field)?.mapIndexedNotNull { index, element -> uuid(field.at(index, element)) }
        } ?: emptyList()
        val includeName = fields.optional("includeName")?.let { boolean(it) } ?: false
        val includeTxPower = fields.optional("includeTxPower")?.let { boolean(it) } ?: false
        val manufacturerData = fields.optional("manufacturerData")?.let { readManufacturerData(it) }

        return AdvertisingPayload(serviceUuids, includeName, includeTxPower, manufacturerData)
    }

    private fun readManufacturerData(field: Field): ManufacturerData? {
        val fields = fieldsOf(field) ?: return null
        val id = fields.required("id")?.let { idField ->
            int(idField)?.also {
                if (it !in 0..0xffff) reject(idField.pointer, "company identifier must be in 0..65535, was $it")
            }?.takeIf { it in 0..0xffff }
        }
        val data = fields.required("hex")?.let { hex(it) }
        fields.rejectUnknown()

        if (id == null || data == null) return null
        return ManufacturerData(id, data)
    }

    private fun readServices(field: Field): List<ServiceSpec>? {
        val elements = elementsOf(field) ?: return null
        if (elements.isEmpty()) {
            reject(field.pointer, "a profile must declare at least one service")
            return null
        }
        return elements.mapIndexedNotNull { index, element -> readService(field.at(index, element)) }
    }

    private fun readService(field: Field): ServiceSpec? {
        val fields = fieldsOf(field) ?: return null
        val uuid = fields.required("uuid")?.let { uuid(it) }
        val primary = fields.optional("primary")?.let { boolean(it) } ?: true
        val characteristics = fields.required("characteristics")?.let { readCharacteristics(it) }
        fields.rejectUnknown()

        if (uuid == null || characteristics == null) return null
        return ServiceSpec(uuid, primary, characteristics)
    }

    private fun readCharacteristics(field: Field): List<CharacteristicSpec>? {
        val elements = elementsOf(field) ?: return null
        if (elements.isEmpty()) {
            reject(field.pointer, "a service must declare at least one characteristic")
            return null
        }
        val parsed = elements.mapIndexedNotNull { index, element -> readCharacteristic(field.at(index, element)) }

        // Android keeps only the first of a repeated UUID and reports nothing, so the duplicate would be
        // accepted and then silently never served.
        parsed.groupBy { it.spec.uuid }
            .filterValues { it.size > 1 }
            .forEach { (uuid, group) ->
                reject(group.last().pointer, "duplicate characteristic UUID $uuid within this service")
            }

        drafts += parsed
        return parsed.map { it.spec }
    }

    private fun readCharacteristic(field: Field): CharacteristicDraft? {
        val fields = fieldsOf(field) ?: return null
        val uuid = fields.required("uuid")?.let { uuid(it) }
        val name = fields.required("name")?.let { nonBlankString(it) }
        val properties = fields.required("properties")?.let { readProperties(it) }
        val permissions = fields.optional("permissions")?.let { readPermissions(it) }
        val behaviourField = fields.optional("behaviour")
        val behaviour = if (behaviourField == null) BehaviourSpec.Static(Bytes.EMPTY) else readBehaviour(behaviourField)
        fields.rejectUnknown()

        if (uuid == null || name == null || properties == null || behaviour == null) return null

        val resolved = permissions ?: GattFlags.impliedPermissions(properties)
        checkPermissionsCover(field.pointer, properties, resolved)

        return CharacteristicDraft(
            pointer = field.pointer,
            spec = CharacteristicSpec(uuid, name, properties, resolved, behaviour.initialValue.value),
            behaviour = behaviour,
        )
    }

    private fun readProperties(field: Field): Int? {
        val elements = elementsOf(field) ?: return null
        if (elements.isEmpty()) {
            reject(field.pointer, "a characteristic needs at least one property")
            return null
        }
        var mask = 0
        elements.forEachIndexed { index, element ->
            val entry = field.at(index, element)
            val name = string(entry) ?: return@forEachIndexed
            val flag = GattFlags.properties[name]
            if (flag == null) {
                reject(entry.pointer, unknownToken(name, GattFlags.properties.keys))
            } else {
                mask = mask or flag
            }
        }
        return mask
    }

    private fun readPermissions(field: Field): Int? {
        val elements = elementsOf(field) ?: return null
        var mask = 0
        elements.forEachIndexed { index, element ->
            val entry = field.at(index, element)
            val name = string(entry) ?: return@forEachIndexed
            val flag = GattFlags.permissions[name]
            when {
                flag != null -> mask = mask or flag

                name in GattFlags.bondingPermissions -> reject(
                    entry.pointer,
                    "\"$name\" needs bonding, which is platform-controlled and out of scope. Simulate an " +
                        "authentication failure with the errorResponse fault instead.",
                )

                else -> reject(entry.pointer, unknownToken(name, GattFlags.permissions.keys))
            }
        }
        return mask
    }

    private fun checkPermissionsCover(pointer: String, properties: Int, permissions: Int) {
        if (properties and PROPERTY_READ != 0 && permissions and PERMISSION_READ == 0) {
            reject(child(pointer, "permissions"), "the read property needs the \"read\" permission")
        }
        if (properties and GattFlags.WRITE_PROPERTIES != 0 && permissions and PERMISSION_WRITE == 0) {
            reject(child(pointer, "permissions"), "a write property needs the \"write\" permission")
        }
    }

    private fun readBehaviour(field: Field): BehaviourSpec? {
        val fields = fieldsOf(field) ?: return null
        val type = fields.required("type")?.let { string(it) }

        val behaviour = when (type) {
            null -> null
            "static" -> fields.required("hex")?.let { hex(it) }?.let { BehaviourSpec.Static(it) }
            "sequence" -> readSequence(fields)
            "generator" -> readGenerator(fields)
            "echo" -> readEcho(fields)
            "replay" -> readReplay(fields)

            else -> {
                reject(
                    child(field.pointer, "type"),
                    unknownToken(type, listOf("static", "sequence", "generator", "echo", "replay")),
                )
                null
            }
        }
        fields.rejectUnknown()
        return behaviour
    }

    private fun readSequence(fields: Fields): BehaviourSpec? {
        val values = fields.required("values")?.let { field ->
            elementsOf(field)?.mapIndexedNotNull { index, element -> hex(field.at(index, element)) }
                ?.also { if (it.isEmpty()) reject(field.pointer, "a sequence needs at least one value") }
        }
        val stepMs = fields.required("stepMs")?.let { positiveLong(it) }
        val loop = fields.optional("loop")?.let { boolean(it) } ?: false

        if (values.isNullOrEmpty() || stepMs == null) return null
        return BehaviourSpec.Sequence(values, stepMs, loop)
    }

    private fun readGenerator(fields: Fields): BehaviourSpec? {
        val shape = fields.required("shape")?.let { readShape(it, fields) }
        val encoding = fields.required("encoding")?.let { token(it, Encoding.entries, Encoding::token) }
        val stepMs = fields.required("stepMs")?.let { positiveLong(it) }
        val amplitudeField = fields.required("amplitude")
        val amplitude = amplitudeField?.let { field ->
            double(field)?.also { if (it <= 0) reject(field.pointer, "must be positive, was $it") }?.takeIf { it > 0 }
        }
        val offset = fields.optional("offset")?.let { double(it) } ?: 0.0

        if (shape == null || encoding == null || stepMs == null || amplitude == null) return null

        val generator = BehaviourSpec.Generator(shape, encoding, stepMs, amplitude, offset)
        val representable = encoding.representable
        val reachable = generator.reachableRange
        if (representable != null && (reachable.start < representable.start ||
                reachable.endInclusive > representable.endInclusive)
        ) {
            reject(
                amplitudeField.pointer,
                "a ${shape.token} of amplitude $amplitude at offset $offset reaches " +
                    "${reachable.start}..${reachable.endInclusive}, which does not fit ${encoding.token} " +
                    "(${representable.start}..${representable.endInclusive})",
            )
            return null
        }
        return generator
    }

    // Each shape reads only the keys it uses, which leaves `periodMs` on a counter unread and lets the
    // unknown-key check reject it.
    private fun readShape(field: Field, fields: Fields): Shape? = when (val token = string(field)) {
        null -> null
        "sine" -> fields.required("periodMs")?.let { positiveLong(it) }?.let { Shape.Sine(it) }
        "sawtooth" -> fields.required("periodMs")?.let { positiveLong(it) }?.let { Shape.Sawtooth(it) }
        "random" -> Shape.Random(fields.optional("seed")?.let { long(it) } ?: Shape.Random.DEFAULT_SEED)
        "counter" -> Shape.Counter

        else -> {
            reject(field.pointer, unknownToken(token, listOf("sine", "sawtooth", "random", "counter")))
            null
        }
    }

    private fun readEcho(fields: Fields): BehaviourSpec? {
        val target = fields.required("toCharacteristic")?.let { nonBlankString(it) }
        val delayMs = fields.optional("delayMs")?.let { field ->
            long(field)?.also { if (it < 0) reject(field.pointer, "must not be negative") }?.takeIf { it >= 0 }
        } ?: 0L

        if (target == null) return null
        return BehaviourSpec.Echo(target, delayMs)
    }

    private fun readReplay(fields: Fields): BehaviourSpec? {
        val frames = fields.required("frames")?.let { field ->
            elementsOf(field)?.mapIndexedNotNull { index, element -> readFrame(field.at(index, element)) }
                ?.also { if (it.isEmpty()) reject(field.pointer, "a replay needs at least one frame") }
        }
        val loop = fields.optional("loop")?.let { boolean(it) } ?: false

        if (frames.isNullOrEmpty()) return null

        // Rejected rather than sorted: quietly reordering would make the fixture claim a timing it never saw.
        frames.zipWithNext().forEachIndexed { index, (earlier, later) ->
            if (later.atMs < earlier.atMs) {
                reject(
                    "${child(fields.pointer, "frames")}[${index + 1}].atMs",
                    "frames must be ordered by time, ${later.atMs} follows ${earlier.atMs}",
                )
            }
        }
        return BehaviourSpec.Replay(frames, loop)
    }

    private fun readFrame(field: Field): ReplayFrame? {
        val fields = fieldsOf(field) ?: return null
        val atMs = fields.required("atMs")?.let { atField ->
            long(atField)?.also { if (it < 0) reject(atField.pointer, "must not be negative") }?.takeIf { it >= 0 }
        }
        val value = fields.required("hex")?.let { hex(it) }
        fields.rejectUnknown()

        if (atMs == null || value == null) return null
        return ReplayFrame(atMs, value)
    }

    private fun checkNamesAreUnique() {
        drafts.groupBy { it.spec.name }
            .filterValues { it.size > 1 }
            .forEach { (name, group) ->
                reject(
                    child(group.last().pointer, "name"),
                    "\"$name\" is already used by another characteristic, and the control surface addresses " +
                        "characteristics by name",
                )
            }
    }

    private fun checkEchoTargets() {
        val byName = drafts.associateBy { it.spec.name }
        for (draft in drafts) {
            val echo = draft.behaviour as? BehaviourSpec.Echo ?: continue
            val pointer = child(draft.pointer, "behaviour.toCharacteristic")
            val target = byName[echo.toCharacteristic]
            when {
                target == null -> reject(pointer, "no characteristic named \"${echo.toCharacteristic}\"")

                target === draft -> reject(pointer, "a characteristic cannot echo to itself")

                !target.spec.supportsSubscription -> reject(
                    pointer,
                    "\"${echo.toCharacteristic}\" has neither notify nor indicate, so an echo to it would " +
                        "never reach the central",
                )
            }
        }
    }

    private fun warnOnUnservedUuids(advertising: AdvertisingSpec, services: List<ServiceSpec>) {
        val served = services.map { it.uuid }.toSet()
        val advertised = mapOf(
            "advertise.serviceUuids" to advertising.payload.serviceUuids,
            "advertise.scanResponse.serviceUuids" to advertising.scanResponse?.serviceUuids.orEmpty(),
        )
        for ((pointer, uuids) in advertised) {
            for (uuid in uuids.distinct().filterNot { it in served }) {
                warnings += ProfileIssue(
                    pointer,
                    "$uuid is advertised but not declared under services, so a central that connects will " +
                        "not find it",
                )
            }
        }
    }

    private fun uuid(field: Field): UUID? {
        val text = string(field) ?: return null
        BluetoothUuid.parse(text)?.let { return it }
        reject(
            field.pointer,
            "\"$text\" is not a UUID: expected 8-4-4-4-12 hex digits, or 4 or 8 digits for an adopted one",
        )
        return null
    }

    private fun hex(field: Field): Bytes? {
        val text = string(field) ?: return null
        Bytes.ofHex(text)?.let { return it }
        reject(field.pointer, "\"$text\" is not hex: expected an even number of hex digits with no 0x prefix")
        return null
    }

    private fun <T> token(field: Field, values: List<T>, tokenOf: (T) -> String): T? {
        val text = string(field) ?: return null
        values.firstOrNull { tokenOf(it) == text }?.let { return it }
        reject(field.pointer, unknownToken(text, values.map(tokenOf)))
        return null
    }

    private fun nonBlankString(field: Field): String? {
        val text = string(field) ?: return null
        if (text.isNotBlank()) return text
        reject(field.pointer, "must not be blank")
        return null
    }

    private fun string(field: Field): String? =
        (field.element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: mistyped(field, "a string")

    private fun boolean(field: Field): Boolean? =
        unquoted(field)?.toBooleanStrictOrNull() ?: mistyped(field, "true or false")

    private fun int(field: Field): Int? = unquoted(field)?.toIntOrNull() ?: mistyped(field, "a whole number")

    private fun long(field: Field): Long? = unquoted(field)?.toLongOrNull() ?: mistyped(field, "a whole number")

    private fun double(field: Field): Double? = unquoted(field)?.toDoubleOrNull() ?: mistyped(field, "a number")

    private fun positiveInt(field: Field): Int? = int(field)?.let { positive(field, it.toLong())?.toInt() }

    private fun positiveLong(field: Field): Long? = long(field)?.let { positive(field, it) }

    private fun positive(field: Field, value: Long): Long? {
        if (value > 0) return value
        reject(field.pointer, "must be positive, was $value")
        return null
    }

    private fun elementsOf(field: Field): JsonArray? = field.element as? JsonArray ?: mistyped(field, "an array")

    private fun fieldsOf(field: Field): Fields? = fieldsOf(field.pointer, field.element)

    private fun fieldsOf(pointer: String, element: JsonElement): Fields? =
        (element as? JsonObject)?.let { Fields(pointer, it) }
            ?: mistyped(Field(pointer, element), "an object")

    private fun unquoted(field: Field): String? =
        (field.element as? JsonPrimitive)?.takeIf { !it.isString }?.content

    private fun <T> mistyped(field: Field, expected: String): T? {
        reject(field.pointer, "expected $expected, found ${describe(field.element)}")
        return null
    }

    private fun describe(element: JsonElement): String = when (element) {
        is JsonArray -> "an array"
        is JsonObject -> "an object"
        is JsonPrimitive -> if (element.isString) "the string \"${element.content}\"" else element.content
    }

    private fun unknownToken(found: String, expected: Collection<String>): String =
        "unknown value \"$found\", expected one of: ${expected.joinToString(", ")}"

    private fun reject(pointer: String, message: String) {
        errors += ProfileIssue(pointer, message)
    }

    private fun child(pointer: String, key: String): String = if (pointer.isEmpty()) key else "$pointer.$key"

    private class Field(val pointer: String, val element: JsonElement) {
        fun at(index: Int, element: JsonElement) = Field("$pointer[$index]", element)
    }

    // Recording every key read is what lets `rejectUnknown` catch a typo instead of ignoring it.
    private inner class Fields(val pointer: String, private val obj: JsonObject) {

        private val read = mutableSetOf<String>()

        fun optional(key: String): Field? {
            read += key
            return obj[key]?.let { Field(child(pointer, key), it) }
        }

        fun required(key: String): Field? {
            optional(key)?.let { return it }
            reject(pointer, "missing required key \"$key\"")
            return null
        }

        fun rejectUnknown() {
            for (key in obj.keys - read) reject(child(pointer, key), "unknown key")
        }
    }
}
