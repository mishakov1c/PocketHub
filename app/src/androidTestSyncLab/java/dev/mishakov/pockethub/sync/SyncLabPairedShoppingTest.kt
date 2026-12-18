package dev.mishakov.pockethub.sync

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.BuildConfig
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.shopping.*
import dev.mishakov.pockethub.sync.transport.ShoppingObjectPolicy
import dev.mishakov.pockethub.sync.transport.SyncLabPolicy
import dev.mishakov.pockethub.sync.transport.WebDavObjectStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Disposable two-phase personal-list test. All storage and sync paths are production entry points. */
@RunWith(AndroidJUnit4::class)
class SyncLabPairedShoppingTest {
    @Test fun pair() = runBlocking<Unit> {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val args = InstrumentationRegistry.getArguments()
        assertTrue(BuildConfig.SYNC_LAB)
        assertEquals("dev.mishakov.pockethub.release.synclab", context.packageName)
        val phase = args.getString("syncLabPairPhase")
        require(phase == "android-send" || phase == "android-return")

        val config = SyncConfig(SyncProvider.WEBDAV, SyncLabPolicy.ROOT, "sync-lab", "synthetic-fixture-only")
        val credentials = AndroidSyncConfigSource(context)
        val db = ReminderDatabase.getInstance(context)
        val reminders = ReminderCloudSync(context, db)
        val disk = ShoppingLocal(context)
        val cloud = shoppingCloud(context, disk)
        val root = WebDavObjectStore(config.folder, config.username, config.password)
        val listsDirectory = WebDavObjectStore(
            config.folder + SHOPPING_V2_NAMESPACE + "/", config.username, config.password,
            shopping = ShoppingObjectPolicy(SHOPPING_V2_LIMIT + 1) { it == SHOPPING_V2_PROBE || shoppingV2File(it) }
        )

        val listId = "11111111-1111-4111-8111-111111111111"
        val itemId = "22222222-2222-4222-8222-222222222222"
        fun checkProjection(state: ShoppingLocalState, itemTitle: String, quantity: String, purchased: Boolean) {
            val list = state.lists.single()
            assertEquals(listId, list.id)
            assertEquals("Android lab list", list.title)
            val item = list.items.single()
            assertEquals(itemId, item.id)
            assertEquals(itemTitle, item.title)
            assertEquals(quantity, item.quantity)
            assertEquals(purchased, item.purchased)
        }
        fun evidence(action: String, space: String) {
            instrument.sendStatus(2, Bundle().apply {
                putString("stream", "\nSYNC_LAB_ANDROID_LISTS_$action space=$space\n")
            })
        }

        if (phase == "android-send") {
            assertNull(reminders.connectionId())
            assertNull(credentials.load())
            assertEquals(ShoppingLocalState(), disk.read())
            assertTrue(root.listNames().isEmpty())
            assertNull(listsDirectory.listIfPresent())
            credentials.save(config)
            assertEquals(config, credentials.load())
            reminders.confirmFirstSync(reminders.prepareFirstSync(config))
            val space = requireNotNull(reminders.connectionId())

            PocketHubModule.setEnabled(context, PocketHubModule.SHOPPING, true)
            disk.mutate {
                it.copy(lists = listOf(ShoppingLocalList(listId, "Android lab list", listOf(
                    ShoppingLocalItem(itemId, "Android lab item", "2 kg")
                ))), selectedListId = listId)
            }
            val beforeEnrollment = disk.read()
            val preview = cloud.preview()
            assertEquals(beforeEnrollment, disk.read())
            assertTrue(preview.incoming.isEmpty())
            assertNull(listsDirectory.listIfPresent())
            val sent = cloud.enable(preview)
            checkProjection(sent, "Android lab item", "2 kg", false)
            val journal = requireNotNull(ShoppingLocal(context).read().history)
            assertEquals(space, journal.spaceId)
            assertEquals(2, journal.records.size)
            assertEquals(0, journal.pending)
            assertEquals(journal.records.map { it.id }.toSet(), journal.confirmed)
            assertEquals(setOf(SHOPPING_V2_PROBE) + journal.records.map { it.filename },
                listsDirectory.listNames().toSet())
            evidence("SENT", space)
        } else {
            val space = requireNotNull(reminders.connectionId())
            assertEquals(space, args.getString("syncLabPairSpace"))
            assertEquals(config, credentials.load())
            assertTrue(PocketHubModule.isEnabled(context, PocketHubModule.SHOPPING))
            val existing = requireNotNull(disk.read().history)
            assertTrue(existing.active)
            assertEquals(space, existing.spaceId)
            assertEquals(0, existing.pending)

            val before = listsDirectory.listNames().toSet()
            assertEquals(4, before.size)
            assertTrue(SHOPPING_V2_PROBE in before)
            val returned = cloud.sync()
            checkProjection(returned, "Windows lab item", "3 kg", true)
            val journal = requireNotNull(ShoppingLocal(context).read().history)
            assertEquals(existing.account, journal.account)
            assertEquals(space, journal.spaceId)
            assertEquals(3, journal.records.size)
            assertEquals(0, journal.pending)
            assertEquals(returned, cloud.sync())
            assertEquals(before, listsDirectory.listNames().toSet())
            assertEquals(setOf(SHOPPING_V2_PROBE) + journal.records.map { it.filename }, before)
            evidence("RETURNED", space)
        }
    }
}
