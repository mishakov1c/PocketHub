package dev.mishakov.pockethub.sync.push

/**
 * The holder must read and commit this state atomically before networking.
 * Reuse with no-backup storage; commit failure rejects, never fails open.
 * A backwards wall-clock jump fails closed rather than resetting throttling.
 */
internal data class ReminderPushLedger(
    val notBeforeSecond: Long = 0,
    val used: Map<String, Long> = emptyMap()
) {
    fun admit(signal: ReminderPushSignal.Valid, now: Long): ReminderPushLedger? {
        if (now < notBeforeSecond || signal.expiresAtSecond < now) return null
        val active = used.filterValues { it >= now }
        if (signal.nonce in active || active.size >= MAX_NONCES) return null
        return ReminderPushLedger(
            notBeforeSecond = now + MIN_INTERVAL_SECONDS,
            used = active + (signal.nonce to signal.expiresAtSecond)
        )
    }

    companion object {
        const val MIN_INTERVAL_SECONDS = 30L
        const val MAX_NONCES = 16
    }
}
