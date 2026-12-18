package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.sync.transport.MailReminderReadOnlyRootException

/** Fixed messages only; exception details can contain a URL or provider response. */
internal fun syncErrorMessage(error: Throwable): String {
    if (error is MailReminderReadOnlyRootException)
        return "Папка Mail.ru доступна только для чтения. Для отправки напоминаний укажите отдельную папку в облаке."
    val status = Regex("HTTP (\\d{3})").find(error.message.orEmpty())?.groupValues?.get(1)
    return when (status) {
        "401" -> "Неверный пароль или токен (HTTP 401)"
        "403" -> "Доступ запрещён (HTTP 403)"
        "404" -> "Папка не найдена (HTTP 404)"
        "429" -> "Слишком много запросов (HTTP 429)"
        null -> when (error) {
            is java.net.SocketTimeoutException -> "Превышено время ожидания"
            is java.io.IOException -> "Сетевая ошибка или сервер недоступен"
            is IllegalArgumentException -> "Проверьте настройки или формат данных облака"
            else -> "Ошибка синхронизации"
        }
        else -> "Ошибка облачного сервера (HTTP $status)"
    }
}
