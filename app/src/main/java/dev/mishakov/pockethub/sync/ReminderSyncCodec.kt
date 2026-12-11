package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderEntity
import org.json.JSONObject
import dev.mishakov.pockethub.model.ReminderDates
import dev.mishakov.pockethub.model.RepeatRule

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
        .toString()

    fun decode(recordId: String, payload: String): ReminderEntity {
        val json = JSONObject(payload)
        require(recordId.isNotBlank() && json.get("id") == recordId)
        fun nullableInt(key: String): Int? {
            require(json.has(key))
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
            lastHandledLocal = null
        ).also { item ->
            require(item.title.isNotBlank())
            require(ReminderDates.parseStorage(item.dueLocal) != null)
            require(RepeatRule.entries.any { it.key == item.repeat })
            require(item.repeatDay == null || item.repeatDay in 1..31)
            require(item.repeatMonth == null || item.repeatMonth in 1..12)
            require(item.repeat != RepeatRule.HOURLY.key || item.hourInterval in 1..24)
        }
    }
}
