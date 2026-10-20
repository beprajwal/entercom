package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.Hex
import com.beprajwal.entercom.core.NodeId
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Base64

/** Format-2 metadata only. Secret material never enters this representation. */
internal data class LoopIndex(
    val activeLoopId: LoopId?,
    val saved: List<LoopRecord>,
    val past: List<PastLoop>,
    val endedLoopIds: Set<LoopId>,
) {
    companion object {
        fun decode(bytes: ByteArray): LoopIndex {
            val reader = JsonReader(StringReader(bytes.decodeToString(throwOnInvalidSequence = true))).apply { strictness = Strictness.STRICT }
            val json = reader.use {
                val value = JsonParser.parseReader(it)
                require(it.peek() == JsonToken.END_DOCUMENT) { "trailing index content" }
                value.asJsonObject
            }
            require(json.number("format").toInt() == 2 && json.number("format") == "2") { "unsupported loop index format" }
            return LoopIndex(
                json.optional("activeLoopId")?.let(::loopId),
                json.array("saved").map { saved(it.asJsonObject) },
                json.array("past").map { past(it.asJsonObject) },
                json.optional("endedLoopIds")?.asJsonArray?.map(::loopId)?.toSet() ?: emptySet(),
            )
        }

        fun encode(library: LoopLibrary): ByteArray = JsonObject().apply {
            addProperty("format", 2)
            library.activeId?.let { addProperty("activeLoopId", it.hex) }
            add("saved", array(library.saved.map { saved(it) }))
            add("past", array(library.past.map { past(it) }))
            add("endedLoopIds", array(library.endedLoopIds.sortedBy { it.hex }.map { JsonPrimitive(it.hex) }))
        }.toString().encodeToByteArray()

        private fun saved(json: JsonObject): LoopRecord {
            val templateId = template(json.number("templateId"))
            val config = LoopConfig(json.string("name"), LoopTemplate.decoding(templateId, keys(json.array("keys"))),
                json.number("version").toUInt(), NodeId(json.number("editor").toULong()))
            val starter = json.optional("starter")?.asJsonObject?.let {
                LoopStarter(Base64.getDecoder().decode(it.string("publicKey")), NodeId(it.number("nodeId").toULong()),
                    it.string("name"), it.number("startedAtMillis").toULong())
            }
            return LoopRecord(loopId(json.required("loopId")), config, starter, date(json.required("joinedAt")),
                json.optional("lastOnAir")?.let(::date), strings(json.array("membersSeen")),
                json.optional("nodesSeen")?.asJsonArray?.map { NodeId(number(it).toULong()) }?.toSet() ?: emptySet())
        }

        private fun saved(entry: SavedLoop): JsonObject = JsonObject().apply {
            val loop = entry.loop
            addProperty("loopId", loop.loopId.hex)
            addProperty("name", loop.name)
            addProperty("templateId", loop.template.id.raw.toInt())
            add("keys", keys(loop.template.keys))
            addProperty("version", loop.config.version.toLong())
            add("editor", unsigned(loop.config.editor.raw))
            loop.starter?.let { starter ->
                add("starter", JsonObject().apply {
                    addProperty("publicKey", Base64.getEncoder().encodeToString(starter.publicKey))
                    add("nodeId", unsigned(starter.nodeId.raw))
                    addProperty("name", starter.name)
                    add("startedAtMillis", unsigned(starter.startedAtMillis))
                })
            }
            add("joinedAt", date(entry.joinedAtMillis))
            entry.lastOnAirMillis?.let { add("lastOnAir", date(it)) }
            add("membersSeen", array(entry.membersSeen.map(::JsonPrimitive)))
            add("nodesSeen", array(entry.nodesSeen.sorted().map { unsigned(it.raw) }))
        }

        private fun past(json: JsonObject): PastLoop {
            val reason = json.required("reason").asJsonObject
            require(reason.size() == 1) { "bad past reason" }
            val parsed = if (reason.has("left")) {
                require(reason.required("left").asJsonObject.size() == 0)
                PastReason.Left
            } else {
                PastReason.EndedBy(reason.required("endedBy").asJsonObject.string("_0"))
            }
            return PastLoop(loopId(json.required("loopId")), json.string("name"), template(json.number("templateId")),
                keys(json.array("keys")), json.optional("starterName")?.let(::string), json.boolean("startedByYou"),
                date(json.required("joinedAt")), date(json.required("endedAt")), parsed, strings(json.array("members")))
        }

        private fun past(record: PastLoop): JsonObject = JsonObject().apply {
            addProperty("loopId", record.loopId.hex)
            addProperty("name", record.name)
            addProperty("templateId", record.templateId.raw.toInt())
            add("keys", keys(record.keys))
            record.starterName?.let { addProperty("starterName", it) }
            addProperty("startedByYou", record.startedByYou)
            add("joinedAt", date(record.joinedAtMillis))
            add("endedAt", date(record.endedAtMillis))
            add("reason", JsonObject().apply {
                when (val reason = record.reason) {
                    PastReason.Left -> add("left", JsonObject())
                    is PastReason.EndedBy -> add("endedBy", JsonObject().apply { addProperty("_0", reason.name) })
                }
            })
            add("members", array(record.members.map(::JsonPrimitive)))
        }

        private val referenceEpoch = BigDecimal("978307200")
        private fun date(millis: Long): JsonPrimitive = JsonPrimitive(BigDecimal.valueOf(millis).movePointLeft(3).subtract(referenceEpoch))
        private fun date(value: JsonElement): Long = BigDecimal(number(value)).add(referenceEpoch).movePointRight(3)
            .setScale(0, RoundingMode.HALF_UP).longValueExact()
        private fun unsigned(value: ULong): JsonPrimitive = JsonPrimitive(value.toString().toBigInteger())
        private fun loopId(value: JsonElement): LoopId {
            val hex = string(value)
            require(hex.length == LoopId.SIZE * 2)
            return requireNotNull(Hex.decode(hex)?.let(LoopId::of)) { "bad loop id" }
        }
        private fun template(raw: String): TemplateId = requireNotNull(TemplateId.fromRaw(raw.toUByte())) { "bad template id" }
        private fun keys(json: JsonArray): List<PresetKey> = json.map {
            val key = it.asJsonObject
            PresetKey(key.string("label"), key.boolean("urgent"))
        }
        private fun keys(keys: List<PresetKey>): JsonArray = array(keys.map { key ->
            JsonObject().apply { addProperty("label", key.label); addProperty("urgent", key.urgent) }
        })
        private fun array(values: List<JsonElement>): JsonArray = JsonArray().apply { values.forEach(::add) }
        private fun strings(array: JsonArray): List<String> = array.map(::string)
        private fun string(value: JsonElement): String {
            require(value.isJsonPrimitive && value.asJsonPrimitive.isString) { "expected string" }
            return value.asString
        }
        private fun number(value: JsonElement): String {
            require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber) { "expected number" }
            return value.asString
        }
        private fun JsonObject.required(name: String): JsonElement = requireNotNull(get(name)?.takeUnless { it.isJsonNull }) { "missing $name" }
        private fun JsonObject.optional(name: String): JsonElement? = get(name)?.takeUnless { it.isJsonNull }
        private fun JsonObject.string(name: String): String = string(required(name))
        private fun JsonObject.number(name: String): String = number(required(name))
        private fun JsonObject.array(name: String): JsonArray = required(name).asJsonArray
        private fun JsonObject.boolean(name: String): Boolean {
            val value = required(name)
            require(value.isJsonPrimitive && value.asJsonPrimitive.isBoolean) { "expected boolean" }
            return value.asBoolean
        }
    }
}

internal data class LoopRecord(
    val loopId: LoopId,
    val config: LoopConfig,
    val starter: LoopStarter?,
    val joinedAtMillis: Long,
    val lastOnAirMillis: Long?,
    val membersSeen: List<String>,
    val nodesSeen: Set<NodeId>,
)
