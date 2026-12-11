package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderEntity
import dev.mishakov.pockethub.data.scheduleIssue
import org.json.JSONObject

internal object ReminderSyncCodec {
    fun encode(item: ReminderEntity): String = JSONObject()
        .put("id", item.id)
        .put("title", item.title)
        .put("dueLocal", item.dueLocal)
        .put("repeat", item.repeat)
        .put("active", item.explicitlyActive)
        .put("repeatDay", item.repeatDay ?: JSONObject.NULL)
        .put("repeatMonth", item.repeatMonth ?: JSONObject.NULL)
        .put("hourInterval", item.hourInterval ?: JSONObject.NULL)
        .put("repeatWeekdays", item.repeatWeekdays)
        .put("quietStartHour", item.quietStartHour)
        .put("quietEndHour", item.quietEndHour)
        .toString()

    fun decode(recordId: String, payload: String): ReminderEntity {
        val json = JSONObject(payload)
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
            repeatDay = nullableInt("repeatDay"),
            repeatMonth = nullableInt("repeatMonth"),
            hourInterval = nullableInt("hourInterval"),
            repeatWeekdays = nullableInt("repeatWeekdays", required = false),
            quietStartHour = nullableInt("quietStartHour", required = false),
            quietEndHour = nullableInt("quietEndHour", required = false)
        ).also { item ->
            require(item.title.isNotBlank())
            require(item.scheduleIssue() == null) { "Invalid reminder schedule" }
        }
    }
}
