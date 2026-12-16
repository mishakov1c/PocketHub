package dev.mishakov.pockethub.sync.push

import android.util.Base64
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import org.unifiedpush.android.connector.UnifiedPush
import androidx.room.Room
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.sync.*
import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
import dev.mishakov.pockethub.sync.transport.SyncSpaceIdentity
import dev.mishakov.pockethub.sync.transport.SyncWire
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.unifiedpush.android.connector.keys.DefaultKeyManager

/** Synthetic-only RFC8291 interoperability with official UnifiedPush Android decryption. */
@RunWith(AndroidJUnit4::class)
class ReminderPushEncryptionDeviceTest {
    @Test fun encryptedWireIsAuthenticatedAndCiphertextTamperingFails() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = DefaultKeyManager(context)
        val id = "test-rfc8291-" + java.util.UUID.randomUUID()
        try {
            registerSyntheticDistributor(context, id)
            val sub = requireNotNull(manager.getPublicKeySet(id))
            val nonce = "00112233445566778899aabbccddeeff"
            val wire = "ph-sync-v1\n1800000000\n$nonce\ne9c8a9029eaa1ab3a145d034b96d3e0c1398d45542c9f8edcf1b50ce8c867bcb".toByteArray()
            val sealed = seal(wire, decode(sub.pubKey), decode(sub.auth))
            val opened = requireNotNull(manager.decrypt(id, sealed))
            assertArrayEquals(wire, opened)
            val key = ByteArray(32) { it.toByte() }
            assertEquals(ReminderPushSignal.Valid(nonce, 1800000120L),
                ReminderPushSignal.verify(opened, key, 1800000000L))
            sealed[sealed.lastIndex] = (sealed.last().toInt() xor 1).toByte()
            assertNull(runCatching { manager.decrypt(id, sealed) }.getOrNull())
        } finally {
            unregisterSyntheticDistributor(context, id)
        }
    }

    @Test fun decryptedWakeCommitsSyntheticReminderThroughExistingExchange() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "dev.mishakov.pockethub.release.dev")
        check(android.os.Build.HARDWARE in listOf("ranchu", "goldfish"))
        check(ReminderPushState.read(context) == null)
        val id = "test-flow-" + java.util.UUID.randomUUID()
        val manager = DefaultKeyManager(context)
        val db = Room.inMemoryDatabaseBuilder(context, ReminderDatabase::class.java).build()
        val health = SyncHealth.prefs(context)
        val originalAuto = health.all[SyncHealth.AUTO] as? Boolean
        val space = SyncSpaceIdentity("00000000-0000-4000-8000-000000000028")
        val row = ReminderEntity("synthetic-push", "CI push witness", "2099-03-02T10:00:00", "once", true, null, null)
        var requestedFallback = false
        try {
            check(health.edit().putBoolean(SyncHealth.AUTO, true).commit())
            db.syncDao().bindConnection(SyncConnectionEntity(spaceId = space.id))
            val secret = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
            check(ReminderPushState.update(context) {
                JSONObject().put("instance", id).put("space", space.id)
                    .put("wakeKey", secret)
            })
            val revision = SyncRevision(101, "test-peer")
            val change = SyncChange(row.id, revision, ReminderSyncCodec.encode(row))
            val files = linkedMapOf(SyncSpaceIdentity.OBJECT_NAME to space.encode(),
                SyncWire.name(revision) to SyncWire.encode(SyncEnvelope(ReminderSyncCollections.REMINDERS, change)))
            val peer = object : ImmutableObjectStore {
                override suspend fun listNames() = files.keys.toList()
                override suspend fun read(name: String) = files.getValue(name)
                override suspend fun createIfAbsent(name: String, content: String) {
                    check(files.getOrPut(name) { content } == content)
                }
            }
            val config = object : SyncConfigSource {
                override fun load() = SyncConfig(SyncProvider.WEBDAV, "", "", "")
                override fun save(config: SyncConfig) = error("No persistence")
                override fun clear() = error("No persistence")
            }
            registerSyntheticDistributor(context, id)
            val sub = requireNotNull(manager.getPublicKeySet(id))
            val nonce = "00112233445566778899aabbccddeeff"
            val wire = "ph-sync-v1\n1800000000\n$nonce\ne9c8a9029eaa1ab3a145d034b96d3e0c1398d45542c9f8edcf1b50ce8c867bcb".toByteArray()
            val sealed = seal(wire, decode(sub.pubKey), decode(sub.auth))
            val completion = CompletableDeferred<Job?>()
            PushDeviceTestHook.callback = { callbackContext, callbackId, message ->
                if (callbackId == id) completion.complete(ReminderPushLink.receive(callbackContext, callbackId, message,
                    database = { db }, cloud = { ReminderCloudSync(callbackContext, it, config) { peer } },
                    nowSeconds = { 1800000000L }, onTimeout = { requestedFallback = true }))
            }
            withTimeout(5000) {
                while (ReminderPushLink.exportPair(context) == null ||
                    SyntheticPushDistributor.latestToken == null) delay(50)
            }
            context.sendBroadcast(Intent("org.unifiedpush.android.connector.MESSAGE")
                .setPackage(context.packageName)
                .putExtra("token", requireNotNull(SyntheticPushDistributor.latestToken))
                .putExtra("bytesMessage", sealed))
            val job = requireNotNull(withTimeout(5000) { completion.await() })
            job.join()
            assertFalse(requestedFallback)
            assertEquals(row, db.reminderDao().getById(row.id))
            assertTrue(ReminderPushState.read(context)?.optJSONObject("used")?.has(nonce) == true)
        } finally {
            PushDeviceTestHook.callback = null
            ReminderPushLink.revoke(context)
            unregisterSyntheticDistributor(context, id)
            db.close()
            health.edit().apply {
                if (originalAuto == null) remove(SyncHealth.AUTO)
                else putBoolean(SyncHealth.AUTO, originalAuto)
            }.commit()
            val regularDb = ReminderDatabase.getInstance(context)
            ReminderScheduler(context, regularDb.reminderDao(), regularDb.occurrenceDao())
                .reconcile("push-ci-restore")
        }
    }

    private fun registerSyntheticDistributor(context: Context, instance: String) {
        check(context.packageName == "dev.mishakov.pockethub.release.dev")
        check(android.os.Build.HARDWARE in listOf("ranchu", "goldfish"))
        context.packageManager.setComponentEnabledSetting(
            ComponentName(context.packageName, "dev.mishakov.pockethub.sync.push.SyntheticPushDistributor"),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        SyntheticPushDistributor.latestToken = null
        UnifiedPush.saveDistributor(context, context.packageName)
        UnifiedPush.register(context, instance = instance, messageForDistributor = "Synthetic CI")
    }

    private fun unregisterSyntheticDistributor(context: Context, instance: String) {
        UnifiedPush.unregister(context, instance)
        context.packageManager.setComponentEnabledSetting(
            ComponentName(context.packageName, "dev.mishakov.pockethub.sync.push.SyntheticPushDistributor"),
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP)
    }

    /** Test-only single-record implementation of RFC8291 section 3 + RFC8188. */
    private fun seal(plaintext: ByteArray, ua: ByteArray, auth: ByteArray): ByteArray {
        check(ua.size == 65 && ua[0] == 4.toByte() && auth.size == 16)
        val sender = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val pub = sender.public as ECPublicKey
        val peer = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(
            ECPoint(java.math.BigInteger(1, ua.copyOfRange(1, 33)),
                java.math.BigInteger(1, ua.copyOfRange(33, 65))), pub.params))
        val remote = byteArrayOf(4) + pub.w.affineX.toByteArray().unsigned32() +
            pub.w.affineY.toByteArray().unsigned32()
        val secret = KeyAgreement.getInstance("ECDH").apply {
            init(sender.private)
            doPhase(peer, true)
        }.generateSecret()
        val ikm = hmac(hmac(auth, secret), "WebPush: info\u0000".toByteArray() + ua + remote + 1.toByte())
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        val prk = hmac(salt, ikm)
        val cek = hmac(prk, "Content-Encoding: aes128gcm\u0000".toByteArray() + 1.toByte()).copyOf(16)
        val nonce = hmac(prk, "Content-Encoding: nonce\u0000".toByteArray() + 1.toByte()).copyOf(12)
        val ciphertext = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
        }.doFinal(plaintext + 2.toByte())
        return ByteBuffer.allocate(21 + remote.size + ciphertext.size).put(salt)
            .putInt(4096).put(remote.size.toByte()).put(remote).put(ciphertext).array()
    }

    private fun ByteArray.unsigned32(): ByteArray =
        if (size >= 32) copyOfRange(size - 32, size) else ByteArray(32 - size) + this

    private fun hmac(key: ByteArray, bytes: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(bytes)

    private fun decode(value: String) =
        Base64.decode(value, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
}
