package com.beprajwal.entercom.loop

import com.beprajwal.entercom.core.NodeId
import com.beprajwal.entercom.core.Text

/** Saved membership, including first-heard names and authenticated nodes. */
data class SavedLoop(
    val loop: Loop,
    val joinedAtMillis: Long,
    val lastOnAirMillis: Long? = null,
    val membersSeen: List<String> = emptyList(),
    val nodesSeen: Set<NodeId> = emptySet(),
)

sealed interface PastReason {
    data class EndedBy(val name: String) : PastReason
    data object Left : PastReason
}

/** History deliberately retains neither the loop key nor its signing seed. */
data class PastLoop(
    val loopId: LoopId,
    val name: String,
    val templateId: TemplateId,
    val keys: List<PresetKey>,
    val starterName: String?,
    val startedByYou: Boolean,
    val joinedAtMillis: Long,
    val endedAtMillis: Long,
    val reason: PastReason,
    val members: List<String>,
) {
    val wasEnded: Boolean get() = reason is PastReason.EndedBy
    val template: LoopTemplate?
        get() = try { LoopTemplate.decoding(templateId, keys) } catch (_: LoopModelException) { null }
}

enum class LoopLibraryError { ENDED }
class LoopLibraryException(val error: LoopLibraryError) : Exception(error.name)

/**
 * Pure saved/on-air/history snapshots, matching Swift LoopLibrary.
 *
 * Loop.config is mutable in the existing model. Inputs and queried records
 * are detached so callers cannot alter a committed library through that alias.
 * All operations leave the previous snapshot intact; persistence belongs to LoopStore.
 */
class LoopLibrary(
    saved: List<SavedLoop> = emptyList(),
    activeId: LoopId? = null,
    past: List<PastLoop> = emptyList(),
    endedLoopIds: Set<LoopId> = emptySet(),
) {
    private val entries = saved.map { it.detached() }
    private val history = past.map { it.detached() }
    private val tombstones = endedLoopIds.toSet() + history.filter { it.wasEnded }.map { it.loopId }

    val activeId: LoopId? = activeId?.takeIf { id -> entries.any { it.loop.loopId == id } }
    val saved: List<SavedLoop> get() = entries.map { it.detached() }
    val past: List<PastLoop> get() = history.map { it.detached() }
    val endedLoopIds: Set<LoopId> get() = tombstones.toSet()
    val active: SavedLoop? get() = activeId?.let { saved(it) }

    fun saved(id: LoopId): SavedLoop? = entries.firstOrNull { it.loop.loopId == id }?.detached()
    fun hasEnded(id: LoopId): Boolean = id in tombstones

    /** Rejoin preserves the saved key, signing seed, history and newest config. */
    fun add(loop: Loop, nowMillis: Long): LoopLibrary {
        val existing = entries.firstOrNull { it.loop.loopId == loop.loopId }
        val next = if (existing != null) {
            val mine = existing.loop
            // A key holder may claim to be starter, so also require a node heard on this loop.
            val starter = mine.starter ?: loop.starter?.takeIf {
                Crypto.constantTimeEquals(mine.keyData, loop.keyData) && it.nodeId in existing.nodesSeen
            }
            val merged = Loop(mine.loopId, mine.keyData, LoopConfig.merge(mine.config, loop.config), starter, mine.signingKey)
            withEntries(entries.map { if (it === existing) it.copy(loop = merged) else it })
        } else {
            if (hasEnded(loop.loopId)) throw LoopLibraryException(LoopLibraryError.ENDED)
            LoopLibrary(entries + SavedLoop(loop, nowMillis), activeId,
                history.filterNot { it.loopId == loop.loopId }, tombstones)
        }
        return next.activate(loop.loopId, nowMillis)
    }

    /** Switching stamps the loop taken off air; activating the same loop changes nothing. */
    fun activate(id: LoopId, nowMillis: Long): LoopLibrary {
        if (entries.none { it.loop.loopId == id } || activeId == id) return this
        val next = entries.map { if (it.loop.loopId == activeId) it.copy(lastOnAirMillis = nowMillis) else it }
        return LoopLibrary(next, id, history, tombstones)
    }

    fun update(loop: Loop): LoopLibrary {
        if (entries.none { it.loop.loopId == loop.loopId }) return this
        return withEntries(entries.map { if (it.loop.loopId == loop.loopId) it.copy(loop = loop) else it })
    }

    fun noteMembers(names: Iterable<String>, id: LoopId): LoopLibrary {
        val entry = entries.firstOrNull { it.loop.loopId == id } ?: return this
        val members = entry.membersSeen.toMutableList()
        val seen = members.mapTo(mutableSetOf(), ::nameKey)
        for (raw in names) {
            val name = raw.trim(Text::isWhitespace)
            if (name.isNotEmpty() && seen.add(nameKey(name))) members += name
        }
        if (members.size == entry.membersSeen.size) return this
        return withEntries(entries.map { if (it === entry) it.copy(membersSeen = members) else it })
    }

    fun noteNodes(nodes: Iterable<NodeId>, id: LoopId): LoopLibrary {
        val entry = entries.firstOrNull { it.loop.loopId == id } ?: return this
        val next = entry.nodesSeen + nodes
        if (next == entry.nodesSeen) return this
        return withEntries(entries.map { if (it === entry) it.copy(nodesSeen = next) else it })
    }

    /** Retire removes secrets from this snapshot; ended IDs outlive removable history. */
    fun retire(id: LoopId, reason: PastReason, nowMillis: Long): LoopLibrary {
        val entry = entries.firstOrNull { it.loop.loopId == id } ?: return this
        val loop = entry.loop
        val record = PastLoop(id, loop.name, loop.template.id, loop.template.keys, loop.starter?.name,
            loop.isStarter, entry.joinedAtMillis, nowMillis, reason, entry.membersSeen)
        return LoopLibrary(entries.filterNot { it.loop.loopId == id }, activeId?.takeUnless { it == id },
            listOf(record) + history.filterNot { it.loopId == id },
            if (record.wasEnded) tombstones + id else tombstones)
    }

    /** Authenticate before constructing any changed snapshot, using the starter's signed time. */
    fun applyEnd(payload: ByteArray, id: LoopId): LoopLibrary {
        val loop = entries.firstOrNull { it.loop.loopId == id }?.loop ?: return this
        val end = loop.verifyEnd(payload)
        return retire(id, PastReason.EndedBy(end.endedBy), end.endedAtMillis.toLong())
    }

    fun removePast(id: LoopId): LoopLibrary {
        if (history.none { it.loopId == id }) return this
        return LoopLibrary(entries, activeId, history.filterNot { it.loopId == id }, tombstones)
    }

    private fun withEntries(next: List<SavedLoop>) = LoopLibrary(next, activeId, history, tombstones)

    override fun equals(other: Any?): Boolean = other is LoopLibrary && entries == other.entries &&
        activeId == other.activeId && history == other.history && tombstones == other.tombstones

    override fun hashCode(): Int = listOf(entries, activeId, history, tombstones).hashCode()
}

// Foundation's locale-independent case folding expands ß/ligatures and folds
// capital ẞ through lowercase first, but does not merge Turkish dotless ı with I.
private fun nameKey(name: String): String = Text.canonical(
    name.split('ı').joinToString("ı") { Text.uppercased(Text.lowercased(it)) },
)

private fun SavedLoop.detached(): SavedLoop = copy(
    loop = loop.detached(), membersSeen = membersSeen.toList(), nodesSeen = nodesSeen.toSet(),
)

private fun PastLoop.detached(): PastLoop = copy(keys = keys.toList(), members = members.toList())

private fun Loop.detached(): Loop {
    val copiedConfig = LoopConfig(config.name, LoopTemplate(config.template.id, config.template.keys), config.version, config.editor)
    return Loop(loopId, keyData, copiedConfig, starter, signingKey)
}
