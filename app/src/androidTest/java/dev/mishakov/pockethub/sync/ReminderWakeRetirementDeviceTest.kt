package dev.mishakov.pockethub.sync

import android.content.ComponentName
import android.content.pm.PackageManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReminderWakeRetirementDeviceTest {
    @Test fun pairedStateErasureLeavesUnrelatedStateAndRemovesRuntime() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk"))
        val main = context.noBackupFilesDir.resolve(RetiredReminderWake.FILE)
        val oldBackup = main.resolveSibling(main.name + ".bak")
        val unrelated = main.resolveSibling("ci-unrelated.doc")
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        RetiredReminderWake.remove(context)
        try {
            val key = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(RetiredReminderWake.ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            }.generateKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
            val encrypted = cipher.iv + cipher.doFinal("synthetic-old-pair".toByteArray())
            main.writeBytes(encrypted)
            oldBackup.writeBytes(encrypted)
            unrelated.writeText("unrelated")
            RetiredReminderWake.remove(context)
            assertFalse(main.exists())
            assertFalse(oldBackup.exists())
            assertFalse(store.containsAlias(RetiredReminderWake.ALIAS))
            val obsolete = runCatching {
                Cipher.getInstance("AES/GCM/NoPadding").init(Cipher.DECRYPT_MODE, key,
                    GCMParameterSpec(128, encrypted.copyOf(12)))
            }
            assertTrue("Removed keystore alias must invalidate its prior key handle", obsolete.isFailure)
            oldBackup.writeBytes(encrypted)
            RetiredReminderWake.remove(context)
            RetiredReminderWake.remove(context)
            assertFalse(oldBackup.exists())
            assertEquals("unrelated", unrelated.readText())
            for (name in listOf("dev.mishakov.pockethub.sync.push.ReminderUnifiedPushService")) {
                assertThrows(PackageManager.NameNotFoundException::class.java) {
                    context.packageManager.getServiceInfo(ComponentName(context, name), 0)
                }
            }
        } finally {
            RetiredReminderWake.remove(context)
            unrelated.delete()
        }
    }
}
