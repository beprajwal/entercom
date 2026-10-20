package com.beprajwal.entercom.background

import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicLong

data class LifecycleToken(val generation: Long)
sealed interface RestoreDecision {
    data object Active : RestoreDecision
    data object Empty : RestoreDecision
    data class Recoverable(val reason: String) : RestoreDecision
}

/** Process lifetime identity source; an old owner's teardown cannot retire a newer service. */
class SessionGenerations {
    private val current=AtomicLong(0)
    fun next():Long=current.incrementAndGet()
    fun isCurrent(generation:Long):Boolean=current.get()==generation
    fun retire(generation:Long) { current.compareAndSet(generation,generation+1) }
    companion object { val process=SessionGenerations() }
}

/** Main-owned generation policy. The supplied loader delegates to A4's existing serialized owner.
 * No saved selection is mutated here; foreground promotion and physical resources belong to the service. */
class OnAirLifecycle(private val generations:SessionGenerations=SessionGenerations.process) : AutoCloseable {
    private var active:LifecycleToken? = null
    private var closed = false
    var phase: BackgroundPhase = BackgroundPhase.NoLoop
        private set
    fun beginSession(): LifecycleToken? {
        if (closed) return null
        val token=LifecycleToken(generations.next())
        active=token
        phase = BackgroundPhase.Restoring
        return token
    }
    fun isCurrent(token: LifecycleToken): Boolean = !closed && active == token && generations.isCurrent(token.generation)
    fun markOnAir(token: LifecycleToken): Boolean {
        if (!isCurrent(token)) return false
        phase = BackgroundPhase.OnAir
        return true
    }
    /** Call before old stack/power/mic cleanup, so its late callbacks cannot touch a replacement. */
    fun retire() {
        if (closed) return
        active?.let { generations.retire(it.generation) }
        active=null
        phase = BackgroundPhase.NoLoop
    }
    suspend fun restore(load: suspend () -> RestoreDecision, activate: (LifecycleToken) -> Unit): RestoreDecision? {
        if (closed || phase == BackgroundPhase.Restoring || phase == BackgroundPhase.OnAir) return null
        val token = beginSession() ?: return null
        try {
            val decision = load()
            if (!isCurrent(token)) return null
            when (decision) {
                RestoreDecision.Active -> {
                    activate(token)
                    if (!isCurrent(token)) return null
                    phase = BackgroundPhase.OnAir
                }
                RestoreDecision.Empty -> phase = BackgroundPhase.NoLoop
                is RestoreDecision.Recoverable -> phase = BackgroundPhase.Recoverable
            }
            return decision
        } catch (cancelled: CancellationException) {
            if (isCurrent(token)) retire()
            throw cancelled
        } catch (_: Exception) {
            if (!isCurrent(token)) return null
            phase = BackgroundPhase.Recoverable
            return RestoreDecision.Recoverable("LOOP NOT READY")
        }
    }
    override fun close() {
        if (closed) return
        retire()
        closed = true
        phase = BackgroundPhase.NoLoop
    }
}
