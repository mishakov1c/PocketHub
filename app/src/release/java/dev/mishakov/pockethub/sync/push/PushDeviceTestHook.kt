package dev.mishakov.pockethub.sync.push

import android.content.Context
import org.unifiedpush.android.connector.data.PushMessage

internal object PushDeviceTestHook {
    @Suppress("UNUSED_PARAMETER")
    fun dispatch(context: Context, instance: String, message: PushMessage): Boolean = false
}
