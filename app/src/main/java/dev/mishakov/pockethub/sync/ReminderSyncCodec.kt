package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.scheduleIssue
import org.json.JSONObject
import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import dev.mishakov.pockethub.model.ReminderDates

internal object ReminderSyncCodec {
    fun encode(item: ReminderEntity): String = JSONObject()
        .put("id", item.id)
        .put("title", item.title)
        .put("dueLocal", item.dueLocal)
        .put("repeat", item.repeat)
        .put("active", item.explicitlyActive)
        .apply { if (item.favorite) put("favorite", true) }
        .put("repeatDay", item.repeatDay ?: JSONObject.NULL)
        .put("repeatMonth", item.repeatMonth ?: JSONObject.NULL)
        .put("hourInterval", item.hourInterval ?: JSONObject.NULL)
        .put("repeatWeekdays", item.repeatWeekdays)
        .put("quietStartHour", item.quietStartHour)
        .put("quietEndHour", item.quietEndHour)
        .toString()

    fun decode(recordId: String, payload: String): ReminderEntity {
        validateWireFields(payload, setOf("id", "title", "dueLocal", "repeat", "active", "repeatDay",
            "repeatMonth", "hourInterval", "repeatWeekdays", "quietStartHour", "quietEndHour", "fieldRevisions", "favorite"))
        val json = JSONObject(payload)
        require(!json.has("fieldRevisions") || json.get("fieldRevisions") is String)
        require(recordId.isNotBlank() && json.get("id") == recordId)
        fun nullableInt(key: String, required: Boolean = true): Int? {
            require(!required || json.has(key))
            return if (json.isNull(key)) null else json.get(key) as Int
        }
        return ReminderEntity(
            id = recordId,
            title = json.get("title") as String,
            dueLocal = json.get("dueLocal") as String,
            repeat = json.get("repeat") as String,
            active = json.get("active") as Boolean,
            favorite = if (json.has("favorite")) json.get("favorite") as Boolean else false,
            repeatDay = nullableInt("repeatDay"),
            repeatMonth = nullableInt("repeatMonth"),
            hourInterval = nullableInt("hourInterval"),
            repeatWeekdays = nullableInt("repeatWeekdays", required = false),
            quietStartHour = nullableInt("quietStartHour", required = false),
            quietEndHour = nullableInt("quietEndHour", required = false)
        ).also { item ->
            require(item.title.isNotBlank())
            require(ReminderDates.parseStorage(item.dueLocal)?.second == 0) { "Unsupported sub-minute series anchor" }
            require(item.repeat in setOf("monthly", "yearly") || item.repeatDay == null)
            require(item.repeat == "yearly" || item.repeatMonth == null)
            require(item.repeat == "hourly" || item.hourInterval == null)
            require(item.scheduleIssue() == null) { "Invalid reminder schedule" }
        }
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
