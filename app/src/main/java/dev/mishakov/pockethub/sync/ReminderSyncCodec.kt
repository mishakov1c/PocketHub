package dev.mishakov.pockethub.sync

import dev.mishakov.pockethub.data.ReminderEntity
import org.json.JSONObject

internal object ReminderSyncCodec {
    fun encode(item: ReminderEntity): String = JSONObject()
        .put("id", item.id)
        .put("title", item.title)
        .put("dueLocal", item.dueLocal)
        .put("repeat", item.repeat)
        .put("active", item.active)
        .put("repeatDay", item.repeatDay ?: JSONObject.NULL)
        .put("repeatMonth", item.repeatMonth ?: JSONObject.NULL)
        .put("hourInterval", item.hourInterval ?: JSONObject.NULL)
        .toString()

    fun decode(recordId: String, payload: String): ReminderEntity {
        val json = JSONObject(payload)
        require(recordId.isNotBlank() && json.getString("id") == recordId)
        fun nullableInt(key: String): Int? {
            require(json.has(key))
            return if (json.isNull(key)) null else json.getInt(key)
        }
        return ReminderEntity(
            id = recordId,
            title = json.getString("title"),
            dueLocal = json.getString("dueLocal"),
            repeat = json.getString("repeat"),
            active = json.getBoolean("active"),
            repeatDay = nullableInt("repeatDay"),
            repeatMonth = nullableInt("repeatMonth"),
            hourInterval = nullableInt("hourInterval"),
            lastHandledLocal = null
        )
    }
}
