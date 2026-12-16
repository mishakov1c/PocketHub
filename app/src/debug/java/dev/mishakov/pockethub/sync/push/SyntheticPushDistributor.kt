package dev.mishakov.pockethub.sync.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Separate registration endpoint for the official connector in disposable debug tests. */
class SyntheticPushDistributor : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (context.packageName != "dev.mishakov.pockethub.release.dev" ||
            android.os.Build.HARDWARE !in listOf("ranchu", "goldfish")) return
        if (intent.action != "org.unifiedpush.android.distributor.REGISTER") return
        val token = intent.getStringExtra("token") ?: return
        latestToken = token
        val reply = Intent("org.unifiedpush.android.connector.NEW_ENDPOINT")
            .setPackage(context.packageName)
            .putExtra("token", token)
            .putExtra("endpoint", "https://ntfy.sh/up0123456789Ab?up=1")
        // No socket/request: this is an in-process synthetic capability.
        context.sendBroadcast(reply)
    }
    companion object { @Volatile var latestToken: String? = null }
}
