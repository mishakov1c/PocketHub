package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.sync.SyncEnvelope
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal fun historyDigest(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

/**
 * A disposable snapshot in noBackupFilesDir. A marker, inventory, and write receipt
 * always come from the network. A corrupt cache is treated like an empty cache.
 */
internal class ReminderHistoryCache(directory: File, spaceId: String, private val store: ValidatedInventoryStore) {
    private val key = historyDigest(spaceId + "\n" + store.cacheScope)
    private val file = File(directory, "$key.bin")
    private class Entry(val version: String, val data: String)
    private val entries = ConcurrentHashMap<String, Entry>()
    private val bytes = AtomicInteger()
    @Volatile private var dirty = false

    init {
        if (file.isFile && file.length() in 1..LIMIT.toLong()) {
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                val stream = DigestInputStream(file.inputStream().buffered(), digest)
                DataInputStream(stream).use { input ->
                    require(input.readUTF() == key)
                    val count = input.readInt()
                    require(count in 0..(LIMIT / 64))
                    repeat(count) {
                        val name = input.readUTF()
                        val version = input.readUTF()
                        val length = input.readInt()
                        require(length in 1..MAX_OBJECT && bytes.addAndGet(length) <= LIMIT)
                        val body = ByteArray(length)
                        input.readFully(body)
                        entries[name] = Entry(version, body.decodeToString(throwOnInvalidSequence = true))
                    }
                    stream.on(false)
                    val expected = ByteArray(32)
                    input.readFully(expected)
                    require(input.read() == -1 && expected.contentEquals(digest.digest()))
                }
                bytes.set(file.length().toInt())
            } catch (_: Exception) {
                entries.clear()
                bytes.set(0)
            }
        }
    }

    fun checkInventory(names: Set<String>) {
        if (!names.containsAll(entries.keys)) throw IOException("Incomplete immutable history")
    }

    suspend fun read(name: String): SyncEnvelope {
        val old = entries[name]
        val validator = store.validator(name)
        if (old != null && validator != null && validator == old.version) {
            val hit = SyncWire.decode(name, old.data)
            transferCount("cached")
            return hit
        }
        val data = store.readHistory(name)
        transferCount("downloaded")
        val value = SyncWire.decode(name, data)
        require(old == null || old.data == data) { "Immutable history was replaced" }
        val version = store.validator(name).orEmpty()
        if (old == null || old.version != version) {
            val length = data.toByteArray().size
            if (old != null || (length <= MAX_OBJECT &&
                    bytes.addAndGet(length + name.length + version.length + 16) <= LIMIT)) {
                entries[name] = Entry(version, data)
                dirty = true
            }
        }
        return value
    }

    fun flush() {
        if (!dirty) return
        val directory = file.parentFile ?: return
        try {
            directory.mkdirs()
            val temp = File.createTempFile("sync", ".tmp", directory)
            try {
                val hash = MessageDigest.getInstance("SHA-256")
                val stream = DigestOutputStream(temp.outputStream().buffered(), hash)
                DataOutputStream(stream).use { out ->
                    out.writeUTF(key)
                    out.writeInt(entries.size)
                    for ((name, entry) in entries) {
                        out.writeUTF(name)
                        out.writeUTF(entry.version)
                        val data = entry.data.toByteArray()
                        out.writeInt(data.size)
                        out.write(data)
                    }
                    stream.on(false)
                    out.write(hash.digest())
                }
                if (temp.length() <= LIMIT) {
                    Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                temp.delete()
            }
        } catch (_: IOException) {
            // Optional cache. No change to the durable journal.
        } catch (_: SecurityException) {
            // A read-only cache directory must not fail an otherwise valid pass.
        }
    }

    private companion object {
        const val LIMIT = 32 * 1024 * 1024
        const val MAX_OBJECT = 1024 * 1024
    }
}
