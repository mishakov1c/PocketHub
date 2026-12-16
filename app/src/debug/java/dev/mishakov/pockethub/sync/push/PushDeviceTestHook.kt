package dev.mishakov.pockethub.sync.push

import android.content.Context
import org.unifiedpush.android.connector.data.PushMessage

internal object PushDeviceTestHook {
    @Volatile var callback: ((Context, String, PushMessage) -> Unit)? = null
    fun dispatch(context: Context, instance: String, message: PushMessage): Boolean {
        val receiver = callback ?: return false
        receiver(context, instance, message)
        return true
    }
}
