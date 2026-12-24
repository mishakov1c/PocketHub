package dev.mishakov.pockethub

import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PowerManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.notifications.ReminderDiagnostics
import dev.mishakov.pockethub.notifications.ReminderScheduler
import dev.mishakov.pockethub.sync.*
import dev.mishakov.pockethub.sync.transport.ImmutableObjectStore
import dev.mishakov.pockethub.sync.transport.SyncSpaceIdentity
import dev.mishakov.pockethub.sync.transport.SyncWire
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** The CI harness owns this disposable emulator. No credential or provider request. */
@RunWith(AndroidJUnit4::class)
class ReminderBackgroundDeviceTest {
    private val space = SyncSpaceIdentity("00000000-0000-4000-8000-000000000015")
    private val local = ReminderEntity("boot-test", "Local", "2099-02-02T10:00:00", "once", true, null, null)

    @Test fun serviceAndDisposableDeviceStages() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val component = ComponentName(context, ReminderSyncJob::class.java)
        val service = context.packageManager.getServiceInfo(component, 0)
        assertEquals("android.permission.BIND_JOB_SERVICE", service.permission)
        assertTrue(service.exported && service.enabled)

        // The regular connected suite only checks the installed manifest.
        val stage = InstrumentationRegistry.getArguments().getString("reminderProbe") ?: return@runBlocking
        require(context.packageName == "dev.mishakov.pockethub.release.dev")
        require(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        val db = ReminderDatabase.getInstance(context)
        val jobs = context.getSystemService(JobScheduler::class.java)
        val metadata = context.getSharedPreferences("reminder_sync", Context.MODE_PRIVATE)
        val power = context.getSystemService(PowerManager::class.java)
        fun lastAlarmIs(row: ReminderEntity) {
            val at = requireNotNull(ReminderDates.parseStorage(row.dueLocal!!))
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val log = ReminderDiagnostics.read(context)
            assertFalse(log.contains("ACTIVITY_RESUME"))
            val armed = log.lineSequence().last { it.contains(" ALARM_SET mode=") }
            assertTrue(armed.contains("epochMs=$at"))
        }

        when (stage) {
            "prepare" -> {
                require(metadata.all.isEmpty() && db.syncDao().connection() == null)
                require(db.reminderDao().getAllForBackup().isEmpty())
                db.syncDao().bindConnection(SyncConnectionEntity(spaceId = space.id))
                db.reminderDao().save(local)
                // Model a saved, bound profile with temporarily inaccessible credentials.
                check(metadata.edit().putString("provider", SyncProvider.WEBDAV.id).commit())
                ReminderSyncJob.restoreIfConfigured(context)
                ReminderScheduler(context, db.reminderDao(), db.occurrenceDao()).reconcile("probe")
                lastAlarmIs(local)
                assertTrue(requireNotNull(jobs.getPendingJob(8410)).isPersisted)
            }
            "idle" -> {
                assertFalse(power.isInteractive)
                assertTrue(power.isDeviceIdleMode)
                assertEquals(local, db.reminderDao().getById(local.id))
                assertNull(AndroidSyncConfigSource(context).load())
                val periodic = requireNotNull(jobs.getPendingJob(8410))
                assertTrue(periodic.isPersisted)
                assertNotNull(periodic.requiredNetwork)
                val log = ReminderDiagnostics.read(context)
                assertTrue(log.contains("RECEIVER_FINISHED action=android.intent.action.BOOT_COMPLETED"))
                assertTrue(log.contains("SYNC_JOB_CONFIG_UNAVAILABLE id=8410"))
                lastAlarmIs(local)

                // Call the same pass as the service, but explicitly supply an in-memory
                // peer. This proves local processing in idle, NOT network access in Doze.
                val peer = object : ImmutableObjectStore {
                    val files = linkedMapOf(SyncSpaceIdentity.OBJECT_NAME to space.encode())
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
                val cloud = ReminderCloudSync(context, db, config) { peer }
                val remote = local.copy(id = "peer-test", title = "New", dueLocal = "2098-01-01T07:00:00")
                suspend fun apply(counter: Long, row: ReminderEntity?) {
                    val revision = SyncRevision(counter, "synthetic-peer")
                    val change = SyncChange(remote.id, revision, row?.let(ReminderSyncCodec::encode))
                    val envelope = SyncEnvelope(ReminderSyncCollections.REMINDERS, change)
                    peer.createIfAbsent(SyncWire.name(revision), SyncWire.encode(envelope))
                    assertFalse(ReminderSyncJob.runPass(context, ReminderSyncJob.PERIODIC, cloud))
                    assertEquals(row, db.reminderDao().getById(remote.id))
                    lastAlarmIs(row ?: local)
                    assertFalse(power.isInteractive)
                    assertTrue(power.isDeviceIdleMode)
                }
                apply(101, remote)
                apply(102, remote.copy(title = "Moved", dueLocal = "2098-01-01T11:00:00"))
                apply(103, null)
                assertEquals(local, db.reminderDao().getById(local.id))
                assertTrue(db.syncDao().pending(1).isEmpty())
            }
            else -> error("Unknown probe stage")
        }
    }
}
