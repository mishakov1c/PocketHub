package dev.mishakov.pockethub.notifications

import android.app.job.JobParameters
import android.content.Context
import android.os.Build
import android.os.PowerManager
import java.util.concurrent.atomic.AtomicLong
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
import kotlinx.coroutines.asContextElement
import java.util.concurrent.ThreadLocalRandom

/** Random local correlation only. Never derived from a reminder, account or device. */
internal object DeliveryTrace {
    const val EXTRA = "delivery_trace"
    private val active = ThreadLocal<Long>()
    // A random starting point per process and a non-repeating sequence within the 32-bit log format.
    private val sequence = AtomicLong(ThreadLocalRandom.current().nextLong(1L, 0x100000000L))
    fun fresh(): Long = sequence.getAndUpdate { if (it >= 0xffffffffL) 1L else it + 1L }
    fun current() = active.get() ?: fresh()
    fun context(id: Long) = active.asContextElement(id)
}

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
    START("Задача запущена"), EXCHANGE("Начат обмен"), STAGE("Начат этап"), OK("Успешно"),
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

/** Only Android's explicit reason, never an inference from Doze or network state. */
internal enum class DeliveryStop(val title: String) {
    UNAVAILABLE("причина недоступна на этой версии Android"),
    UNKNOWN("причина не определена"), QUOTA("исчерпана квота Android"),
    NETWORK("изменились условия сети"), BACKGROUND("ограничена работа в фоне"),
    STANDBY("ограничение режима ожидания"), DEVICE("ограничение состояния устройства"),
    TIMEOUT("истекло время выполнения"), USER("остановлено пользователем"),
    APP("отменено приложением"), PRIORITY("уступила место более приоритетной задаче"),
    BATTERY("низкий заряд"), CHARGING("нет зарядки"), IDLE("устройство вышло из простоя"),
    STORAGE("мало свободного места"), SYSTEM("системная обработка"),
    LAUNCH("изменилось ожидаемое время запуска приложения");

    companion object {
        fun read(params: JobParameters): DeliveryStop {
            if (Build.VERSION.SDK_INT < 31) return UNAVAILABLE
            return try { from(params.stopReason) }
            catch (_: RuntimeException) { UNKNOWN }
            catch (_: LinkageError) { UNKNOWN }
        }

        fun from(reason: Int?) = when (reason) {
            null -> UNAVAILABLE
            JobParameters.STOP_REASON_QUOTA -> QUOTA
            JobParameters.STOP_REASON_CONSTRAINT_CONNECTIVITY -> NETWORK
            JobParameters.STOP_REASON_BACKGROUND_RESTRICTION -> BACKGROUND
            JobParameters.STOP_REASON_APP_STANDBY -> STANDBY
            JobParameters.STOP_REASON_DEVICE_STATE -> DEVICE
            JobParameters.STOP_REASON_TIMEOUT, JobParameters.STOP_REASON_TIMEOUT_ABANDONED -> TIMEOUT
            JobParameters.STOP_REASON_USER -> USER
            JobParameters.STOP_REASON_CANCELLED_BY_APP -> APP
            JobParameters.STOP_REASON_PREEMPT -> PRIORITY
            JobParameters.STOP_REASON_CONSTRAINT_BATTERY_NOT_LOW -> BATTERY
            JobParameters.STOP_REASON_CONSTRAINT_CHARGING -> CHARGING
            JobParameters.STOP_REASON_CONSTRAINT_DEVICE_IDLE -> IDLE
            JobParameters.STOP_REASON_CONSTRAINT_STORAGE_NOT_LOW -> STORAGE
            JobParameters.STOP_REASON_SYSTEM_PROCESSING -> SYSTEM
            JobParameters.STOP_REASON_ESTIMATED_APP_LAUNCH_TIME_CHANGED -> LAUNCH
            else -> UNKNOWN
        }
    }
}

/** A contemporaneous observation, independent of the reason supplied by JobScheduler. */
internal enum class DeliveryThermal(val title: String) {
    UNAVAILABLE("недоступно до Android 10"), UNKNOWN("неизвестно"),
    NONE("нет"), LIGHT("лёгкие"), MODERATE("умеренные"), SEVERE("сильные"),
    CRITICAL("критические"), EMERGENCY("аварийный режим"), SHUTDOWN("порог отключения");

    companion object {
        fun sample(context: Context): DeliveryThermal = read(Build.VERSION.SDK_INT) {
            val power = context.getSystemService(PowerManager::class.java)
            if (Build.VERSION.SDK_INT >= 29) power?.currentThermalStatus else null
        }

        internal fun read(sdk: Int, status: () -> Int?): DeliveryThermal {
            if (sdk < 29) return UNAVAILABLE
            return try {
                when (status()) {
                    PowerManager.THERMAL_STATUS_NONE -> NONE
                    PowerManager.THERMAL_STATUS_LIGHT -> LIGHT
                    PowerManager.THERMAL_STATUS_MODERATE -> MODERATE
                    PowerManager.THERMAL_STATUS_SEVERE -> SEVERE
                    PowerManager.THERMAL_STATUS_CRITICAL -> CRITICAL
                    PowerManager.THERMAL_STATUS_EMERGENCY -> EMERGENCY
                    PowerManager.THERMAL_STATUS_SHUTDOWN -> SHUTDOWN
                    else -> UNKNOWN
                }
            } catch (_: RuntimeException) { UNKNOWN }
              catch (_: LinkageError) { UNKNOWN }
        }
    }
}

internal enum class DeliveryStage(val title: String) {
    CONNECTION("подключение"), DOWNLOAD("чтение облака"), MERGE("применение"),
    QUEUE("очередь отправки"), UPLOAD("запись в облако"), VERIFY("проверка записи"), NOTIFICATION("уведомление")
}

internal fun deliveryTime(ms: Long) = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss")
    .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(ms))

internal enum class ExchangeReason(val title: String) {
    FIRST("подключение"), MANUAL("вручную"), LOCAL("локальное изменение"),
    RESUME("возврат в приложение"), POLL("проверка в приложении"), NETWORK("появление сети"),
    BACKGROUND("задание Android"), WINDOW("сигнал Android"), CHOICE("решение конфликта")
}

/** Bounded typed extension of the existing local log. Never persist raw network strings. */
internal data class ExchangeSummary(
    val reason: ExchangeReason, val started: Long, val duration: Long,
    val found: Int, val downloaded: Int, val cached: Int, val applied: Int, val sent: Int,
    val pending: Long?, val conflicts: Int?, val requests: Int, val retries: Int, val http: Int?
) {
    fun encode() = listOf(reason.name, started, duration, found, downloaded, cached, applied, sent,
        pending, conflicts, requests, retries, http).joinToString(",")

    fun describe() = buildString {
        append("\n${deliveryTime(started)} · ${reason.title} · $duration мс · повторов $retries")
        append("\nВ облаке $found · скачано $downloaded · из кеша $cached · запросов $requests")
        append("\nПрименено $applied · отправлено $sent · очередь ${pending ?: "?"} · конфликтов ${conflicts ?: "?"}")
        http?.let { append(" · HTTP $it") }
    }

    companion object {
        fun parse(raw: String): ExchangeSummary {
            val p = raw.split(',')
            require(p.size == 13)
            return ExchangeSummary(ExchangeReason.valueOf(p[0]), p[1].toLong().also { require(it in 1..253402300799999L) },
                p[2].toLong(), p[3].toInt(), p[4].toInt(), p[5].toInt(), p[6].toInt(), p[7].toInt(),
                p[8].toLongOrNull(), p[9].toIntOrNull(), p[10].toInt(), p[11].toInt(),
                p[12].toIntOrNull()?.takeIf { it in 100..599 })
        }
    }
}

internal data class DeliveryEntry(
    val time: Long,
    val source: DeliverySource,
    val step: DeliveryStep,
    val idle: Boolean?,
    val due: Long? = null,
    val count: Int? = null,
    val stage: DeliveryStage? = null,
    val trace: Long? = null,
    val stop: DeliveryStop? = null,
    val thermal: DeliveryThermal? = null,
    val exchange: ExchangeSummary? = null
) {
    fun encode() = listOf(time, source.name, step.name, idle, due, count, stage?.name, trace, stop?.name, thermal?.name).joinToString("|") +
        exchange?.let { "|" + it.encode() }.orEmpty()

    val result: String get() = step.title + stop?.let { " · ${it.title}" }.orEmpty()

    fun describe() = buildString {
        append("${deliveryTime(time)} · ${source.title}\n$result")
        trace?.let { append(" · ID ${it.toString(16).padStart(8, '0')}") }
        stage?.let { append(" · ${it.title}") }
        exchange?.let { append(it.describe()) } ?: count?.let { append(" · изменений $it") }
        due?.let {
            append(" · срок ${deliveryTime(it)}")
            if (step == DeliveryStep.POST || step == DeliveryStep.RECEIVE) append(" · отклонение ${time - it} мс")
        }
        append(" · Тепловые ограничения при событии: ${thermal?.title ?: "нет замера"}")
        append(" · Doze ${when (idle) { true -> "вкл."; false -> "выкл."; null -> "неизвестно" }}")
    }

    companion object {
        fun parse(line: String): DeliveryEntry? = try {
            val fields = line.split('|')
            require(fields.size in 7..11)
            val id = fields.getOrNull(7)?.takeUnless { it == "null" }?.let {
                it.toLong().also { number -> require(number in 1L..0xffffffffL) }
            }
            DeliveryEntry(fields[0].toLong(), DeliverySource.valueOf(fields[1]), DeliveryStep.valueOf(fields[2]),
                fields[3].toBooleanStrictOrNull(), fields[4].toLongOrNull(), fields[5].toIntOrNull(),
                fields[6].takeUnless { it == "null" }?.let { DeliveryStage.valueOf(it) }, id,
                fields.getOrNull(8)?.takeUnless { it == "null" }?.let { DeliveryStop.valueOf(it) },
                fields.getOrNull(9)?.takeUnless { it == "null" }?.let { DeliveryThermal.valueOf(it) },
                fields.getOrNull(10)?.let(ExchangeSummary::parse))
        } catch (_: IllegalArgumentException) { null }
    }
}

/** Only typed, bounded fields cross this boundary. Never import the older free-text trace. */
internal object DeliveryJournal {
    const val LIMIT = 160
    const val DAYS = 7
    const val RETENTION_MS = DAYS * 86_400_000L

    // Expire on access, without adding a background job. Keep a future alarm independently.
    private fun recent(raw: String, cutoff: Long) = raw.lineSequence().take(LIMIT).filter {
        val time = it.substringBefore('|').toLongOrNull()
        time != null && time >= cutoff
    }
    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("delivery_journal_v1", Context.MODE_PRIVATE)

    @Synchronized
    fun record(context: Context, source: DeliverySource, step: DeliveryStep,
               due: Long? = null, count: Int? = null, stage: DeliveryStage? = null,
               trace: Long = DeliveryTrace.current(), stop: DeliveryStop? = null,
               exchange: ExchangeSummary? = null, now: Long = System.currentTimeMillis()) {
        try {
            val idle = try { context.getSystemService(PowerManager::class.java).isDeviceIdleMode }
                catch (_: Exception) { null }
            val store = prefs(context)
            val rows = recent(store.getString("events", "").orEmpty(), now - RETENTION_MS).take(LIMIT - 1)
            // onStopJob precedes coroutine cancellation. Preserve the cause on the newer entry too.
            val cause = when (step) {
                DeliveryStep.STOP -> stop
                DeliveryStep.CANCEL -> rows.mapNotNull { DeliveryEntry.parse(it) }.firstOrNull {
                    it.source == source && it.trace == trace && it.step == DeliveryStep.STOP
                }?.stop
                else -> null
            }
            val entry = DeliveryEntry(now, source, step, idle, due, count, stage, trace, cause, DeliveryThermal.sample(context), exchange)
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
        val store = prefs(context)
        val values = store.all
        val cutoff = System.currentTimeMillis() - RETENTION_MS
        val raw = (values["events"] as? String).orEmpty()
        val rows = recent(raw, cutoff).mapNotNull { DeliveryEntry.parse(it) }.toList()
        val posted = (values["posted"] as? String)?.let { DeliveryEntry.parse(it) }?.takeIf { it.time >= cutoff }
        val next = (values["alarm"] as? Long)?.takeIf { it > System.currentTimeMillis() }
        val times = values.mapNotNull { (k, v) ->
            if (v is Long && k != "alarm" && v >= cutoff) k to v else null
        }.toMap()
        val update = store.edit()
        val compact = rows.joinToString("\n") { it.encode() }
        if (compact != raw) update.putString("events", compact)
        if (posted == null && "posted" in values) update.remove("posted")
        if (next == null && "alarm" in values) update.remove("alarm")
        for ((key, value) in values) if (value is Long && key != "alarm" && key !in times) update.remove(key)
        update.apply()
        return History(rows, next, posted, times)
    }

    @Synchronized
    fun clear(context: Context) {
        val store = prefs(context)
        // Keep only the future schedule. Never cancel alarms or touch sync settings.
        check(store.edit().clear().putLong("alarm", store.getLong("alarm", 0)).commit())
    }
}
