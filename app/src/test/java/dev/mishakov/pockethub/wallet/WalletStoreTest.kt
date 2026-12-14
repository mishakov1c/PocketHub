package dev.mishakov.pockethub.wallet

import android.net.Uri
import androidx.room.Room
import dev.mishakov.pockethub.data.PocketHubBackup
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.navigation.NavigationState
import dev.mishakov.pockethub.navigation.PocketHubDestination
import java.io.File
import kotlinx.coroutines.runBlocking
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
class WalletStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val file get() = File(folder.root, WalletStore.FILENAME)
    private val store get() = WalletStore(file)

    @Test fun idAndLiteralPayloadSurviveRenameReopenAndDeleteDoesNotAffectOtherCards() = runBlocking {
        val code = WalletCode(CardFormat.QR, "  0012 +  аё 🚗 \n")
        val first = store.add("Карта", code).single()
        val second = store.add("Карта", WalletCode(CardFormat.EAN8, "96385074")).first()
        assertNotEquals(first.id, second.id)
        val oldJson = JSONObject(file.readText())
        assertEquals(1, oldJson.getInt("schemaVersion"))
        oldJson.getJSONArray("cards").getJSONObject(0).put("future", 7)
        file.writeText(oldJson.toString())
        val updated = store.rename(first, "Тест").last()
        assertTrue(updated.updatedAt > first.updatedAt)
        val reopened = store.load().last()
        assertEquals(first.id, reopened.id)
        assertEquals("Тест", reopened.name)
        assertTrue(reopened.code.payload == code.payload && reopened.code.format == code.format)
        assertFalse(reopened.toString().contains(code.payload))
        assertEquals(7, JSONObject(file.readText()).getJSONArray("cards").getJSONObject(0).getInt("future"))
        assertTrue(runCatching { store.delete(first) }.exceptionOrNull() is CardChanged)
        assertEquals(second.id, store.delete(reopened).single().id)
        assertTrue(runCatching { store.rename(reopened, "X") }.exceptionOrNull() is CardChanged)
        assertTrue(store.delete(second).isEmpty())
    }

    @Test fun invalidInputAndCorruptOrNewerWalletCannotOverwriteExistingData() = runBlocking {
        val code = WalletCode(CardFormat.QR, "fixture")
        assertTrue(runCatching { store.add("  ", code) }.isFailure)
        assertFalse(file.exists())
        store.add("Карта", code)
        val old = file.readText()
        for (value in listOf("", "{", old + "x", JSONObject(old).put("schemaVersion", 2).toString())) {
            file.writeText(value)
            assertTrue(runCatching { store.add("Ещё одна", code) }.isFailure)
            assertTrue(file.readText() == value)
        }
    }

    @Test fun offByDefaultNoReminderBackupAndNoUriOrPayloadInNavigationState() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val module = PocketHubModule.WALLET
        val db = Room.inMemoryDatabaseBuilder(app, ReminderDatabase::class.java).build()
        try {
            assertFalse(PocketHubModule.isEnabled(app, module))
            val backup = PocketHubBackup(app, db)
            val before = backup.export()
            PocketHubModule.setEnabled(app, module, true)
            val original = WalletStore(app).add("Клуб", WalletCode(CardFormat.UPCA, "036000291452")).single()
            assertTrue(File(app.noBackupFilesDir, WalletStore.FILENAME).exists())
            PocketHubModule.setEnabled(app, module, false)
            assertEquals(original.id, WalletStore(app).load().single().id)
            assertArrayEquals(before, backup.export())
            assertTrue(db.syncDao().pending(10).isEmpty())
            val nav = NavigationState(PocketHubDestination.Wallet)
            assertEquals(listOf("wallet"), nav.snapshot())
            assertEquals(PocketHubDestination.Wallet, NavigationState.restore(nav.snapshot()).current)
            for (url in listOf("https://example.invalid", "file:///test", "data:image/png;base64,abc")) {
                assertTrue(runCatching { readWalletPhoto(app.contentResolver, Uri.parse(url)) }.isFailure)
            }
        } finally {
            db.close()
        }
    }
}
