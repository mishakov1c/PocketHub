package dev.mishakov.pockethub.wallet

import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.text.Collator
import java.time.Instant
import java.util.Locale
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
    val updatedAt: Instant,
    val favorite: Boolean = false,
    val iconId: UUID? = null
) {
    override fun toString() = "WalletCard([redacted])"
}

internal fun validCardName(value: String) =
    value.isNotBlank() && value.length <= 60 && value.none { it.isISOControl() }

// Input is the original, newest-first order. Use that ordinal, NOT updatedAt, to break
// collation ties, so a change to an icon never shuffles cards with equivalent names.
internal fun List<WalletCard>.walletOrder(locale: Locale): List<WalletCard> {
    val names = Collator.getInstance(locale).apply {
        strength = Collator.SECONDARY
        decomposition = Collator.CANONICAL_DECOMPOSITION
    }
    return withIndex().sortedWith(
        compareByDescending<IndexedValue<WalletCard>> { it.value.favorite }
            .thenComparator { a, b -> names.compare(a.value.name, b.value.name) }
            .thenBy { it.index }
    ).map { it.value }
}

internal class CardChanged : IllegalStateException()

/** Private, versioned and atomic. Neither the reminder database nor its backup knows about this file. */
internal class WalletStore(private val file: File) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, FILENAME))
    companion object {
        const val FILENAME = "wallet-v1.json"
        private const val MAX_BYTES = 2L * 1024 * 1024
        private val lock = Any()
    }

    private val icons get() = File(requireNotNull(file.parentFile), "wallet-icons")
    private fun iconFile(id: UUID) = File(icons, "$id.png")

    suspend fun load(): List<WalletCard> = transaction()

    // A missing or unreadable decoration must never make the actual code inaccessible.
    suspend fun thumbnail(id: UUID): Bitmap? = withContext(Dispatchers.IO) {
        try {
            iconFile(id).inputStream().use { decodeWalletThumbnail(it) }
        } catch (_: java.io.IOException) { null }
        catch (_: IllegalArgumentException) { null }
        catch (_: SecurityException) { null }
    }

    suspend fun add(
        name: String, code: WalletCode, favorite: Boolean = false, icon: WalletIconChange = WalletIconChange.Keep
    ): List<WalletCard> = transaction(icon) { array, _, iconId ->
        require(validCardName(name))
        code.modules() // A card must be displayable before committing it.
        array.put(
            JSONObject().put("id", UUID.randomUUID().toString()).put("name", name.trim())
                .put("format", code.format.name).put("payload", code.payload)
                .put("updatedAtUtc", Instant.now().toString()).apply {
                    if (favorite) put("favorite", true)
                    if (iconId != null) put("iconId", iconId.toString())
                }
        )
    }

    suspend fun rename(card: WalletCard, name: String) = edit(card, name, card.favorite)

    suspend fun edit(
        card: WalletCard, name: String, favorite: Boolean, icon: WalletIconChange = WalletIconChange.Keep
    ): List<WalletCard> = transaction(icon) { array, cards, iconId ->
        require(validCardName(name))
        val index = cards.indexForEdit(card)
        val stamp = maxOf(Instant.now(), card.updatedAt.plusMillis(1))
        array.getJSONObject(index).apply {
            if (name != card.name) put("name", name.trim())
            put("updatedAtUtc", stamp.toString())
            if (favorite) put("favorite", true) else remove("favorite")
            when (icon) {
                WalletIconChange.Keep -> Unit
                WalletIconChange.Remove -> remove("iconId")
                is WalletIconChange.Replace -> put("iconId", requireNotNull(iconId).toString())
            }
        }
    }

    suspend fun delete(card: WalletCard): List<WalletCard> = transaction { array, cards, _ ->
        array.remove(cards.indexForEdit(card))
    }

    private fun List<WalletCard>.indexForEdit(card: WalletCard): Int {
        val index = indexOfFirst { it.id == card.id }
        if (getOrNull(index)?.updatedAt != card.updatedAt) throw CardChanged()
        return index
    }

    // Explicit sender only, after consent. Serialize snapshot and revision against wallet edits.
    suspend fun favoriteSnapshot(locale: Locale, knownReceiverRevision: Long = 0): WalletFavoriteSnapshot = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val cards = read().getJSONArray("cards").cards().asReversed()
            val counter = File(requireNotNull(file.parentFile), "wallet-watch-revision")
            val previous = try {
                require(Files.size(counter.toPath()) in 1..19L)
                counter.readText().toLongOrNull()?.takeIf { it > 0 } ?: throw IllegalStateException()
            } catch (_: NoSuchFileException) { 0L }
            val base = maxOf(previous, knownReceiverRevision)
            check(knownReceiverRevision >= 0 && base < Long.MAX_VALUE)
            val snapshot = WalletFavoriteSnapshot.create(cards, locale, base + 1)
            // Reserve before returning. A failed/oversized export never consumes a revision.
            writeAtomically(counter, snapshot.revision.toString().encodeToByteArray())
            snapshot
        }
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val tmp = File.createTempFile("wallet-", ".tmp", requireNotNull(target.parentFile))
        try {
            FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    private suspend fun transaction(
        icon: WalletIconChange = WalletIconChange.Keep,
        change: ((JSONArray, List<WalletCard>, UUID?) -> Unit)? = null
    ): List<WalletCard> = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val root = read()
            val array = root.getJSONArray("cards")
            val current = array.cards()
            if (change == null) current.asReversed() else {
                val replacement = icon as? WalletIconChange.Replace
                val id = replacement?.let { UUID.randomUUID() }
                change(array, current, id)
                val result = array.cards()
                val bytes = root.toString().encodeToByteArray(throwOnInvalidSequence = true)
                require(bytes.size <= MAX_BYTES)
                // Publish a fresh immutable thumbnail before its UUID. A failed wallet commit
                // leaves the old reference and file intact. Never derive paths from a URI.
                val fresh = id?.let { iconFile(it) }
                if (fresh != null) {
                    check(icons.isDirectory || icons.mkdirs())
                    check(!fresh.exists())
                    writeAtomically(fresh, requireNotNull(replacement).image.bytes())
                }
                try {
                    writeAtomically(file, bytes)
                } catch (e: Exception) {
                    fresh?.delete()
                    throw e
                }
                val live = result.mapNotNullTo(hashSetOf()) { it.iconId }
                current.mapNotNull { it.iconId }.filterNot { it in live }.forEach { iconFile(it).delete() }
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
            // Additive v1 extension: old files open unchanged, and beta.11 ignores both fields.
            val favorite = if (card.has("favorite")) card.get("favorite") as Boolean else false
            val icon = (card.opt("iconId") as? String)?.takeIf { it.length == 36 }?.let { value ->
                runCatching { UUID.fromString(value) }.getOrNull()?.takeIf { it.toString() == value }
            }
            WalletCard(id, name, WalletCode(format, card.get("payload") as String),
                Instant.parse(card.get("updatedAtUtc") as String), favorite, icon)
        }
    }
}
