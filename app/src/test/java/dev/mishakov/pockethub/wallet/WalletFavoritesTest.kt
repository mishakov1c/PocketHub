package dev.mishakov.pockethub.wallet

import android.net.Uri
import java.io.File
import java.time.Instant
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WalletFavoritesTest {
    @get:Rule val folder = TemporaryFolder()
    private val file get() = File(folder.root, WalletStore.FILENAME)
    private val store get() = WalletStore(file)
    private val ru = Locale.forLanguageTag("ru-RU")
    private val labels = listOf("Альфа", "Ярмарка", "альфа", "Банк", "Вишня")
    private val codes = listOf(
        WalletCode(CardFormat.QR, "  Искра / 🚗\r\n"),
        WalletCode(CardFormat.EAN8, "96385074"),
        WalletCode(CardFormat.EAN13, "5901234123457"),
        WalletCode(CardFormat.CODE128, "  TEST-001 "),
        WalletCode(CardFormat.UPCA, "036000291452")
    )

    private fun seedV1(): List<UUID> {
        val ids = codes.map { UUID.randomUUID() }
        val cards = JSONArray()
        codes.forEachIndexed { i, code ->
            cards.put(JSONObject().put("id", ids[i].toString()).put("name", labels[i])
                .put("format", code.format.name).put("payload", code.payload)
                .put("updatedAtUtc", "2026-01-01T00:00:00Z").put("futureField", i))
        }
        file.writeText(JSONObject().put("schemaVersion", 1).put("futureRoot", true).put("cards", cards).toString())
        return ids
    }

    @Test fun v1IsNotRewrittenOnReadAndEqualNamesKeepTheirHistoricOrder() = runBlocking {
        val ids = seedV1()
        val before = file.readBytes()
        val old = store.load()
        assertArrayEquals(before, file.readBytes())
        assertEquals(ids.reversed(), old.map { it.id })
        assertTrue(old.all { !it.favorite && it.iconId == null })
        assertEquals(listOf(2, 0, 3, 4, 1).map { ids[it] }, old.walletOrder(ru).map { it.id })
        for (i in listOf(4, 1)) {
            val card = old.first { it.id == ids[i] }
            store.edit(card, card.name, true)
            assertTrue(runCatching { store.rename(card, "устарело") }.exceptionOrNull() is CardChanged)
        }
        val reopened = store.load()
        assertEquals(listOf(4, 1, 2, 0, 3).map { ids[it] }, reopened.walletOrder(ru).map { it.id })
        val root = JSONObject(file.readText())
        assertEquals(1, root.getInt("schemaVersion"))
        assertTrue(root.getBoolean("futureRoot"))
        for (i in ids.indices) {
            val row = root.getJSONArray("cards").getJSONObject(i)
            val card = reopened.first { it.id == ids[i] }
            assertEquals(ids[i].toString(), row.getString("id"))
            assertEquals(i, row.getInt("futureField"))
            assertTrue(card.code.payload == codes[i].payload && card.code.format == codes[i].format)
        }
        val newest = reopened.first()
        store.rename(newest, "А магазин")
        assertTrue(store.load().first().favorite)
        assertEquals("А магазин", store.load().walletOrder(ru).first().name)
    }

    @Test fun invalidFavoriteFailsClosedAndNoUriCanBecomeAFilePath() = runBlocking {
        seedV1()
        val root = JSONObject(file.readText())
        val row = root.getJSONArray("cards").getJSONObject(0)
        row.put("iconId", "../fixture.png")
        file.writeText(root.toString())
        assertNull(store.load().last().iconId)
        row.put("favorite", "true")
        file.writeText(root.toString())
        val original = file.readBytes()
        assertTrue(runCatching { store.favoriteSnapshot(ru) }.isFailure)
        assertTrue(runCatching { store.add("Карта", codes.first()) }.isFailure)
        assertArrayEquals(original, file.readBytes())
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        listOf("https://example.invalid", "data:image/png;base64,abc", "file:///synthetic.png").forEach { uri ->
            assertTrue(runCatching { readWalletIcon(resolver, Uri.parse(uri)) }.isFailure)
        }
        assertTrue(runCatching { WalletThumbnail.fromImage(byteArrayOf(1, 2, 3).inputStream()) }.isFailure)
        assertTrue(runCatching { WalletThumbnail.fromImage(ByteArray(1024).inputStream()) }.isFailure)
        assertTrue(runCatching {
            WalletThumbnail.fromImage(ByteArray(WalletThumbnail.MAX_INPUT + 1).inputStream())
        }.isFailure)
    }

    @Test fun snapshotsAreExactFullReplacementsWithNoIconsOrNonFavoritesAndMonotoneAcrossReopen() = runBlocking {
        val ids = seedV1()
        val old = store.load()
        val root = JSONObject(file.readText())
        val ignoredId = UUID.randomUUID().toString()
        root.getJSONArray("cards").getJSONObject(0).put("iconId", ignoredId)
        file.writeText(root.toString())
        val empty = store.favoriteSnapshot(ru)
        assertEquals(1L, empty.revision)
        assertEquals(0, JSONObject(empty.bytes().decodeToString()).getJSONArray("cards").length())
        old.forEach { store.edit(it, it.name, true) }
        val before = file.readBytes()
        val selected = store.favoriteSnapshot(ru)
        assertArrayEquals(before, file.readBytes())
        assertEquals(2L, selected.revision)
        val serialized = selected.bytes().decodeToString()
        assertFalse(serialized.contains(ignoredId))
        assertFalse(selected.toString().contains("TEST-001"))
        val json = JSONObject(serialized)
        assertEquals(setOf("schemaVersion", "revision", "cards"), json.keys().asSequence().toSet())
        assertEquals(1, json.getInt("schemaVersion"))
        assertEquals(selected.revision, json.getLong("revision"))
        val cards = json.getJSONArray("cards")
        assertEquals(5, cards.length())
        listOf(2, 0, 3, 4, 1).forEachIndexed { i, position ->
            val card = cards.getJSONObject(i)
            assertEquals(setOf("id", "name", "format", "payload"), card.keys().asSequence().toSet())
            assertEquals(ids[position].toString(), card.getString("id"))
            assertTrue(card.getString("name") == labels[position])
            assertTrue(card.getString("format") == codes[position].format.name)
            assertTrue(card.getString("payload") == codes[position].payload)
        }
        // Fake receiver: replace the complete set on a newer revision only.
        var last = 0L
        var visible = emptySet<String>()
        fun receive(snapshot: WalletFavoriteSnapshot): Boolean {
            val message = JSONObject(snapshot.bytes().decodeToString())
            val revision = message.getLong("revision")
            if (revision <= last) return false
            val rows = message.getJSONArray("cards")
            visible = (0 until rows.length()).map { rows.getJSONObject(it).getString("id") }.toSet()
            last = revision
            return true
        }
        assertTrue(receive(selected))
        for (card in store.load()) {
            if (card.id == ids[1]) store.delete(card)
            else if (card.id != ids[4]) store.edit(card, card.name, false)
        }
        val reduced = store.favoriteSnapshot(ru)
        assertTrue(receive(reduced))
        assertEquals(setOf(ids[4].toString()), visible)
        assertFalse(reduced.bytes().decodeToString().contains("TEST-001"))
        assertFalse(receive(selected))
        assertFalse(receive(reduced))
        val remaining = store.load().single { it.favorite }
        store.delete(remaining)
        assertTrue(receive(store.favoriteSnapshot(ru)))
        assertTrue(visible.isEmpty())
        assertFalse(receive(reduced))
        assertTrue(visible.isEmpty())
    }

    @Test fun receiverRevisionNeverRewindsPhoneAndExhaustionDoesNotMutateCounter() = runBlocking {
        val counter = File(folder.root, "wallet-watch-revision")
        assertEquals(1L, store.favoriteSnapshot(ru).revision)
        assertEquals(44L, store.favoriteSnapshot(ru, 43).revision)
        assertEquals(45L, store.favoriteSnapshot(ru, 12).revision)
        assertTrue(runCatching { store.favoriteSnapshot(ru, Long.MAX_VALUE) }.isFailure)
        assertEquals("45", counter.readText())
        assertTrue(runCatching { store.favoriteSnapshot(ru, -1) }.isFailure)
        assertEquals("45", counter.readText())
    }

    @Test fun snapshotRejectsOverflowWithoutTruncationOrRevisionReuse() = runBlocking {
        fun cards(count: Int, payload: String) = List(count) {
            WalletCard(UUID.randomUUID(), "Fixture", WalletCode(CardFormat.QR, payload), Instant.EPOCH, true)
        }
        assertTrue(runCatching { WalletFavoriteSnapshot.create(cards(25, "A"), ru, 1) }.isFailure)
        assertTrue(runCatching { WalletFavoriteSnapshot.create(cards(24, "\t".repeat(2048)), ru, 1) }.isFailure)
        assertTrue(runCatching { WalletFavoriteSnapshot.create(emptyList(), ru, 0) }.isFailure)
        val counter = File(folder.root, "wallet-watch-revision")
        val numbers = List(6) { async { store.favoriteSnapshot(ru).revision } }.awaitAll()
        assertEquals((1L..6L).toList(), numbers.sorted())
        listOf("x", "-4", Long.MAX_VALUE.toString()).forEach {
            counter.writeText(it)
            assertTrue(runCatching { store.favoriteSnapshot(ru) }.isFailure)
            assertEquals(it, counter.readText())
        }
    }
}
