package dev.mishakov.pockethub.wallet

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal class WalletCard(
    val id: UUID,
    val name: String,
    val code: WalletCode,
    val updatedAt: Instant
) {
    override fun toString() = "WalletCard([redacted])"
}

internal fun validCardName(value: String) =
    value.isNotBlank() && value.length <= 60 && value.none { it.isISOControl() }

internal class CardChanged : IllegalStateException()

/** Private, versioned and atomic. Neither the reminder database nor its backup knows about this file. */
internal class WalletStore(private val file: File) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, FILENAME))
    companion object {
        const val FILENAME = "wallet-v1.json"
        private const val MAX_BYTES = 2L * 1024 * 1024
        private val lock = Any()
    }

    suspend fun load(): List<WalletCard> = transaction()

    suspend fun add(name: String, code: WalletCode): List<WalletCard> = transaction { array, _ ->
        require(validCardName(name))
        code.modules() // A card must be displayable before committing it.
        array.put(
            JSONObject().put("id", UUID.randomUUID().toString()).put("name", name.trim())
                .put("format", code.format.name).put("payload", code.payload)
                .put("updatedAtUtc", Instant.now().toString())
        )
    }

    suspend fun rename(card: WalletCard, name: String): List<WalletCard> = transaction { array, cards ->
        require(validCardName(name))
        val index = cards.indexForEdit(card)
        val stamp = maxOf(Instant.now(), card.updatedAt.plusMillis(1))
        array.getJSONObject(index).put("name", name.trim()).put("updatedAtUtc", stamp.toString())
    }

    suspend fun delete(card: WalletCard): List<WalletCard> = transaction { array, cards ->
        array.remove(cards.indexForEdit(card))
    }

    private fun List<WalletCard>.indexForEdit(card: WalletCard): Int {
        val index = indexOfFirst { it.id == card.id }
        if (getOrNull(index)?.updatedAt != card.updatedAt) throw CardChanged()
        return index
    }

    private suspend fun transaction(
        change: ((JSONArray, List<WalletCard>) -> Unit)? = null
    ): List<WalletCard> = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val root = read()
            val array = root.getJSONArray("cards")
            val current = array.cards()
            if (change == null) current.asReversed() else {
                change(array, current)
                val result = array.cards()
                val bytes = root.toString().encodeToByteArray(throwOnInvalidSequence = true)
                require(bytes.size <= MAX_BYTES)
                val tmp = File.createTempFile("wallet-", ".tmp", requireNotNull(file.parentFile))
                try {
                    FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    tmp.delete()
                }
                result.asReversed()
            }
        }
    }

    private fun read(): JSONObject {
        val path = file.toPath()
        val size = try { Files.size(path) } catch (_: NoSuchFileException) {
            return JSONObject().put("schemaVersion", 1).put("cards", JSONArray())
        }
        require(size in 1..MAX_BYTES)
        val parser = JSONTokener(Files.readAllBytes(path).decodeToString(throwOnInvalidSequence = true))
        val root = parser.nextValue() as JSONObject
        require(parser.nextClean() == '\u0000' && root.get("schemaVersion") == 1)
        return root
    }

    private fun JSONArray.cards(): List<WalletCard> {
        val ids = hashSetOf<UUID>()
        return List(length()) { i ->
            val card = getJSONObject(i)
            val key = card.get("id") as String
            val id = UUID.fromString(key)
            require(id.toString() == key && ids.add(id))
            val name = card.get("name") as String
            require(validCardName(name))
            val format = CardFormat.valueOf(card.get("format") as String)
            WalletCard(id, name, WalletCode(format, card.get("payload") as String),
                Instant.parse(card.get("updatedAtUtc") as String))
        }
    }
}
