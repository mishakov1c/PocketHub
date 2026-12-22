package dev.mishakov.pockethub.sync

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Durable device identity and logical clock; updated transactionally. */
@Entity(tableName = "sync_clock")
internal data class SyncClockEntity(
    @PrimaryKey val id: Int = 1,
    val deviceId: String,
    val counter: Long
)

/** Latest known revision, including tombstones for deleted records. */
@Entity(tableName = "sync_records", primaryKeys = ["collection", "recordId"])
internal data class SyncRecordEntity(
    val collection: String,
    val recordId: String,
    val counter: Long,
    val deviceId: String,
    val payload: String?,
    val schemaVersion: Int
)

/** Immutable pending change; removed only after confirmed remote persistence. */
@Entity(tableName = "sync_outbox", primaryKeys = ["deviceId", "counter"])
internal data class SyncOutboxEntity(
    val deviceId: String,
    val counter: Long,
    val collection: String,
    val recordId: String,
    val payload: String?,
    val schemaVersion: Int
)

/** No credentials; absent row means the cloud was never confirmed. */
@Entity(tableName = "sync_connection")
internal data class SyncConnectionEntity(
    @PrimaryKey val id: Int = 1,
    val spaceId: String
)
