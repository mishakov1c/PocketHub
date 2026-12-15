package dev.mishakov.pockethub.wallet

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Separate non-exportable device keys. Losing either must not re-enable a restored account. */
internal object WalletDeviceKeys {
    private const val PROVIDER = "AndroidKeyStore"

    @Synchronized
    private fun obtain(alias: String, encrypt: Boolean, create: Boolean): SecretKey? {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        val old = store.getKey(alias, null)
        if (old != null) return old as SecretKey
        if (!create) return null
        val builder = if (encrypt) {
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        } else KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
        val type = if (encrypt) KeyProperties.KEY_ALGORITHM_AES else KeyProperties.KEY_ALGORITHM_HMAC_SHA256
        return KeyGenerator.getInstance(type, PROVIDER).run {
            init(builder.build())
            generateKey()
        }
    }

    fun local(create: Boolean) = obtain("ph-wallet-private-journal-1", true, create)
    fun identity(create: Boolean) = obtain("ph-wallet-private-consent-1", false, create)
}

private const val JOURNAL_LIMIT = 36 * 1024 * 1024
private val journalContext = "ph-wallet-local/1".encodeToByteArray()
private class WalletCheckpoint(val before: String, val after: String, val state: WalletJournal)

private fun DataOutputStream.field(bytes: ByteArray) {
    writeInt(bytes.size)
    write(bytes)
}
private fun DataInputStream.field(): ByteArray {
    val size = readInt()
    require(size in 1..minOf(available(), WALLET_OBJECT_BUDGET))
    return ByteArray(size).also(::readFully)
}

private fun packWallet(checkpoint: WalletCheckpoint): ByteArray {
    val buffer = ByteArrayOutputStream()
    DataOutputStream(buffer).use { out ->
        out.writeByte(1)
        out.writeUTF(checkpoint.before)
        out.writeUTF(checkpoint.after)
        with(checkpoint.state) {
            out.writeBoolean(active)
            out.writeBoolean(pin != null)
            if (pin != null) {
                out.writeUTF(pin.space.toString())
                out.writeUTF(pin.tag)
            }
            out.writeInt(keys.size)
            keys.sorted().forEach(out::writeUTF)
            out.writeInt(retained.size)
            retained.forEach { (id, head) -> out.writeUTF(id.toString()); out.writeUTF(head.toString()) }
            out.writeInt(records.size)
            for (row in records) {
                out.field(row.encode())
                out.writeUTF(known[row.id].orEmpty())
                val sent = staged[row.id]
                out.writeBoolean(sent != null)
                if (sent != null) out.field(sent.encodeToByteArray())
                require(buffer.size() < JOURNAL_LIMIT - 64)
            }
        }
    }
    return buffer.toByteArray()
}

private fun unpackWallet(raw: ByteArray): WalletCheckpoint = DataInputStream(raw.inputStream()).use { src ->
    require(src.readUnsignedByte() == 1)
    val old = src.readUTF()
    val new = src.readUTF()
    val enabled = src.readBoolean()
    val pin = if (src.readBoolean()) WalletPin(UUID.fromString(src.readUTF()), src.readUTF()) else null
    val keyCount = src.readInt()
    require(keyCount in 0..WALLET_MAX_KEYS)
    val keys = List(keyCount) { src.readUTF() }.toSet()
    require(keys.size == keyCount)
    val kept = src.readInt()
    require(kept in 0..WALLET_MAX_EVENTS)
    val retained = List(kept) { UUID.fromString(src.readUTF()) to UUID.fromString(src.readUTF()) }.toMap()
    require(kept == retained.size)
    val count = src.readInt()
    require(count in 0..WALLET_MAX_EVENTS)
    val known = linkedMapOf<UUID, String>()
    val staged = linkedMapOf<UUID, String>()
    val rows = List(count) {
        val row = decodeWalletEvent(src.field())
        val acknowledged = src.readUTF()
        if (acknowledged.isNotEmpty()) known[row.id] = acknowledged
        if (src.readBoolean()) staged[row.id] = src.field().decodeToString(throwOnInvalidSequence = true)
        row
    }
    require(src.available() == 0)
    WalletCheckpoint(old, new, WalletJournal(pin, enabled, keys, rows, known, staged, retained))
}

/**
 * All calls are under WalletStore's existing lock. The ordinary wallet v1 file stays
 * the durable commit point. A crash on either side of its atomic replacement is
 * distinguished by digest, never by guessing that a missing card was deleted.
 */
internal class WalletLocalJournal(
    private val directory: File,
    private val key: (Boolean) -> SecretKey? = WalletDeviceKeys::local
) {
    private val committed = File(directory, "wallet-private-journal-1.bin")
    private val prepared = File(directory, "wallet-private-prepared-1.bin")
    private val backup = File(directory, "wallet-before-merge-1.bin")
    private val blocked = File(directory, "wallet-private-paused-1")
    private val enrolled = File(directory, "wallet-private-registered-1")
    fun attached() = committed.exists() || prepared.exists() || backup.exists() || blocked.exists() || enrolled.exists()

    private fun write(target: File, value: WalletCheckpoint) {
        val local = requireNotNull(key(!attached()))
        val plain = packWallet(value)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val bytes = try {
            cipher.init(Cipher.ENCRYPT_MODE, local)
            cipher.updateAAD(journalContext)
            require(cipher.iv.size == 12)
            cipher.iv + cipher.doFinal(plain)
        } finally { plain.fill(0) }
        val temp = File.createTempFile("wallet-private-", ".tmp", directory)
        try {
            FileOutputStream(temp).use { out -> out.write(bytes); out.fd.sync() }
            val confirmed = open(temp)
            require(confirmed.state == value.state && confirmed.before == value.before && confirmed.after == value.after)
            atomicReplace(temp, target)
        } finally { temp.delete() }
    }

    private fun open(file: File): WalletCheckpoint {
        require(Files.size(file.toPath()) in 29L..JOURNAL_LIMIT.toLong())
        val bytes = file.readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, requireNotNull(key(false)), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(journalContext)
        val raw = cipher.doFinal(bytes, 12, bytes.size - 12)
        return try { unpackWallet(raw) } finally { raw.fill(0) }
    }

    private fun atomicReplace(source: File, target: File) {
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    fun current(digest: String): WalletJournal? {
        check(!blocked.exists())
        if (prepared.exists()) {
            val pending = open(prepared)
            when (digest) {
                pending.after -> atomicReplace(prepared, committed)
                pending.before -> check(prepared.delete())
                else -> error("Local snapshot changed outside wallet")
            }
        }
        if (!committed.exists()) {
            check(!enrolled.exists())
            // First preview may have completed its private safety copy but not the final commit.
            if (backup.exists()) {
                val previous = open(backup)
                require(previous.before == digest && previous.state.pin == null)
                return previous.state
            }
            return null
        }
        if (!enrolled.exists()) check(enrolled.createNewFile())
        val snapshot = open(committed)
        require(snapshot.after == digest)
        return snapshot.state
    }

    /** When the Keystore or journal is unreadable, local edits remain possible but cannot upload. */
    fun pauseForLocalOnly() {
        if (!blocked.exists()) check(blocked.createNewFile())
    }

    fun persist(
        oldDigest: String, newDigest: String, before: WalletJournal, after: WalletJournal,
        publishWallet: () -> Unit
    ) {
        check(!blocked.exists() && !prepared.exists())
        if (!attached()) {
            require(before.pin == null)
            write(backup, WalletCheckpoint(oldDigest, oldDigest, before))
        }
        val value = WalletCheckpoint(oldDigest, newDigest, after)
        if (oldDigest == newDigest) {
            write(committed, value)
        } else {
            write(prepared, value)
            publishWallet()
            atomicReplace(prepared, committed)
        }
        if (!enrolled.exists()) check(enrolled.createNewFile())
    }
}
