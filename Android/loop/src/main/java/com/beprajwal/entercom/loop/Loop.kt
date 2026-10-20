package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.Hex
import com.beprajwal.entercom.core.NodeId
import com.beprajwal.entercom.core.Text
import com.beprajwal.entercom.core.TextPreset
import com.google.crypto.tink.subtle.Ed25519Sign
import java.text.Normalizer

/**
 * Why a loop, template or config was rejected. Shared by the model
 * constructors and every decoder that builds them from untrusted bytes.
 */
sealed class LoopModelError {
    /** A template must have exactly [LoopTemplate.KEY_COUNT] keys. */
    data class WrongKeyCount(val count: Int) : LoopModelError()

    /** A template must have exactly one urgent key; carries how many it had. */
    data class UrgentCount(val count: Int) : LoopModelError()

    /** The label at [index] is empty or longer than [PresetKey.MAX_LABEL_BYTES]. */
    data class LabelLength(val index: Int) : LoopModelError()

    /** The label at [index] repeats an earlier key's (ignoring case). */
    data class DuplicateLabel(val index: Int) : LoopModelError()

    /** The loop name (or the starter's name) is longer than [LoopConfig.MAX_NAME_BYTES]. */
    data object NameTooLong : LoopModelError()

    /** A starter's public key must be 32 bytes. */
    data object BadStarterKey : LoopModelError()
}

class LoopModelException(val error: LoopModelError) : Exception(error.toString())

/** 16 random bytes naming a loop. Not secret: the key is what keeps strangers out. */
class LoopId private constructor(private val raw: ByteArray) {
    val bytes: ByteArray get() = raw.copyOf()

    /** Lower-case hex. */
    val hex: String get() = Hex.encode(raw)

    override fun equals(other: Any?) = other is LoopId && raw.contentEquals(other.raw)
    override fun hashCode() = raw.contentHashCode()
    override fun toString() = "LoopId($hex)"

    companion object {
        const val SIZE = 16

        /** Null unless [bytes] is exactly 16 bytes. */
        fun of(bytes: ByteArray): LoopId? = if (bytes.size == SIZE) LoopId(bytes.copyOf()) else null

        fun random(): LoopId = LoopId(Crypto.randomBytes(SIZE))
    }
}

/** Which template a loop's keys came from; [raw] is the template byte on the wire. */
enum class TemplateId(val raw: UByte, val displayName: String) {
    RIDE(1u, "RIDE"),
    TREK(2u, "TREK"),
    HOME(3u, "HOME"),
    CUSTOM(4u, "CUSTOM"),
    ;

    companion object {
        fun fromRaw(raw: UByte): TemplateId? = entries.firstOrNull { it.raw == raw }
    }
}

/** One of the six keys on the Talk screen. It travels as text (see [TextPreset]). */
data class PresetKey(val label: String, val urgent: Boolean = false) {
    fun toTextPreset(): TextPreset = TextPreset(label, urgent)

    /** Labels compare as Swift strings do: canonically equivalent ones are equal. */
    override fun equals(other: Any?) =
        other is PresetKey && urgent == other.urgent && Text.canonical(label) == Text.canonical(other.label)

    override fun hashCode() = Text.canonical(label).hashCode() * 31 + urgent.hashCode()

    companion object {
        const val MAX_LABEL_BYTES = TextPreset.MAX_LABEL_BYTES
    }
}

/**
 * The six keys of a loop: labels of 1…16 UTF-8 bytes, unique ignoring case,
 * exactly one urgent key. The constructor throws [LoopModelException].
 */
class LoopTemplate(val id: TemplateId, keys: List<PresetKey>) {
    val keys: List<PresetKey> = keys.toList()

    init {
        if (keys.size != KEY_COUNT) fail(LoopModelError.WrongKeyCount(keys.size))
        keys.forEachIndexed { index, key ->
            if (Text.utf8Size(key.label) !in 1..PresetKey.MAX_LABEL_BYTES) fail(LoopModelError.LabelLength(index))
        }
        firstDuplicate(keys.map { it.label })?.let { fail(LoopModelError.DuplicateLabel(it)) }
        val urgent = keys.count { it.urgent }
        if (urgent != 1) fail(LoopModelError.UrgentCount(urgent))
    }

    override fun equals(other: Any?) = other is LoopTemplate && id == other.id && keys == other.keys
    override fun hashCode() = id.hashCode() * 31 + keys.hashCode()
    override fun toString() = "LoopTemplate($id, $keys)"

    companion object {
        const val KEY_COUNT = 6

        /**
         * A template read back from storage or received from a member: keys
         * saved before labels had to differ get ` 2`, ` 3` … so the loop still loads.
         */
        fun decoding(id: TemplateId, keys: List<PresetKey>): LoopTemplate = LoopTemplate(id, dedupingLabels(keys))

        /**
         * Swift compares `label.uppercased()` in a `Set<String>`, where
         * canonically equivalent strings are equal: upper-case, then NFC.
         */
        private fun caseKey(label: String) = Normalizer.normalize(Text.uppercased(label), Normalizer.Form.NFC)

        /** The index of the first label that repeats an earlier one, ignoring case. */
        fun firstDuplicate(labels: List<String>): Int? {
            val seen = HashSet<String>()
            labels.forEachIndexed { index, label -> if (!seen.add(caseKey(label))) return index }
            return null
        }

        /** Each repeated label gets the first free ` 2`, ` 3` …, trimmed on a character boundary to fit. */
        fun dedupingLabels(keys: List<PresetKey>): List<PresetKey> {
            val seen = HashSet<String>()
            return keys.map { key -> if (seen.add(caseKey(key.label))) key else renamed(key, seen) }
        }

        private fun renamed(key: PresetKey, seen: MutableSet<String>): PresetKey {
            var n = 2
            while (true) {
                val suffix = " $n"
                val candidate = Text.trimmed(key.label, maxOf(0, PresetKey.MAX_LABEL_BYTES - Text.utf8Size(suffix))) + suffix
                if (seen.add(caseKey(candidate))) return key.copy(label = candidate)
                n += 1
            }
        }

        private fun builtIn(id: TemplateId, labels: List<String>, urgent: Int) =
            LoopTemplate(id, labels.mapIndexed { i, label -> PresetKey(label, i == urgent) })

        val RIDE = builtIn(TemplateId.RIDE, listOf("STOPPING", "HAZARD", "REGROUP", "PUNCTURE", "LEFT", "RIGHT"), urgent = 1)
        val TREK = builtIn(TemplateId.TREK, listOf("WAIT UP", "HELP", "WATER", "REST", "WHICH WAY?", "ALL GOOD"), urgent = 1)
        val HOME = builtIn(TemplateId.HOME, listOf("DINNER", "HELP", "COME HERE", "ON MY WAY", "CALL ME", "DOOR"), urgent = 1)

        /** The templates offered by "WHAT'S IT FOR?". CUSTOM is built from the key editor. */
        val builtIns: List<LoopTemplate> = listOf(RIDE, TREK, HOME)
    }
}

/**
 * Everything about a loop that members may edit: name, template, and a
 * last-writer-wins stamp (higher [version], then higher [editor]).
 */
class LoopConfig(val name: String, val template: LoopTemplate, val version: UInt, val editor: NodeId) {
    init {
        if (Text.utf8Size(name) > MAX_NAME_BYTES) fail(LoopModelError.NameTooLong)
    }

    /** Whether this config wins over [other]: higher version, then higher editor. Equal stamps don't supersede. */
    fun supersedes(other: LoopConfig): Boolean =
        version > other.version || (version == other.version && editor.raw > other.editor.raw)

    /** A member's edit: the next version, stamped with that member. */
    fun edited(by: NodeId, name: String? = null, template: LoopTemplate? = null): LoopConfig =
        LoopConfig(name ?: this.name, template ?: this.template, if (version == UInt.MAX_VALUE) version else version + 1u, by)

    override fun equals(other: Any?) =
        other is LoopConfig && Text.canonical(name) == Text.canonical(other.name) && template == other.template &&
            version == other.version && editor == other.editor

    override fun hashCode() = listOf(Text.canonical(name), template, version, editor).hashCode()
    override fun toString() = "LoopConfig($name, ${template.id}, v$version, $editor)"

    companion object {
        const val MAX_NAME_BYTES = 32

        /** Trims [name] on a character boundary to fit [MAX_NAME_BYTES], for text fields. */
        fun fittingName(name: String): String = Text.trimmed(name, MAX_NAME_BYTES)
    }
}

/**
 * Who started a loop, as every member learns it from the invite: the public
 * half of the starter's Ed25519 key, its node, its name and when it started.
 */
class LoopStarter(publicKey: ByteArray, val nodeId: NodeId, val name: String, val startedAtMillis: ULong) {
    private val key = publicKey.copyOf()

    /** Raw Ed25519 public key. Only its length is checked, as CryptoKit does (`invite.json` pins it). */
    val publicKey: ByteArray get() = key.copyOf()

    init {
        if (key.size != PUBLIC_KEY_SIZE) fail(LoopModelError.BadStarterKey)
        if (Text.utf8Size(name) > LoopConfig.MAX_NAME_BYTES) fail(LoopModelError.NameTooLong)
    }

    override fun equals(other: Any?) =
        other is LoopStarter && key.contentEquals(other.key) && nodeId == other.nodeId && name == other.name &&
            startedAtMillis == other.startedAtMillis

    override fun hashCode() = listOf(key.contentHashCode(), nodeId, name, startedAtMillis).hashCode()
    override fun toString() = "LoopStarter($name, $nodeId, $startedAtMillis)"

    companion object {
        const val PUBLIC_KEY_SIZE = 32
    }
}

/**
 * A loop this device belongs to. [keyData] is the root key every payload is
 * sealed under; it leaves the device only inside an invite. [signingKey] (a
 * 32-byte Ed25519 seed) exists only on the starter's phone.
 */
class Loop(
    val loopId: LoopId,
    key: ByteArray,
    var config: LoopConfig,
    val starter: LoopStarter? = null,
    signingKey: ByteArray? = null,
) {
    private val keyBytes = key.copyOf()
    private val seed = signingKey?.copyOf()

    init {
        require(keyBytes.size == KEY_SIZE) { "a loop key is 256 bits" }
        require(seed == null || (starter != null && publicKeyFor(seed).contentEquals(starter.publicKey))) {
            "the signing key must be the starter's"
        }
    }

    /** The raw key bytes, for the key store and the invite. */
    val keyData: ByteArray get() = keyBytes.copyOf()

    /** The starter's Ed25519 seed, on the starter's phone only. */
    val signingKey: ByteArray? get() = seed?.copyOf()

    val name: String get() = config.name
    val template: LoopTemplate get() = config.template

    /** Whether this phone started the loop (holds the signing key), so it alone may end it. */
    val isStarter: Boolean get() = seed != null

    /** The loop as a member holds it (what an invite gives a joiner). */
    val withoutSigningKey: Loop get() = Loop(loopId, keyBytes, config, starter)

    override fun equals(other: Any?): Boolean =
        other is Loop && loopId == other.loopId && config == other.config && starter == other.starter &&
            Crypto.constantTimeEquals(keyBytes, other.keyBytes) &&
            (seed == null && other.seed == null || seed != null && other.seed != null && Crypto.constantTimeEquals(seed, other.seed))

    override fun hashCode() = listOf(loopId, config, starter).hashCode()
    override fun toString() = "Loop(${loopId.hex}, $config, starter=$starter, isStarter=$isStarter)"

    companion object {
        const val KEY_SIZE = 32

        /** The Ed25519 public key for a 32-byte seed. */
        fun publicKeyFor(seed: ByteArray): ByteArray = Ed25519Sign.KeyPair.newKeyPairFromSeed(seed).publicKey

        /**
         * Starts a new loop with a fresh random id, key and signing key, version
         * 1; this phone ([editor], [starterName]) is its starter.
         */
        fun create(
            name: String,
            template: LoopTemplate,
            editor: NodeId,
            starterName: String = "",
            nowMillis: Long = System.currentTimeMillis(),
        ): Loop {
            val pair = Ed25519Sign.KeyPair.newKeyPair()
            val starter = LoopStarter(pair.publicKey, editor, LoopConfig.fittingName(starterName), maxOf(0L, nowMillis).toULong())
            return Loop(
                LoopId.random(), Crypto.randomBytes(KEY_SIZE),
                LoopConfig(LoopConfig.fittingName(name), template, 1u, editor), starter, pair.privateKey,
            )
        }
    }
}

private fun fail(error: LoopModelError): Nothing = throw LoopModelException(error)
