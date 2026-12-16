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
    val iconId: UUID? = null,
    val localPhotoId: UUID? = null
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
internal class WalletStore(
    private val file: File,
    private val journalFile: WalletLocalJournal = WalletLocalJournal(requireNotNull(file.parentFile)),
    private val schedule: () -> Unit = {}
) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, FILENAME),
        schedule = { WalletTransferJob.changed(context.applicationContext) })
    companion object {
        const val FILENAME = "wallet-v1.json"
        private const val MAX_BYTES = 2L * 1024 * 1024
        private val lock = Any()
        private var journalGeneration = 0L
        private val generation = kotlinx.coroutines.flow.MutableStateFlow(0L)
        val changes: kotlinx.coroutines.flow.StateFlow<Long> get() = generation
    }

    private val icons get() = File(requireNotNull(file.parentFile), "wallet-icons")
    private fun iconFile(id: UUID) = File(icons, "$id.png")
    private val localPhotos get() = File(requireNotNull(file.parentFile), "wallet-local-photos")
    private fun localPhotoFile(id: UUID) = File(localPhotos, "$id.jpg")

    suspend fun localPhoto(id: UUID): Bitmap? = withContext(Dispatchers.IO) {
        try { localPhotoFile(id).inputStream().use(::readStoredWalletPhoto) }
        catch (_: java.io.IOException) { null }
        catch (_: IllegalArgumentException) { null }
        catch (_: SecurityException) { null }
    }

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
        name: String, code: WalletCode, favorite: Boolean = false, icon: WalletIconChange = WalletIconChange.Keep,
        photo: WalletPhotoChange = WalletPhotoChange.Keep
    ): List<WalletCard> = transaction(icon, photo) { array, _, iconId, localPhotoId ->
        require(validCardName(name))
        code.modules() // A card must be displayable before committing it.
        array.put(
            JSONObject().put("id", UUID.randomUUID().toString()).put("name", name.trim())
                .put("format", code.format.name).put("payload", code.payload)
                .put("updatedAtUtc", Instant.now().toString()).apply {
                    if (favorite) put("favorite", true)
                    if (iconId != null) put("iconId", iconId.toString())
                    if (localPhotoId != null) put("localPhotoId", localPhotoId.toString())
                }
        )
    }

    suspend fun rename(card: WalletCard, name: String) = edit(card, name, card.favorite)

    suspend fun edit(
        card: WalletCard, name: String, favorite: Boolean, icon: WalletIconChange = WalletIconChange.Keep,
        photo: WalletPhotoChange = WalletPhotoChange.Keep
    ): List<WalletCard> = transaction(icon, photo) { array, cards, iconId, localPhotoId ->
        require(validCardName(name))
        // Pre-cloud wallets may have gained an optional decoration since this
        // metadata-only edit began. Keep it verbatim; never apply this exception
        // to synchronized cards, replacement, removal or deletion.
        val keepDecoration = icon == WalletIconChange.Keep && !journalFile.attached()
        val index = cards.indexForEdit(card, keepDecoration)
        if (photo != WalletPhotoChange.Keep && cards[index].localPhotoId != card.localPhotoId) throw CardChanged()
        val sharedEdit = name.trim() != card.name || favorite != card.favorite || icon != WalletIconChange.Keep
        val stamp = maxOf(Instant.now(), card.updatedAt.plusMillis(1))
        array.getJSONObject(index).apply {
            if (name.trim() != card.name) put("name", name.trim())
            if (sharedEdit) put("updatedAtUtc", stamp.toString())
            if (favorite) put("favorite", true) else remove("favorite")
            when (icon) {
                WalletIconChange.Keep -> Unit
                WalletIconChange.Remove -> remove("iconId")
                is WalletIconChange.Replace -> put("iconId", requireNotNull(iconId).toString())
            }
            when (photo) {
                WalletPhotoChange.Keep -> Unit
                WalletPhotoChange.Remove -> remove("localPhotoId")
                is WalletPhotoChange.Replace -> put("localPhotoId", requireNotNull(localPhotoId).toString())
            }
        }
    }

    suspend fun delete(card: WalletCard): List<WalletCard> = transaction(deleteId = card.id) { array, cards, _, _ ->
        array.remove(cards.indexForEdit(card))
    }

    private fun List<WalletCard>.indexForEdit(card: WalletCard, keepDecoration: Boolean = false): Int {
        val index = indexOfFirst { it.id == card.id }
        val current = getOrNull(index) ?: throw CardChanged()
        if (!current.sameContent(card, keepDecoration)) throw CardChanged()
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
        photo: WalletPhotoChange = WalletPhotoChange.Keep,
        deleteId: UUID? = null,
        change: ((JSONArray, List<WalletCard>, UUID?, UUID?) -> Unit)? = null
    ): List<WalletCard> = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val root = read()
            val array = root.getJSONArray("cards")
            val current = array.cards()
            if (change == null) current.asReversed() else {
                val replacement = icon as? WalletIconChange.Replace
                val id = replacement?.let { UUID.randomUUID() }
                val image = photo as? WalletPhotoChange.Replace
                val photoId = image?.let { UUID.randomUUID() }
                change(array, current, id, photoId)
                val result = array.cards()
                val bytes = root.toString().encodeToByteArray(throwOnInvalidSequence = true)
                require(bytes.size <= MAX_BYTES)
                // Publish a fresh immutable thumbnail before its UUID. A failed wallet commit
                // leaves the old reference and file intact. Never derive paths from a URI.
                val fresh = id?.let { iconFile(it) }
                val newPhoto = photoId?.let { localPhotoFile(it) }
                journalGeneration++
                val previous = if (journalFile.attached()) try {
                    journalFile.current(documentDigest())
                } catch (_: Exception) {
                    // Never replace an unreadable queue or infer deletions on return.
                    // Explicit local changes still work, but automatic transfer must stop.
                    journalFile.pauseForLocalOnly()
                    null
                } else null
                var published = false
                try {
                    if (fresh != null) {
                        check(icons.isDirectory || icons.mkdirs())
                        check(!fresh.exists())
                        writeAtomically(fresh, requireNotNull(replacement).image.bytes())
                    }
                    if (newPhoto != null) {
                        check(localPhotos.isDirectory || localPhotos.mkdirs())
                        check(!newPhoto.exists())
                        writeAtomically(newPhoto, requireNotNull(image).photo.bytes())
                    }
                    if (previous == null) {
                        writeAtomically(file, bytes)
                        published = true
                    } else {
                        val next = localChange(previous, current, result, deleteId)
                        journalFile.persist(documentDigest(), walletDigest(bytes), previous, next) {
                            writeAtomically(file, bytes)
                            published = true
                        }
                        if (next != previous && next.active) runCatching { schedule() }
                    }
                } catch (e: Exception) {
                    if (!published) {
                        fresh?.delete()
                        newPhoto?.delete()
                    }
                    throw e
                }
                generation.value++
                val live = result.mapNotNullTo(hashSetOf()) { it.iconId }
                current.mapNotNull { it.iconId }.filterNot { it in live }.forEach { iconFile(it).delete() }
                removeDetachedPhotos(current, result)
                result.asReversed()
            }
        }
    }

    private fun removeDetachedPhotos(old: List<WalletCard>, active: List<WalletCard>) {
        val live = active.mapNotNullTo(hashSetOf()) { it.localPhotoId }
        old.mapNotNull { it.localPhotoId }.filterNot { it in live }.forEach { localPhotoFile(it).delete() }
    }

    // Cloud equality deliberately excludes handset-only localPhotoId.
    private fun WalletCard.sameContent(other: WalletCard, keepDecoration: Boolean = false) =
        id == other.id && updatedAt == other.updatedAt && name == other.name &&
            code.format == other.code.format && code.payload == other.code.payload &&
            favorite == other.favorite && (keepDecoration || iconId == other.iconId)

    private fun documentDigest(): String {
        if (!file.exists()) return walletDigest(byteArrayOf())
        require(Files.size(file.toPath()) in 1..MAX_BYTES)
        return walletDigest(Files.readAllBytes(file.toPath()))
    }

    private fun WalletCard.replica(position: Long) = WalletReplica(
        name, code.format, code.payload, favorite, position, updatedAt, iconId?.let { id ->
            val image = iconFile(id)
            require(Files.size(image.toPath()) in 1L..(80L * 1024))
            walletBase64(image.readBytes())
        }
    )

    private fun localChange(
        before: WalletJournal, old: List<WalletCard>, updated: List<WalletCard>, deleteId: UUID?
    ): WalletJournal {
        require(old.map { it.id }.asReversed() == before.visible.keys.toList())
        val byId = old.associateBy { it.id }
        val removed = byId.keys - updated.map { it.id }.toSet()
        val changed = updated.filter { row -> byId[row.id]?.sameContent(row) != true }
        val target: UUID
        val value: WalletReplica?
        if (deleteId != null) {
            require(removed == setOf(deleteId) && changed.isEmpty())
            target = deleteId
            value = null
        } else {
            require(removed.isEmpty())
            if (changed.isEmpty()) return before
            val row = changed.single()
            target = row.id
            val position = before.visible[target]?.position ?:
                ((before.visible.values.maxOfOrNull { it.position } ?: 0L) + 1L)
            value = row.replica(position)
        }
        if (target in before.history.conflicts) throw CardChanged()
        val expected = before.history.tips[target].orEmpty().map { it.id }
        return before.edit(target, value, expected)
    }

    internal fun hasPrivateJournal() = synchronized(lock) { journalFile.attached() }

    /** The initial local image lives in memory until explicit preview confirmation. */
    internal val privateJournal: WalletJournalPort = object : WalletJournalPort {
        private var seed: Pair<String, WalletJournal>? = null

        private var observed: WalletJournal? = null
        private var observedGeneration = -1L

        override fun matches(expected: WalletJournal): Boolean = synchronized(lock) {
            // No repeated key unwrap and PNG/QR decode per upload. Every mutation under
            // the wallet lock invalidates this fast path; commits still re-read disk.
            if (observedGeneration == journalGeneration && observed === expected) true
            else snapshot() == expected
        }

        override fun snapshot(): WalletJournal = synchronized(lock) {
            readSnapshot().also { observed = it; observedGeneration = journalGeneration }
        }

        private fun readSnapshot(): WalletJournal = synchronized(lock) {
            val digest = documentDigest()
            val stored = journalFile.current(digest)
            if (stored != null) return@synchronized stored
            seed?.takeIf { it.first == digest }?.let { return@synchronized it.second }
            val events = read().getJSONArray("cards").cards().mapIndexed { index, card ->
                WalletEvent(UUID.randomUUID(), card.id, emptyList(), card.replica(index + 1L))
            }
            WalletJournal(records = events).also { seed = digest to it }
        }

        override fun commit(expected: WalletJournal, next: WalletJournal): Boolean = synchronized(lock) {
            if (snapshot() != expected) return@synchronized false
            if (expected == next) return@synchronized true
            journalGeneration++
            val oldDigest = documentDigest()
            if (expected.visible == next.visible && expected.visible.keys.toList() == next.visible.keys.toList()) {
                journalFile.persist(oldDigest, oldDigest, expected, next) {}
                generation.value++
                return@synchronized true
            }
            val root = read()
            val original = root.getJSONArray("cards")
            val old = original.cards()
            val byId = old.withIndex().associate { it.value.id to it.index }
            val photos = mutableMapOf<UUID, ByteArray>()
            val output = JSONArray()
            for ((id, value) in next.visible.toList().asReversed()) {
                val index = byId[id]
                val item = if (index != null) original.getJSONObject(index) else JSONObject()
                item.put("id", id.toString()).put("name", value.name)
                    .put("format", value.format.name).put("payload", value.payload)
                    .put("updatedAtUtc", value.updated.toString())
                if (value.favorite) item.put("favorite", true) else item.remove("favorite")
                val oldId = index?.let { old[it].iconId }
                if (value.icon == null) item.remove("iconId")
                else if (oldId == null || expected.visible[id]?.icon != value.icon || !iconFile(oldId).isFile) {
                    val iconId = UUID.randomUUID()
                    photos[iconId] = walletBytes(value.icon, 80 * 1024)
                    item.put("iconId", iconId.toString())
                }
                output.put(item)
            }
            val ready = output.cards()
            val bytes = root.put("cards", output).toString().encodeToByteArray(throwOnInvalidSequence = true)
            require(bytes.size <= MAX_BYTES)
            if (photos.isNotEmpty()) check(icons.isDirectory || icons.mkdirs())
            val created = mutableListOf<File>()
            var published = false
            try {
                for ((id, png) in photos) {
                    val image = iconFile(id)
                    check(!image.exists())
                    writeAtomically(image, png)
                    created.add(image)
                }
                journalFile.persist(oldDigest, walletDigest(bytes), expected, next) {
                    writeAtomically(file, bytes)
                    published = true
                }
            } catch (failure: Exception) {
                if (!published) created.forEach { it.delete() }
                throw failure
            }
            val live = ready.mapNotNullTo(hashSetOf()) { it.iconId }
            old.mapNotNull { it.iconId }.filterNot { it in live }.forEach { iconFile(it).delete() }
            removeDetachedPhotos(old, ready)
            generation.value++
            true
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
            val localPhoto = (card.opt("localPhotoId") as? String)?.takeIf { it.length == 36 }?.let { value ->
                runCatching { UUID.fromString(value) }.getOrNull()?.takeIf { it.toString() == value }
            }
            WalletCard(id, name, WalletCode(format, card.get("payload") as String),
                Instant.parse(card.get("updatedAtUtc") as String), favorite, icon, localPhoto)
        }
    }
}

internal fun List<WalletCard>.searchWallet(query: String, locale: Locale): List<WalletCard> {
    val needle = query.trim().lowercase(locale)
    return if (needle.isEmpty()) this else filter { needle in it.name.lowercase(locale) }
}
