package dev.mishakov.pockethub.sync.transport

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

internal class ReminderTransferObserver(val count: (String, Int) -> Unit) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ReminderTransferObserver>
}

internal suspend fun transferCount(metric: String, delta: Int = 1) {
    coroutineContext[ReminderTransferObserver]?.count?.invoke(metric, delta)
}

/** This adapter supports a fresh, complete inventory tied to the verified marker. */
internal interface ValidatedInventoryStore : ImmutableObjectStore {
    val cacheScope: String
    fun validator(name: String): String?
    suspend fun readHistory(name: String): String
}
