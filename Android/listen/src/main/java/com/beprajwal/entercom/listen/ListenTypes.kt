package com.beprajwal.entercom.listen

enum class ListenTrigger { Wake, Button }
sealed interface CommandResult {
    data class Preset(val label: String) : CommandResult
    class Clip(samples: FloatArray) : CommandResult {
        private val owned = samples.copyOf()
        val samples: FloatArray get() = owned.copyOf()
        override fun equals(other: Any?) = other is Clip && owned.contentEquals(other.owned)
        override fun hashCode() = owned.contentHashCode()
    }
    data object Silence : CommandResult
    data object Cancelled : CommandResult
}
data class AudioFeed(val run: Long, val firstFrame: Long, val samples: FloatArray)
