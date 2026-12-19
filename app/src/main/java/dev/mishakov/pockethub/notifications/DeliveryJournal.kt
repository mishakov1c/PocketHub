package dev.mishakov.pockethub.notifications

import android.content.Context
import android.os.PowerManager
import dev.mishakov.pockethub.shopping.ShoppingAccountChanged
import dev.mishakov.pockethub.shopping.ShoppingConcurrentEdit
import dev.mishakov.pockethub.shopping.ShoppingNotConnected
import dev.mishakov.pockethub.sync.transport.SyncHttpStatusException
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException

internal enum class DeliverySource(val title: String) {
    PERIODIC("Напоминания · 8410"), PENDING("Отправка · 8411"), FOLLOW_UP("После выхода · 8412"),
    CONFLICT("Решение конфликта · 8413"), MANUAL("Напоминания · вручную"),
    FOREGROUND("Напоминания · приложение"), LIST_PULL("Загрузка списков · 8522"),
    LIST_SYNC("Обмен списками · 8521"), LIST_UI("Списки · приложение"),
    ALARM("Будильник"), CLOUD("Из облака"), APP("Приложение"), SYSTEM("Система"), TEST("Локальная проверка");

    companion object {
        fun reminderJob(id: Int) = when (id) {
            8410 -> PERIODIC
            8411 -> PENDING
            8412 -> FOLLOW_UP
            8413 -> CONFLICT
            else -> FOREGROUND
        }

        fun delivery(source: String) = when {
            source == "broadcast:${ReminderScheduler.ACTION_ALARM}" -> ALARM
            source.startsWith("broadcast:") -> SYSTEM
            source in setOf("cloud-sync", "sync-batch", "sync-remote") -> CLOUD
            else -> APP
        }
    }
}

internal enum class DeliveryStep(val title: String) {
    START("Задача запущена"), EXCHANGE("Начат обмен"), OK("Успешно"),
    APPLIED("Изменения применены"), PARTIAL("Остались изменения"), CONFLICT("Есть конфликт"),
    UNBOUND("Нет активного подключения"), CONFIG("Проверьте настройки доступа"),
    JOINED("Использован параллельный обмен"), FRESH("Пропуск после недавнего обмена"),
    STOP("Остановлено Android"), CANCEL("Прервано"), REJECTED("Не удалось назначить задачу"),
    RECEIVE("Получен сигнал Android"), SET("Назначено"), INEXACT("Назначено без точного времени"),
    DISARM("Предыдущий будильник снят"), POST("Вызов отправки уведомления завершён"),
    VISIBLE("Уведомление уже активно"), BLOCKED("Нет разрешения на уведомления"),
    TIMEOUT("Превышено время ожидания"), NETWORK("Ошибка сети или сервера"),
    ACCESS("Нет доступа к облаку"), CHANGED("Сменилось подключение"), EDIT("Список изменился во время обмена"),
    INVALID("Ошибка проверки данных"), ERROR("Ошибка");

    companion object {
        fun failure(error: Throwable) = when (error) {
            is CancellationException -> CANCEL
            is ShoppingAccountChanged -> CHANGED
            is ShoppingNotConnected -> UNBOUND
            is ShoppingConcurrentEdit -> EDIT
            is SocketTimeoutException -> TIMEOUT
            is SyncHttpStatusException -> if (error.status in listOf(401, 403)) ACCESS else NETWORK
            is IOException -> NETWORK
            is IllegalArgumentException -> INVALID
            else -> ERROR
        }
    }
}

internal enum class DeliveryStage(val title: String) {
    CONNECTION("подключение"), DOWNLOAD("чтение облака"), MERGE("применение"),
    QUEUE("очередь отправки"), UPLOAD("запись в облако"), VERIFY("проверка записи"), NOTIFICATION("уведомление")
}

internal fun deliveryTime(ms: Long) = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss")
    .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(ms))

internal data class DeliveryEntry(
    val time: Long,
    val source: DeliverySource,
    val step: DeliveryStep,
    val idle: Boolean?,
    val due: Long? = null,
    val count: Int? = null,
    val stage: DeliveryStage? = null
) {
    fun encode() = listOf(time, source.name, step.name, idle, due, count, stage?.name).joinToString("|")

    fun describe() = buildString {
        append("${deliveryTime(time)} · ${source.title}\n${step.title}")
        stage?.let { append(" · ${it.title}") }
        count?.let { append(" · изменений $it") }
        due?.let {
            append(" · срок ${deliveryTime(it)}")
            if (step == DeliveryStep.POST || step == DeliveryStep.RECEIVE) append(" · отклонение ${time - it} мс")
        }
        append(" · Doze ${when (idle) { true -> "вкл."; false -> "выкл."; null -> "неизвестно" }}")
    }

    companion object {
        fun parse(line: String): DeliveryEntry? = try {
            val fields = line.split('|')
            require(fields.size == 7)
            DeliveryEntry(fields[0].toLong(), DeliverySource.valueOf(fields[1]), DeliveryStep.valueOf(fields[2]),
                fields[3].toBooleanStrictOrNull(), fields[4].toLongOrNull(), fields[5].toIntOrNull(),
                fields[6].takeUnless { it == "null" }?.let { DeliveryStage.valueOf(it) })
        } catch (_: IllegalArgumentException) { null }
    }
}

/** Only typed, bounded fields cross this boundary. Never import the older free-text trace. */
internal object DeliveryJournal {
    const val LIMIT = 160
    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("delivery_journal_v1", Context.MODE_PRIVATE)

    @Synchronized
    fun record(context: Context, source: DeliverySource, step: DeliveryStep,
               due: Long? = null, count: Int? = null, stage: DeliveryStage? = null) {
        try {
            val idle = try { context.getSystemService(PowerManager::class.java).isDeviceIdleMode }
                catch (_: Exception) { null }
            val entry = DeliveryEntry(System.currentTimeMillis(), source, step, idle, due, count, stage)
            val store = prefs(context)
            val rows = store.getString("events", "").orEmpty().lineSequence()
                .filter { it.isNotEmpty() }.take(LIMIT - 1)
            val update = store.edit().putString("events", (sequenceOf(entry.encode()) + rows).joinToString("\n"))
            if (step == DeliveryStep.START || step == DeliveryStep.OK)
                update.putLong("${source.name}_${step.name}", entry.time)
            if (source == DeliverySource.ALARM && step in setOf(DeliveryStep.SET, DeliveryStep.INEXACT, DeliveryStep.DISARM))
                update.putLong("alarm", due ?: 0L)
            if (step == DeliveryStep.POST && source != DeliverySource.TEST)
                update.putString("posted", entry.encode())
            update.apply()
        } catch (_: Exception) {
            // A diagnostic write must never change delivery, scheduling or retry decisions.
        }
    }

    data class History(val entries: List<DeliveryEntry>, val next: Long?, val posted: DeliveryEntry?,
                       val times: Map<String, Long>) {
        fun last(step: DeliveryStep, vararg sources: DeliverySource): String =
            sources.mapNotNull { times["${it.name}_${step.name}"] }.maxOrNull()?.let(::deliveryTime)
                ?: "нет записи"
    }

    @Synchronized
    fun read(context: Context): History {
        val values = prefs(context).all
        return History((values["events"] as? String).orEmpty().lineSequence()
            .take(LIMIT).mapNotNull { DeliveryEntry.parse(it) }.toList(),
            (values["alarm"] as? Long)?.takeIf { it > 0 },
            (values["posted"] as? String)?.let { DeliveryEntry.parse(it) },
            values.mapNotNull { (k, v) -> (v as? Long)?.let { k to it } }.toMap())
    }

    @Synchronized
    fun clear(context: Context) {
        val store = prefs(context)
        // Keep only the future schedule. Never cancel alarms or touch sync settings.
        check(store.edit().clear().putLong("alarm", store.getLong("alarm", 0)).commit())
    }
}
