package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.NodeId
import com.google.gson.JsonObject

/** The Swift tests' `Fixtures` and `StarterFixtures`, and the JSON forms the golden vectors use. */
object LoopFixtures {
    val loopId = LoopId.of(ByteArray(16) { it.toByte() })!!
    val keyBytes = ByteArray(32) { (0xA0 + it).toByte() }
    val editor = NodeId(0x0102030405060708uL)

    fun config(name: String = "SUNDAY RIDE", template: LoopTemplate = LoopTemplate.RIDE, version: UInt = 1u, editor: NodeId = this.editor) =
        LoopConfig(name, template, version, editor)

    val loop: Loop get() = Loop(loopId, keyBytes, config())

    val starterSeed = ByteArray(32) { (0x40 + it).toByte() }
    val starterPublicKey: ByteArray get() = Loop.publicKeyFor(starterSeed)
    val starterNode = NodeId(0x1111222233334444uL)

    /** 2026-10-19 08:00:00.123 UTC */
    const val STARTED_AT_MILLIS = 1_792_396_800_123L

    val starter: LoopStarter get() = LoopStarter(starterPublicKey, starterNode, "ANA", STARTED_AT_MILLIS.toULong())
    val starterLoop: Loop get() = Loop(loopId, keyBytes, config(), starter, starterSeed)
    val memberLoop: Loop get() = Loop(loopId, keyBytes, config(), starter)

    // JSON forms (FixturesLoopTests.swift)

    fun config(json: JsonObject): LoopConfig {
        val keys = json.getAsJsonArray("keys").map { it.asJsonObject.let { k -> PresetKey(k.str("label"), k.bool("urgent")) } }
        val template = LoopTemplate(TemplateId.fromRaw(json.int("template").toUByte())!!, keys)
        return LoopConfig(json.str("name"), template, json.get("version").asLong.toUInt(), NodeId(json.u64("editor")))
    }

    fun starter(json: JsonObject): LoopStarter =
        LoopStarter(json.bytes("publicKey"), NodeId(json.u64("nodeId")), json.str("name"), json.u64("startedAtMillis"))

    fun loop(json: JsonObject, signingKey: ByteArray? = null): Loop = Loop(
        LoopId.of(json.bytes("loopId"))!!, json.bytes("key"), config(json.obj("config")),
        if (json.isNull("starter")) null else starter(json.obj("starter")), signingKey,
    )
}
