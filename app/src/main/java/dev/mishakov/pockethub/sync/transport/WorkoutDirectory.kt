package dev.mishakov.pockethub.sync.transport

import dev.mishakov.pockethub.sync.SyncConfig
import dev.mishakov.pockethub.sync.SyncProvider
import dev.mishakov.pockethub.workout.isWorkoutFile
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Only the explicit consent path may provision this child of an already verified space. */
internal interface WorkoutDirectory : ImmutableObjectStore {
    suspend fun listIfPresent(): List<String>?
    suspend fun createFolder()
}

internal const val WORKOUT_DIRECTORY = "workout-v1"

internal fun workoutDirectory(
    config: SyncConfig, http: SyncHttp = OkHttpSyncHttp(strictUtf8 = true)
): WorkoutDirectory = when (config.provider) {
    SyncProvider.YANDEX -> YandexDiskObjectStore(
        config.folder + "/" + WORKOUT_DIRECTORY, config.password, http, journal = true
    )
    else -> {
        val url = config.provider.folderUrl(config.folder).toHttpUrl().newBuilder()
            .addPathSegment(WORKOUT_DIRECTORY).addPathSegment("").build()
        WebDavObjectStore(url.toString(), config.username, config.password, http, journal = true)
    }
}

internal fun acceptsCloudObject(name: String, journal: Boolean): Boolean =
    if (journal) isWorkoutFile(name) else SyncWire.isChangeName(name) || name == SyncSpaceIdentity.OBJECT_NAME

internal fun inventoryObject(name: String, journal: Boolean): Boolean {
    if (!journal) return name.startsWith("ph1-") || name == SyncSpaceIdentity.OBJECT_NAME
    // An unexpected protocol version or a reminder object in this folder is not an empty journal.
    if (!name.startsWith("ph", ignoreCase = true)) return false
    require(isWorkoutFile(name))
    return true
}
