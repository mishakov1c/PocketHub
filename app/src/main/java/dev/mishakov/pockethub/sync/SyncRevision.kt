package dev.mishakov.pockethub.sync

/** Logical revision independent of device wall-clock time. */
internal data class SyncRevision(
    val counter: Long,
    val deviceId: String
) : Comparable<SyncRevision> {
    init {
        require(counter > 0)
        require(deviceId.isNotBlank())
    }

    override fun compareTo(other: SyncRevision): Int =
        compareValuesBy(this, other, { it.counter }, { it.deviceId })

    companion object {
        fun next(localCounter: Long, observedCounter: Long, deviceId: String): SyncRevision {
            require(localCounter >= 0 && observedCounter >= 0)
            val previous = maxOf(localCounter, observedCounter)
            require(previous < Long.MAX_VALUE)
            return SyncRevision(previous + 1, deviceId)
        }
    }
}
