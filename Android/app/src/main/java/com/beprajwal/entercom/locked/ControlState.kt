package com.beprajwal.entercom.locked

/** Derived controls stay in the process store. Never persist a talking state or a former loop action. */
data class ControlState(
    val loopName: String? = null,
    val talking: Boolean = false,
    val talkUntilMillis: Long? = null,
    val keys: List<LockedKey> = emptyList(),
    val pressed: Pressed? = null,
) {
    data class Pressed(val index: Int, val value: String, val untilMillis: Long)
    val talkValue: String get() = loopName ?: NO_LOOP_VALUE
    fun presetDisplay(ref: KeyRef?, nowMillis: Long): PresetDisplay {
        fun absent() = PresetDisplay(ref?.label ?: "KEY",ref?.urgent ?: true,NO_LOOP_VALUE,false,null)
        if(loopName==null) return absent()
        return when(val choice=LockedKeyChoice.resolve(ref,keys,true)) {
            LockedKeyChoice.None -> absent()
            is LockedKeyChoice.Exact -> {
                val key=choice.key
                val showing=pressed?.takeIf { it.index==key.index && it.untilMillis>nowMillis }
                PresetDisplay(key.label,key.urgent,showing?.value ?: talkValue,showing!=null,key)
            }
            is LockedKeyChoice.FellBack -> PresetDisplay(choice.to.label,choice.to.urgent,"${choice.from} GONE",false,choice.to)
        }
    }
    companion object {
        val noLoop = ControlState()
        const val PRESSED_FOR_MILLIS = 3000L
        const val NO_LOOP_VALUE = "NO LOOP"
        fun defaultKey(keys: List<LockedKey>): LockedKey? = keys.firstOrNull { it.urgent } ?: keys.firstOrNull()
        fun sentValue(line: LockedLine?, label: String): String {
            val text=line?.text ?: return "SENT"
            val prefix="YOU · $label"
            if(!text.startsWith(prefix)) return "SENT"
            val tail=text.substring(prefix.length)
            if(!tail.startsWith(" · ")) return "SENT"
            val rest=tail.substring(3)
            return if(rest.startsWith("✓")) "SENT $rest" else rest
        }
        fun keyId(ref: KeyRef) = (if(ref.urgent) "U:" else "N:")+ref.label
        fun parseKeyRef(id: String): KeyRef? {
            if(id.length<=2 || (!id.startsWith("U:") && !id.startsWith("N:"))) return null
            return KeyRef(id.substring(2),id.startsWith("U:"))
        }
    }
}
data class PresetDisplay(val label: String, val urgent: Boolean, val value: String, val pressed: Boolean, val sends: LockedKey?)
sealed interface LockedKeyChoice {
    data class Exact(val key: LockedKey) : LockedKeyChoice
    data class FellBack(val from: String, val to: LockedKey) : LockedKeyChoice
    data object None : LockedKeyChoice
    companion object {
        fun resolve(ref: KeyRef?, keys: List<LockedKey>, fallback: Boolean): LockedKeyChoice {
            if(ref==null || ref.label.isEmpty()) return ControlState.defaultKey(keys)?.let(::Exact) ?: None
            keys.firstOrNull { it.label==ref.label && it.urgent==ref.urgent }?.let { return Exact(it) }
            val replacement=if(fallback) ControlState.defaultKey(keys) else null
            return replacement?.let { FellBack(ref.label,it) } ?: None
        }
    }
}
