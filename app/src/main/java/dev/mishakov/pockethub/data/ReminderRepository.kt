package dev.mishakov.pockethub.data

import androidx.room.withTransaction
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.sync.SyncDao
import dev.mishakov.pockethub.sync.inboxMutationAllowed
import dev.mishakov.pockethub.sync.reminderMutationAllowed
import dev.mishakov.pockethub.sync.observeInboxMutationAllowed
import kotlinx.coroutines.flow.flowOf
import java.util.UUID
import java.math.BigInteger
import dev.mishakov.pockethub.sync.SyncJournal
import dev.mishakov.pockethub.sync.ReminderSyncCodec
import dev.mishakov.pockethub.sync.ReminderSyncCollections
import java.security.MessageDigest
import java.time.LocalDateTime
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ReminderRepository private constructor(
    val dao: ReminderDao,
    private val journal: SyncJournal?,
    private val occurrences: ReminderOccurrenceDao?,
    private val syncDao: SyncDao? = null,
    private val database: ReminderDatabase? = null,
    private val clock: java.time.Clock = java.time.Clock.systemUTC()
) {
    constructor(dao: ReminderDao) : this(dao, null, null)
    constructor(database: ReminderDatabase, clock: java.time.Clock = java.time.Clock.systemUTC()) : this(
        database.reminderDao(), SyncJournal(database), database.occurrenceDao(), database.syncDao(), database, clock
    )

    private fun now() = LocalDateTime.ofInstant(clock.instant(), java.time.ZoneId.systemDefault())

    private suspend fun mutate(id: String, allowCreate: Boolean = false, mutation: suspend () -> Unit) {
        val current = dao.getById(id)
        // A series kept only on this device after rejecting a remote deletion
        // must not re-enter the journal or the outbox.
        if (journal == null || current?.syncLocalOnly == true) mutation()
        else if (current == null && !allowCreate) mutation()
        else journal.recordLocal(ReminderSyncCollections.REMINDERS, id, stampFields = true) {
            mutation()
            dao.getById(id)?.let(ReminderSyncCodec::encode)
        }
    }

    /**
     * Occurrence rows describe slots of the previous schedule. A schedule change
     * removes only exceptions whose original slot no longer exists; the rest stay
     * valid. Deletions are journaled as tombstones so a stale occurrence change
     * from another device cannot resurrect an invalid exception.
     */
    private suspend fun deleteOccurrenceRows(
        seriesId: String,
        keepValidFor: ReminderEntity? = null
    ) {
        val occurrenceDao = occurrences ?: return
        val rows = occurrenceDao.getForSeries(seriesId).filter { row ->
            val slot = row.originalDateTime()
            keepValidFor == null || slot == null || keepValidFor.scheduleEpoch != row.scheduleEpoch ||
                (!keepValidFor.isScheduledSlot(slot) && row.stateValue()?.isDeliverable == true)
        }
        // A series kept only on this device must not create sync tombstones.
        val localOnly = dao.getById(seriesId)?.syncLocalOnly == true
        for (row in rows) {
            val sync = journal
            if (sync == null || localOnly) {
                occurrenceDao.delete(row.id)
            } else {
                sync.recordLocal(ReminderSyncCollections.OCCURRENCES, row.id) {
                    occurrenceDao.delete(row.id)
                    null
                }
            }
        }
    }

    companion object {
        // Receivers and UI mutations share the same process and must not interleave
        // delivery with an edit, toggle or deletion.
        internal val mutationLock = Mutex()
    }

    val reminders = dao.observeAll()
    internal val inboxAllowed = database?.let(::observeInboxMutationAllowed) ?: flowOf(true)

    private suspend fun requireWritable(inbox: Boolean = false) {
        if (database != null && !(if (inbox) inboxMutationAllowed(database) else reminderMutationAllowed(database)))
            throw ReminderChangeBlocked("Обновите все устройства и завершите синхронизацию перед изменением дел.")
    }

    private suspend fun <T> transaction(block: suspend () -> T): T =
        if (database != null) database.withTransaction { block() } else block()

    private fun validInboxTitle(title: String): String {
        require(title.isNotBlank()) { "Введите название." }
        return title.trim()
    }

    private fun newEpoch() = UUID.randomUUID().toString()
    private suspend fun openInbox() = dao.getAllForBackup().filter { it.isInbox }
        .sortedWith(compareBy<ReminderEntity>({ it.inboxRank }, { it.id }))

    private suspend fun writeRank(row: ReminderEntity, rank: Long) {
        if (row.inboxRank != rank) { verify(row.id, row, null); mutate(row.id) { dao.save(row.copy(inboxRank = rank)) } }
    }

    private suspend fun appendRank(): Long {
        val rows = openInbox()
        val last = rows.lastOrNull()?.inboxRank ?: 0L
        if (last <= Long.MAX_VALUE - 1024) return last + 1024
        rows.forEachIndexed { index, row -> writeRank(row, (index + 1L) * 1024) }
        return (rows.size + 1L) * 1024
    }

    private suspend fun createInboxLocked(id: String, title: String) {
        requireWritable(true)
        val name = validInboxTitle(title)
        transaction {
            val existing = dao.getById(id)
            // Same client submit token can be retried after rotation or receipt loss.
            // A different title or already retired root is never resurrected.
            if (existing?.isInbox == true && existing.title == name) return@transaction
            if (existing != null || syncDao?.record(ReminderSyncCollections.REMINDERS, id) != null)
                throw ReminderChangeBlocked("Это дело уже сохранено. Обновите список.")
            val row = ReminderEntity(id, name, null, "once", true, null, null,
                kind = "inbox", inboxRank = appendRank(), scheduleEpoch = newEpoch())
            require(row.scheduleIssue() == null)
            mutate(id, allowCreate = true) { dao.save(row) }
        }
    }

    suspend fun createInbox(title: String, id: String = UUID.randomUUID().toString()) =
        mutationLock.withLock { createInboxLocked(id, title) }

    suspend fun renameInbox(expected: ReminderEntity, title: String) = mutationLock.withLock {
        requireWritable(true); verify(expected.id, expected, null)
        if (!expected.isInbox) throw ReminderChangeBlocked("Дело уже получило срок.")
        val name = validInboxTitle(title)
        if (name != expected.title) mutate(expected.id) { dao.save(expected.copy(title = name)) }
    }

    suspend fun finishInbox(expected: ReminderEntity) = mutationLock.withLock {
        requireWritable(true); verify(expected.id, expected, null)
        if (!expected.isInbox) throw ReminderChangeBlocked("Дело уже получило срок.")
        deleteLocked(expected.id)
    }

    suspend fun reorderInbox(expected: List<ReminderEntity>, fromId: String, toId: String) = mutationLock.withLock {
        requireWritable(true)
        transaction {
            val rows = openInbox()
            if (rows != expected) throw ReminderChangeBlocked("Список изменился. Повторите перемещение.")
            val from = rows.indexOfFirst { it.id == fromId }; val to = rows.indexOfFirst { it.id == toId }
            if (from == -1 || to == -1 || from == to) return@transaction
            val ordered = rows.toMutableList(); val moved = ordered.removeAt(from); ordered.add(to, moved)
            verify(moved.id, moved, null)
            val before = ordered.getOrNull(to - 1)?.inboxRank
            val after = ordered.getOrNull(to + 1)?.inboxRank
            val candidate = when {
                before == null && after == null -> 1024L
                before == null -> after?.takeIf { it >= Long.MIN_VALUE + 1024 }?.minus(1024)
                after == null -> before.takeIf { it <= Long.MAX_VALUE - 1024 }?.plus(1024)
                else -> BigInteger.valueOf(before).add(BigInteger.valueOf(after).subtract(BigInteger.valueOf(before)).divide(BigInteger.valueOf(2))).toLong()
                    .takeIf { it > before && it < after }
            }
            if (candidate != null) writeRank(moved, candidate)
            else ordered.forEachIndexed { index, row -> writeRank(row, (index + 1L) * 1024) }
        }
    }

    private suspend fun switchKind(current: ReminderEntity, title: String, due: String?,
        expectedOccurrences: List<ReminderOccurrenceEntity>? = null) {
        requireWritable(true)
        val name = validInboxTitle(title)
        val rows = occurrences?.getForSeries(current.id).orEmpty()
        if (!current.isInbox && !current.canReturnToInbox(current.hasClosedSlot(rows)))
            throw ReminderChangeBlocked(if (current.repeat == "once") "Только открытое одноразовое напоминание можно переместить в Inbox."
                else "Только активную серию с корректным расписанием можно переместить в Inbox.")
        // A whole recurring series is a destructive schedule transition, not
        // deletion of its root. Recheck every projected occurrence the user
        // was shown when confirming; an independent peer edit must not be
        // silently swept away while the dialog is open.
        if (!current.isInbox && current.repeat != "once" &&
            (expectedOccurrences == null || rows.associateBy { it.id } != expectedOccurrences.associateBy { it.id }))
            throw ReminderChangeBlocked("Срабатывания серии изменились. Подтвердите перенос заново.")
        if (due != null) {
            val date = ReminderDates.parseStorage(due)
            if (date == null || date <= now() || java.time.ZoneId.systemDefault().rules.getValidOffsets(date).size != 1)
                throw ReminderChangeBlocked("Выберите допустимый будущий срок.")
        }
        transaction {
            // A fresh epoch invalidates all old projections. No child
            // tombstones are needed: they could conflict with a peer's valid
            // historical action and are not an explicit user deletion.
            occurrences?.deleteForSeries(current.id)
            val next = current.copy(title = name, dueLocal = due, kind = if (due == null) "inbox" else "scheduled",
                inboxRank = if (due == null) appendRank() else null, scheduleEpoch = newEpoch(), repeat = "once",
                active = true, explicitlyActive = true, repeatDay = null, repeatMonth = null, hourInterval = null,
                lastHandledLocal = null, repeatWeekdays = null, quietStartHour = null, quietEndHour = null)
            require(next.scheduleIssue() == null)
            mutate(current.id) { dao.save(next) }
        }
    }

    suspend fun scheduleInbox(expected: ReminderEntity, due: LocalDateTime) = mutationLock.withLock {
        verify(expected.id, expected, null)
        if (!expected.isInbox) throw ReminderChangeBlocked("У дела уже есть срок.")
        switchKind(expected, expected.title, ReminderDates.formatStorage(due))
    }

    suspend fun returnToInbox(expected: ReminderEntity, expectedOccurrences: List<ReminderOccurrenceEntity>? = null) = mutationLock.withLock {
        verify(expected.id, expected, null)
        if (expected.isInbox) throw ReminderChangeBlocked("Дело уже в Inbox.")
        switchKind(expected, expected.title, null, expectedOccurrences)
    }

    suspend fun save(item: ReminderEntity, activeChanged: Boolean = false) =
                mutationLock.withLock {
            if (item.isInbox) createInboxLocked(item.id, item.title)
            else { requireWritable(); saveLocked(item, activeChanged) }
        }

    internal suspend fun saveEdit(
        item: ReminderEntity,
        activeChanged: Boolean,
        expected: ReminderEntity? = null,
        restart: Boolean = false,
        expectedOccurrences: List<ReminderOccurrenceEntity>? = null
    ) = mutationLock.withLock {
        val current = dao.getById(item.id) ?: throw ReminderChangeBlocked("Напоминание уже удалено.")
        if (expected != null && (expected.title != current.title || !current.hasSameSchedule(expected) ||
                expected.explicitlyActive != current.explicitlyActive)) {
            throw ReminderChangeBlocked("Напоминание изменилось. Откройте редактор ещё раз.")
        }
        requireWritable(current.isInbox || item.isInbox)
        if (current.isInbox || item.isInbox) {
            verify(current.id, expected, null)
            if (current.isInbox && item.isInbox) {
                val name = validInboxTitle(item.title)
                mutate(current.id) { dao.save(current.copy(title = name)) }
            } else switchKind(current, item.title, item.dueLocal, expectedOccurrences)
            return@withLock
        }
        val rows = occurrences?.getForSeries(item.id).orEmpty()
        val closed = current.hasClosedSlot(rows)
        val scheduleChanged = !current.hasSameSchedule(item)
        if (syncDao?.hasReminderConflict(item.id) == true) throw ReminderChangeBlocked(CONFLICT_PROTECTION)
        if (activeChanged && item.active && !current.explicitlyActive && current.repeat == "once" &&
            (if (current.hasSameSchedule(item)) current.requiresFreshDeadline(rows, now())
                else ReminderDates.parseStorage(item.dueLocal)?.isAfter(now()) != true)) {
            throw ReminderChangeBlocked(NEW_DEADLINE_REQUIRED)
        }
        if (restart || activeChanged || scheduleChanged) {
            if (restart && !closed) throw ReminderChangeBlocked("Срабатывание изменилось. Откройте редактор ещё раз.")
            if (closed) {
                if (!restart || !item.active || item.dueLocal == current.dueLocal ||
                    ReminderDates.parseStorage(item.dueLocal)?.isAfter(now()) != true) {
                    throw ReminderChangeBlocked(NEW_DEADLINE_REQUIRED)
                }
                restartLocked(current, item)
                return@withLock
            }
        }
        saveLocked(item, activeChanged)
    }

    // Both clients derive the same successor ID when rearming the same closed
    // one-off offline. Late notifications for the old ID cannot affect this run.
    private suspend fun restartLocked(current: ReminderEntity, item: ReminderEntity) {
        val db = requireNotNull(database)
        val nextId = MessageDigest.getInstance("SHA-256")
            .digest("restart:${current.id}".toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it) }
        val next = item.copy(id = nextId, active = true, explicitlyActive = true,
            lastHandledLocal = null, favorite = current.favorite, syncLocalOnly = current.syncLocalOnly)
        require(next.scheduleIssue() == null)
        db.withTransaction {
            if (dao.getById(next.id) != null ||
                syncDao?.record(ReminderSyncCollections.REMINDERS, next.id) != null) {
                throw ReminderChangeBlocked("Новый запуск уже существует. Обновите список.")
            }
            deleteLocked(current.id)
            if (current.syncLocalOnly) dao.save(next) else saveLocked(next, activeChanged = true)
        }
    }

    private suspend fun saveLocked(item: ReminderEntity, activeChanged: Boolean) {
        require(item.scheduleIssue() == null) { "Invalid reminder schedule" }
        val current = dao.getById(item.id)
        val saved = if (current == null) item else {
            val sameSchedule = current.hasSameSchedule(item)
            val explicitlyActive = if (activeChanged) item.active else current.explicitlyActive
            val handled = current.lastHandledLocal.takeIf { sameSchedule }
            val hasPendingOccurrence = occurrences?.getForSeries(item.id)
                ?.any { it.scheduleEpoch == current.scheduleEpoch && it.stateValue()?.isDeliverable == true } == true
            item.copy(
                favorite = current.favorite, scheduleEpoch = current.scheduleEpoch,
                explicitlyActive = explicitlyActive,
                // A series kept only on this device must stay local-only after
                // editing; the editor builds a fresh entity without the flag.
                syncLocalOnly = current.syncLocalOnly,
                active = if (sameSchedule && !activeChanged) current.active
                    else explicitlyActive &&
                        !(item.repeat == "once" && handled != null && !hasPendingOccurrence),
                lastHandledLocal = handled
            )
        }
        // Occurrence exceptions describe slots of the previous schedule. Keep an
        // exception only while its original slot still exists in the new schedule.
        val scheduleChanged = current != null && !current.hasSameSchedule(item)
        suspend fun saveSeries() {
            mutate(item.id, allowCreate = true) {
                dao.save(saved)
                if (scheduleChanged) deleteOccurrenceRows(item.id, keepValidFor = saved)
                if (database != null && current?.explicitlyActive == false && saved.explicitlyActive) {
                    ReminderOccurrenceRepository(database, clock).closeExpiredOnEnable(saved)
                }
            }
        }
        if (database != null) database.withTransaction { saveSeries() } else saveSeries()
    }

    private suspend fun verify(id: String, expected: ReminderEntity?, plan: OccurrencePlan?) {
        if (syncDao?.hasReminderConflict(id) == true) throw ReminderChangeBlocked(CONFLICT_PROTECTION)
        if (expected != null && dao.getById(id) != expected ||
            plan != null && (plan.series.id != id || occurrences?.getForSeries(id) != plan.exceptions)) {
            throw ReminderChangeBlocked("Срабатывание уже изменилось. Обновите список.")
        }
    }

    suspend fun setFavorite(id: String, favorite: Boolean, expected: ReminderEntity? = null,
        plan: OccurrencePlan? = null) = mutationLock.withLock {
        requireWritable()
        verify(id, expected, plan)
        val current = dao.getById(id) ?: return@withLock
        if (current.favorite != favorite) mutate(id) { dao.save(current.copy(favorite = favorite)) }
    }

    suspend fun setActive(id: String, active: Boolean, checkDeadline: Boolean = false,
        expected: ReminderEntity? = null, plan: OccurrencePlan? = null) = mutationLock.withLock {
        requireWritable()
        verify(id, expected, plan)
        if (dao.getById(id)?.isInbox == true) throw ReminderChangeBlocked("Дело без срока нельзя выключить.")
        val rows = occurrences?.getForSeries(id).orEmpty()
        if (active && checkDeadline) {
            val current = dao.getById(id) ?: throw ReminderChangeBlocked("Напоминание уже удалено.")
            if (current.requiresFreshDeadline(rows, now())) {
                throw ReminderChangeBlocked(NEW_DEADLINE_REQUIRED)
            }
        }
        if (active && dao.getById(id)?.hasClosedSlot(rows) == true) {
            throw ReminderChangeBlocked(NEW_DEADLINE_REQUIRED)
        }
        val current = dao.getById(id)
        suspend fun toggle() {
            mutate(id) {
                dao.setActive(id, active)
                if (active && current?.hasFutureException(rows, now()) == true) dao.reopenOnce(id)
                if (database != null && active && current?.explicitlyActive == false) {
                    ReminderOccurrenceRepository(database, clock).closeExpiredOnEnable(current)
                }
            }
        }
        if (database != null) database.withTransaction { toggle() } else toggle()
    }

    internal suspend fun deleteConfirmed(expected: ReminderEntity, plan: OccurrencePlan? = null) = mutationLock.withLock {
        requireWritable(expected.isInbox)
        if (plan != null) verify(expected.id, expected, plan)
        val current = dao.getById(expected.id) ?: throw ReminderChangeBlocked("Напоминание уже удалено.")
        if (current != expected) throw ReminderChangeBlocked("Напоминание изменилось. Подтвердите удаление заново.")
        if (syncDao?.hasReminderConflict(expected.id) == true) throw ReminderChangeBlocked(CONFLICT_PROTECTION)
        deleteLocked(expected.id)
    }

    suspend fun delete(id: String) = mutationLock.withLock { requireWritable(dao.getById(id)?.isInbox == true); deleteLocked(id) }

    private suspend fun deleteLocked(id: String) {
        suspend fun remove() {
            mutate(id) {
                deleteOccurrenceRows(id)
                dao.delete(id)
            }
        }
        // Local-only series bypass SyncJournal, but must still delete atomically.
        if (database != null) database.withTransaction { remove() } else remove()
    }
}
