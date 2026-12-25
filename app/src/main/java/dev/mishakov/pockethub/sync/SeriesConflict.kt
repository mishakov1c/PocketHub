package dev.mishakov.pockethub.sync

import org.json.JSONObject

/**
 * A stored series-level conflict: a remote schedule change or deletion that
 * would invalidate local occurrences, pending actions or exclusions. It is
 * local metadata only and never leaves the device.
 */
internal data class SeriesConflictSnapshot(
    val recordId: String,
    val kind: String,
    val localPayload: String?,
    val remotePayload: String?,
    val remoteCounter: Long,
    val remoteDevice: String,
    val localCounter: Long?,
    val localDevice: String?,
    val detectedAt: Long,
    val children: String? = null,
    val remoteChildren: String? = null
) {
    val remoteRevision: SyncRevision get() = SyncRevision(remoteCounter, remoteDevice)
}

internal object SeriesConflictCodec {
    const val FIELDS = "fields"
    const val SCHEDULE = "schedule"
    const val DELETE = "delete"
    const val QUEUED_DELETE = "queued_delete"

    fun encode(value: SeriesConflictSnapshot): String = JSONObject()
        .put("kind", value.kind)
        .put("localPayload", value.localPayload ?: JSONObject.NULL)
        .put("remotePayload", value.remotePayload ?: JSONObject.NULL)
        .put("remoteCounter", value.remoteCounter)
        .put("remoteDevice", value.remoteDevice)
        .put("localCounter", value.localCounter ?: JSONObject.NULL)
        .put("localDevice", value.localDevice ?: JSONObject.NULL)
        .put("detectedAt", value.detectedAt)
        .put("children", value.children)
        .put("remoteChildren", value.remoteChildren)
        .toString()

    fun decode(recordId: String, payload: String): SeriesConflictSnapshot {
        val json = JSONObject(payload)
        require(json.length() in 8..10 && json.keys().asSequence().all { it in setOf(
            "kind","localPayload","remotePayload","remoteCounter","remoteDevice","localCounter","localDevice",
            "detectedAt","children","remoteChildren") }) { "Unexpected series conflict record" }
        val kind = json.get("kind") as String
        require(kind == FIELDS || kind == SCHEDULE || kind == DELETE || kind == QUEUED_DELETE) { "Invalid series conflict kind" }
        val localCounter = (json.get("localCounter") as? Number)?.toLong()
        val localDevice = json.get("localDevice").takeUnless { it == JSONObject.NULL } as String?
        require((localCounter == null) == (localDevice == null)) { "Incomplete local revision" }
        return SeriesConflictSnapshot(
            recordId = recordId,
            kind = kind,
            localPayload = json.get("localPayload").takeUnless { it == JSONObject.NULL } as String?,
            remotePayload = json.get("remotePayload").takeUnless { it == JSONObject.NULL } as String?,
            remoteCounter = json.getLong("remoteCounter"),
            remoteDevice = json.get("remoteDevice") as String,
            localCounter = localCounter,
            localDevice = localDevice,
            detectedAt = json.getLong("detectedAt"),
            children = json.opt("children") as? String,
            remoteChildren = json.opt("remoteChildren") as? String
        )
    }
}
