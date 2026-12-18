package com.phoneuse.voice

import java.util.concurrent.atomic.AtomicLong

internal const val DEFAULT_FOLLOW_UPS = true

/** Only a fresh, deliberate system assistant gesture can skip the wake word. */
internal class AssistantWake {
    private val deadline = AtomicLong(0L)

    fun request(now: Long) {
        deadline.set(now + 15_000L)
    }

    fun clear() {
        deadline.set(0L)
    }

    fun hasPending(now: Long): Boolean = deadline.get() > now

    fun consume(now: Long): Boolean = deadline.getAndSet(0L) > now
}

internal enum class MicStartup { OFFER, RESTORE, NONE }

internal fun micStartup(enabled: Boolean?, permitted: Boolean, active: Boolean): MicStartup = when {
    active || enabled == false -> MicStartup.NONE
    enabled == null -> MicStartup.OFFER
    permitted -> MicStartup.RESTORE
    else -> MicStartup.NONE
}
