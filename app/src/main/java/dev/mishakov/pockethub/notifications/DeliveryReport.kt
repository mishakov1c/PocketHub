package dev.mishakov.pockethub.notifications

import android.Manifest
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.PowerManager
import dev.mishakov.pockethub.data.ReminderDatabase
import dev.mishakov.pockethub.modules.PocketHubModule
import dev.mishakov.pockethub.shopping.ShoppingLocal
import dev.mishakov.pockethub.shopping.ShoppingPullScheduler
import dev.mishakov.pockethub.shopping.ShoppingSyncScheduler
import dev.mishakov.pockethub.sync.ReminderSyncJob
import dev.mishakov.pockethub.sync.SyncHealth
import dev.mishakov.pockethub.sync.SyncJobDiagnostics
import kotlinx.coroutines.CancellationException

internal data class DeliveryReport(val sections: List<Pair<String, String>>, val lines: List<String>) {
    fun export(): ReminderDiagnostics.Snapshot {
        val summary = sections.joinToString("\n\n") { (title, text) -> "$title\n$text" }
        val full = summary + "\n\nЖурнал · сначала новые\n" + lines.joinToString("\n\n")
        val recent = summary + "\n\n" + lines.take(12).joinToString("\n\n")
        return ReminderDiagnostics.Snapshot(full, recent, summary)
    }
}

private const val UNKNOWN = "не удалось определить"

private inline fun <T> inspect(block: () -> T): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) { null } catch (_: LinkageError) { null }

private fun Boolean?.answer() = when (this) { true -> "да"; false -> "нет"; null -> UNKNOWN }

private fun job(context: Context, id: Int): String = inspect {
    val manager = context.getSystemService(JobScheduler::class.java)
    if (manager.getPendingJob(id) == null) "не зарегистрирована"
    else "зарегистрирована" + if (Build.VERSION.SDK_INT < 34) "" else {
        val reason = inspect { SyncJobDiagnostics.label(manager.getPendingJobReason(id)) }
        when (reason) {
            "executing" -> " · выполняется"
            "connectivity" -> " · ожидание сети"
            "min-latency" -> " · ожидание окна запуска"
            "background-restricted" -> " · ограничен фон"
            "standby" -> " · режим ожидания"
            "quota" -> " · исчерпана квота Android"
            "low-battery" -> " · низкий заряд"
            "device-state" -> " · ожидание условий устройства"
            "scheduler" -> " · отложена планировщиком"
            else -> " · причина ожидания неизвестна"
        }
    }
} ?: UNKNOWN

private fun systemState(context: Context) = buildList {
    val power = inspect { context.getSystemService(PowerManager::class.java) }
    val manager = inspect { context.getSystemService(NotificationManager::class.java) }
    val permission = inspect { Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED }
    val enabled = inspect { requireNotNull(manager).areNotificationsEnabled() }
    val channel = inspect {
        val importance = requireNotNull(manager).getNotificationChannel(ReminderNotifications.CHANNEL_ID)?.importance
        when (importance) {
            null -> "не создан"
            NotificationManager.IMPORTANCE_NONE -> "отключён"
            else -> "включён"
        }
    }
    val exact = inspect { Build.VERSION.SDK_INT < 31 ||
        context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms() }
    val restricted = if (Build.VERSION.SDK_INT >= 28) inspect {
        context.getSystemService(ActivityManager::class.java).isBackgroundRestricted
    } else null
    val exempt = inspect { requireNotNull(power).isIgnoringBatteryOptimizations(context.packageName) }
    val bucket = if (Build.VERSION.SDK_INT >= 28) inspect {
        when (context.getSystemService(UsageStatsManager::class.java).appStandbyBucket) {
            UsageStatsManager.STANDBY_BUCKET_ACTIVE -> "активное"
            UsageStatsManager.STANDBY_BUCKET_WORKING_SET -> "рабочий набор"
            UsageStatsManager.STANDBY_BUCKET_FREQUENT -> "частое"
            UsageStatsManager.STANDBY_BUCKET_RARE -> "редкое"
            UsageStatsManager.STANDBY_BUCKET_RESTRICTED -> "ограниченное"
            else -> UNKNOWN
        }
    } else null
    add("Разрешение уведомлений · ${permission.answer()}")
    add("Уведомления приложения · ${enabled.answer()}")
    add("Канал напоминаний · ${channel ?: UNKNOWN}")
    add("Точные будильники · ${exact.answer()}")
    add("Фоновая работа ограничена · ${restricted.answer()}")
    add("Энергосбережение · ${inspect { requireNotNull(power).isPowerSaveMode }.answer()}")
    add("Режим Doze · ${inspect { requireNotNull(power).isDeviceIdleMode }.answer()}")
    add("Тепловые ограничения сейчас · ${DeliveryThermal.sample(context).title}")
    add("Тепловой статус сам по себе не указывает причину остановки задачи.")
    add("Исключение из оптимизации батареи · ${exempt.answer()}")
    add("Использование приложения · ${bucket ?: UNKNOWN}")
    add("Есть активная сеть · ${inspect { context.getSystemService(ConnectivityManager::class.java).activeNetwork != null }.answer()}")
    if (permission == false || enabled == false || channel == "отключён")
        add("Разрешите уведомления приложения и канала напоминаний.")
    if (exact == false) add("Без точных будильников сигнал может опоздать. Это разрешение не ускоряет загрузку данных.")
    if (restricted == true || exempt == false)
        add("При задержках проверьте настройки батареи и автозапуск, если он доступен.")
    add("Ограничения производителя могут быть недоступны для проверки.")
}.joinToString("\n")

/** Reads local state only. Opening the report must not request a sync, alarm or job. */
internal suspend fun deliveryReport(context: Context): DeliveryReport {
    inspect { ReminderDiagnostics.expireExports(context) }
    val history = inspect { DeliveryJournal.read(context) }
    val dao = inspect { ReminderDatabase.getInstance(context).syncDao() }
    val connected = inspect { requireNotNull(dao).connection() != null }
    val pending = inspect { requireNotNull(dao).outboxSize() }
    val lists = inspect { ShoppingLocal(context).read() }
    val active = inspect { PocketHubModule.isEnabled(context, PocketHubModule.SHOPPING) &&
        requireNotNull(lists).history?.active == true }
    val periodic = arrayOf(DeliverySource.PERIODIC, DeliverySource.PENDING, DeliverySource.FOLLOW_UP)
    fun last(step: DeliveryStep, vararg sources: DeliverySource) = history?.last(step, *sources) ?: UNKNOWN
    fun latest(vararg sources: DeliverySource): String {
        if (history == null) return UNKNOWN
        val event = history.entries.firstOrNull { it.source in sources } ?: return "нет записи"
        val id = event.trace?.let { " · ID ${it.toString(16).padStart(8, '0')}" }.orEmpty()
        val note = when (event.step) {
            DeliveryStep.START, DeliveryStep.EXCHANGE, DeliveryStep.STAGE, DeliveryStep.APPLIED -> " · завершение не подтверждено"
            else -> ""
        }
        return "${event.result}${event.stage?.let { " · ${it.title}" }.orEmpty()}$note · ${deliveryTime(event.time)}$id"
    }
    val sections = buildList<Pair<String, String>> {
        add("Личные списки" to listOf(
            "Обмен включён · ${active.answer()}",
            "В очереди · ${if (lists == null) UNKNOWN else lists.history?.pending ?: 0}",
            "Загрузка №8522 · ${job(context, ShoppingPullScheduler.ID)}",
            "Запуск · ${last(DeliveryStep.START, DeliverySource.LIST_PULL)}",
            "Последнее событие №8522 · ${latest(DeliverySource.LIST_PULL)}",
            "Успешная загрузка · ${last(DeliveryStep.OK, DeliverySource.LIST_PULL)}",
            "Обмен №8521 · ${job(context, ShoppingSyncScheduler.ID)}",
            "Запуск · ${last(DeliveryStep.START, DeliverySource.LIST_SYNC)}",
            "Последнее событие №8521 · ${latest(DeliverySource.LIST_SYNC)}",
            "Успешный обмен №8521 · ${last(DeliveryStep.OK, DeliverySource.LIST_SYNC)}",
            "Последний успех в приложении · ${last(DeliveryStep.OK, DeliverySource.LIST_UI)}"
        ).joinToString("\n"))
        add("Напоминания" to listOf(
            "Облако подключено · ${connected.answer()}",
            "Автосинхронизация · ${inspect { SyncHealth.enabled(context) }.answer()}",
            inspect {
                val prefs = SyncHealth.prefs(context)
                SyncHealth.cloudDetails(prefs.all) + "\n" + SyncHealth.timeDetails(prefs.all)
            } ?: UNKNOWN,
            "В очереди · ${pending ?: UNKNOWN}",
            "Задача №8410 · ${job(context, ReminderSyncJob.PERIODIC)}",
            "Последнее событие в фоне · ${latest(*periodic)}",
            "Последнее событие в приложении · ${latest(DeliverySource.MANUAL, DeliverySource.FOREGROUND)}",
            "Последний фоновый запуск · ${last(DeliveryStep.START, *periodic)}",
            "Успех в фоне · ${last(DeliveryStep.OK, *periodic)}",
            "Успех в приложении · ${last(DeliveryStep.OK, DeliverySource.FOREGROUND, DeliverySource.MANUAL)}",
            "Ближайший назначенный сигнал · ${history?.next?.takeIf { it > System.currentTimeMillis() }?.let(::deliveryTime) ?: "нет записи"}",
            "Последний результат уведомления · " + (history?.entries?.firstOrNull {
                it.source != DeliverySource.TEST && (it.step == DeliveryStep.BLOCKED ||
                    it.step == DeliveryStep.POST || it.step == DeliveryStep.VISIBLE ||
                    it.step == DeliveryStep.ERROR && it.stage == DeliveryStage.NOTIFICATION)
            }?.let { "${it.step.title} · ${deliveryTime(it.time)}" } ?: "нет записи"),
            "Последняя отправка в Android\n${history?.posted?.describe() ?: "нет записи"}",
            "Фактический показ на экране зависит от Android."
        ).joinToString("\n"))
        add("Условия Android · API ${Build.VERSION.SDK_INT}" to systemState(context))
        add("Снимок · ${deliveryTime(System.currentTimeMillis())}" to
            "Локальная история этого устройства. Смена подключения не удаляет прежние записи. Регистрация задачи не гарантирует время запуска.")
    }
    return DeliveryReport(sections, history?.entries?.map { it.describe() }
        ?: listOf("Не удалось прочитать журнал"))
}
