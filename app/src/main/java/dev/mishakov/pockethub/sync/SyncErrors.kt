package dev.mishakov.pockethub.sync

/** Fixed messages only; exception details can contain a URL or provider response. */
internal fun syncErrorMessage(error: Throwable): String {
    if (error is dev.mishakov.pockethub.sync.transport.LegacyReadFailure) return syncErrorMessage(error.original)
    if (error is IncompleteCloudHistory) return HISTORY_INCOMPLETE_MESSAGE
    val status = Regex("HTTP (\\d{3})").find(error.message.orEmpty())?.groupValues?.get(1)
    return when (status) {
        "401" -> "Неверный пароль или токен (HTTP 401)"
        "403" -> "Доступ запрещён (HTTP 403)"
        "404" -> "Папка не найдена (HTTP 404)"
        "429" -> "Слишком много запросов (HTTP 429)"
        null -> when (error) {
            is InboxOldClient -> error.message.orEmpty()
            is InboxTransitionRequired -> error.message.orEmpty()
            is SnapshotPending -> "Сначала завершите предыдущую отправку кнопкой «Синхронизировать сейчас»."
            is SnapshotRemoteConflict -> "Найдены несовместимые изменения. Проверьте напоминание на устройствах, где его меняли."
            is SnapshotMigrationRequired -> "Откройте настройки синхронизации и подтвердите переход на новый формат."
            is java.net.SocketTimeoutException -> "Превышено время ожидания"
            is java.io.IOException -> "Сетевая ошибка или сервер недоступен"
            is IllegalArgumentException -> "Проверьте настройки или формат данных облака"
            else -> "Ошибка синхронизации"
        }
        else -> "Ошибка облачного сервера (HTTP $status)"
    }
}
