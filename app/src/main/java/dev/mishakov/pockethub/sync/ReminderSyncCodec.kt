package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.scheduleIssue
import org.json.JSONObject
import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import dev.mishakov.pockethub.model.ReminderDates
import java.util.UUID

/** The legacy envelope remains byte-compatible. New fields are legal only
 * inside an explicitly version-2 envelope within the activated v3 space. */
internal object ReminderSyncCodec {
    private val legacyFields = setOf("id", "title", "dueLocal", "repeat", "active", "repeatDay",
        "repeatMonth", "hourInterval", "repeatWeekdays", "quietStartHour", "quietEndHour", "fieldRevisions", "favorite")
    private val inboxFields = setOf("kind", "inboxRank", "scheduleEpoch", "rankRevision")

    fun schema(item: ReminderEntity): Int =
        if (item.kind != "scheduled" || item.scheduleEpoch != null || item.inboxRank != null) 2 else 1

    fun schema(payload: String): Int = if (JSONObject(payload).has("kind")) 2 else 1

    fun encode(item: ReminderEntity, schemaVersion: Int = schema(item)): String {
        require(schemaVersion in 1..2 && (schemaVersion == 2 || schema(item) == 1))
        return JSONObject()
            .put("id", item.id)
            .put("title", item.title)
            .put("dueLocal", item.dueLocal ?: JSONObject.NULL)
            .put("repeat", item.repeat)
            .put("active", item.explicitlyActive)
            .apply { if (item.favorite) put("favorite", true) }
            .put("repeatDay", item.repeatDay ?: JSONObject.NULL)
            .put("repeatMonth", item.repeatMonth ?: JSONObject.NULL)
            .put("hourInterval", item.hourInterval ?: JSONObject.NULL)
            .put("repeatWeekdays", item.repeatWeekdays ?: if (schemaVersion == 2) JSONObject.NULL else null)
            .put("quietStartHour", item.quietStartHour ?: if (schemaVersion == 2) JSONObject.NULL else null)
            .put("quietEndHour", item.quietEndHour ?: if (schemaVersion == 2) JSONObject.NULL else null)
            .apply {
                if (schemaVersion == 2) {
                    put("kind", item.kind)
                    put("inboxRank", item.inboxRank?.toString() ?: JSONObject.NULL)
                    put("scheduleEpoch", item.scheduleEpoch ?: JSONObject.NULL)
                    // The journal fills this after allocating the logical revision.
                    put("rankRevision", JSONObject.NULL)
                }
            }
            .toString()
    }

    fun decode(recordId: String, payload: String, schemaVersion: Int = schema(payload)): ReminderEntity {
        require(schemaVersion in 1..2)
        validateWireFields(payload, if (schemaVersion == 2) legacyFields + inboxFields else legacyFields)
        val json = JSONObject(payload)
        require(!json.has("fieldRevisions") || json.get("fieldRevisions") is String)
        require(recordId.isNotBlank() && json.get("id") == recordId)
        fun nullableInt(key: String, required: Boolean = true): Int? {
            require(!required || json.has(key))
            return if (json.isNull(key)) null else json.get(key) as Int
        }
        val kind = if (schemaVersion == 2) json.get("kind") as String else "scheduled"
        require(kind in setOf("scheduled", "inbox"))
        val due = if (schemaVersion == 2 && json.get("dueLocal") == JSONObject.NULL) null
            else json.get("dueLocal") as String
        val rank = if (schemaVersion == 2) json.get("inboxRank").let {
            if (it == JSONObject.NULL) null else canonicalRank(it as String)
        } else null
        val epoch = if (schemaVersion == 2) json.get("scheduleEpoch").let {
            if (it == JSONObject.NULL) null else canonicalEpoch(it as String)
        } else null
        if (schemaVersion == 2) {
            require(epoch != null)
            require(json.has("repeatWeekdays") && json.has("quietStartHour") && json.has("quietEndHour"))
            val rankRevision = json.get("rankRevision")
            require(rankRevision == JSONObject.NULL || rankRevision is String)
            require(rank != null || rankRevision == JSONObject.NULL)
        }
        return ReminderEntity(
            id = recordId,
            title = json.get("title") as String,
            dueLocal = due,
            repeat = json.get("repeat") as String,
            active = json.get("active") as Boolean,
            favorite = if (json.has("favorite")) json.get("favorite") as Boolean else false,
            repeatDay = nullableInt("repeatDay"),
            repeatMonth = nullableInt("repeatMonth"),
            hourInterval = nullableInt("hourInterval"),
            repeatWeekdays = nullableInt("repeatWeekdays", required = false),
            quietStartHour = nullableInt("quietStartHour", required = false),
            quietEndHour = nullableInt("quietEndHour", required = false),
            kind = kind, inboxRank = rank, scheduleEpoch = epoch
        ).also { item ->
            require(item.title.isNotBlank())
            if (kind == "scheduled") {
                require(due?.let(ReminderDates::parseStorage)?.second == 0) { "Unsupported sub-minute series anchor" }
                require(rank == null)
            } else {
                require(schemaVersion == 2 && due == null && rank != null && epoch != null)
                require(item.repeat == "once" && item.active && item.explicitlyActive && !item.favorite)
                require(item.repeatWeekdays == null && item.quietStartHour == null && item.quietEndHour == null)
            }
            require(item.repeat in setOf("monthly", "yearly") || item.repeatDay == null)
            require(item.repeat == "yearly" || item.repeatMonth == null)
            require(item.repeat == "hourly" || item.hourInterval == null)
            require(item.scheduleIssue() == null) { "Invalid reminder schedule" }
        }
    }

    fun canonicalRank(text: String): Long = requireNotNull(text.toLongOrNull()).also {
        require(it.toString() == text) { "Noncanonical inbox rank" }
    }

    fun canonicalEpoch(text: String): String = UUID.fromString(text).toString().also {
        require(it == text) { "Noncanonical schedule generation" }
    }
}

/** JSONObject alone silently accepts duplicate keys. Never discard an unknown
 * field or a duplicate field while projecting a version-1 immutable record. */
internal fun validateWireFields(payload: String, allowed: Set<String>) {
    JsonReader(StringReader(payload)).use { reader ->
        reader.beginObject()
        val seen = mutableSetOf<String>()
        while (reader.hasNext()) {
            val name = reader.nextName()
            require(name in allowed && seen.add(name)) { "Unknown or duplicate sync field" }
            reader.skipValue()
        }
        reader.endObject()
        require(reader.peek() == JsonToken.END_DOCUMENT) { "Trailing sync data" }
    }
}
